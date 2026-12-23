//! The network policy for every tracker and peer connection (plan step 7). One classifier, applied in
//! librqbit's patched hooks: outgoing connects, incoming accepts (before the handshake is read), UDP
//! tracker addresses, and HTTP tracker resolution (the connection uses only approved addresses).

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};

#[derive(Debug, PartialEq, Clone, Copy)]
pub enum Class {
    /// Loopback, link-local, multicast, broadcast, unspecified, documentation, reserved: never.
    Refused,
    /// RFC 1918, ULA, CGNAT: only with "Allow LAN peers".
    Lan,
    Public,
}

/// IPv4-mapped and IPv4-compatible IPv6 addresses are unwrapped before classifying.
pub fn unwrap(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() { return IpAddr::V4(v4); }
            let s = v6.segments();
            if s[..6] == [0, 0, 0, 0, 0, 0] && !(s[6] == 0 && s[7] <= 1) { return IpAddr::V4(Ipv4Addr::new((s[6] >> 8) as u8, s[6] as u8, (s[7] >> 8) as u8, s[7] as u8)); }
            ip
        }
        _ => ip,
    }
}

pub fn classify(ip: IpAddr) -> Class {
    match unwrap(ip) {
        IpAddr::V4(a) => {
            let o = a.octets();
            if a.is_loopback() || a.is_link_local() || a.is_multicast() || a.is_broadcast() || a.is_unspecified() || a.is_documentation()
                || o[0] == 0 || o[0] >= 240 || (o[0] == 198 && (o[1] == 18 || o[1] == 19)) || (o[0] == 192 && o[1] == 0 && o[2] == 0) { return Class::Refused; }
            if a.is_private() || (o[0] == 100 && (o[1] & 0xC0) == 64) { return Class::Lan; }
            Class::Public
        }
        IpAddr::V6(a) => {
            let s = a.segments();
            if a.is_loopback() || a.is_unspecified() || a.is_multicast() || (s[0] & 0xffc0) == 0xfe80 || s[0] == 0x2001 && s[1] == 0x0db8 || s[0] == 0x0100 && s[1..4] == [0, 0, 0] { return Class::Refused; }
            if (s[0] & 0xfe00) == 0xfc00 { return Class::Lan; }
            Class::Public
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct Policy { pub allow_lan: bool, allow_loopback: bool }

impl Policy {
    pub const fn production(allow_lan: bool) -> Self { Policy { allow_lan, allow_loopback: false } }

    /// Test builds only: lets isolated fixtures talk over loopback. Not reachable from settings,
    /// and the `test-policy` feature is never enabled in a release build.
    #[cfg(feature = "test-policy")]
    pub const fn for_tests() -> Self { Policy { allow_lan: false, allow_loopback: true } }

    fn address(&self, ip: IpAddr) -> Result<(), String> {
        let ip = unwrap(ip);
        match classify(ip) {
            Class::Public => Ok(()),
            Class::Lan if self.allow_lan => Ok(()),
            Class::Lan => Err("a local-network address (Allow LAN peers is off)".into()),
            Class::Refused if self.allow_loopback && ip.is_loopback() => Ok(()),
            Class::Refused => Err("a loopback, link-local or reserved address".into()),
        }
    }

    pub fn peer(&self, addr: SocketAddr, incoming: bool) -> Result<(), String> {
        self.address(addr.ip())?;
        if !incoming && (addr.port() == 0 || (addr.port() < 1024 && !self.allow_loopback)) { return Err(format!("peer port {}", addr.port())); }
        Ok(())
    }

    /// Isolated test fixtures listen on loopback only.
    pub fn loopback_only(&self) -> bool { self.allow_loopback }

    pub fn tracker(&self, addr: SocketAddr) -> bool { addr.port() != 0 && self.address(addr.ip()).is_ok() }
}

static LAN: AtomicBool = AtomicBool::new(false);
static LOOPBACK: AtomicBool = AtomicBool::new(false);

pub fn current() -> Policy { Policy { allow_lan: LAN.load(Ordering::Relaxed), allow_loopback: LOOPBACK.load(Ordering::Relaxed) } }

/// Installs the policy into librqbit's hooks (once per process) and sets its values.
pub fn install(p: Policy) {
    LAN.store(p.allow_lan, Ordering::Relaxed);
    LOOPBACK.store(p.allow_loopback, Ordering::Relaxed);
    let _ = librqbit::PEER_FILTER.set(|a, incoming| current().peer(a, incoming));
    let _ = librqbit::TRACKER_ADDR_FILTER.set(|a| current().tracker(a));
}

pub fn set_lan(on: bool) { LAN.store(on, Ordering::Relaxed); }

/// Test builds only: turns the loopback exception off at run time (to test that a policy change drops connections).
#[cfg(feature = "test-policy")]
pub fn set_test_loopback(on: bool) { LOOPBACK.store(on, Ordering::Relaxed); }

#[cfg(test)]
mod tests {
    use super::*;
    fn ip(s: &str) -> IpAddr { s.parse().unwrap() }
    #[test]
    fn classification() {
        for r in ["127.0.0.1", "169.254.1.1", "224.0.0.1", "255.255.255.255", "0.0.0.0", "192.0.2.1", "::1", "fe80::1", "ff02::1", "::", "2001:db8::1", "::ffff:127.0.0.1", "::127.0.0.2"] {
            assert_eq!(classify(ip(r)), Class::Refused, "{r}");
        }
        for l in ["10.0.0.1", "172.16.5.4", "192.168.1.1", "100.64.0.1", "fd00::1", "::ffff:192.168.0.1"] { assert_eq!(classify(ip(l)), Class::Lan, "{l}"); }
        for p in ["8.8.8.8", "2606:4700::1111", "::ffff:1.1.1.1"] { assert_eq!(classify(ip(p)), Class::Public, "{p}"); }
    }
    #[test]
    fn production_policy() {
        let p = Policy::production(false);
        assert!(p.peer("127.0.0.1:6881".parse().unwrap(), false).is_err(), "production refuses loopback");
        assert!(p.peer("[::ffff:127.0.0.1]:6881".parse().unwrap(), true).is_err());
        assert!(p.peer("192.168.1.5:6881".parse().unwrap(), false).is_err());
        assert!(Policy::production(true).peer("192.168.1.5:6881".parse().unwrap(), false).is_ok());
        assert!(p.peer("8.8.8.8:80".parse().unwrap(), false).is_err(), "peers on low ports");
        assert!(p.peer("8.8.8.8:80".parse().unwrap(), true).is_ok(), "an incoming source port is not checked");
        assert!(p.tracker("8.8.8.8:80".parse().unwrap()) && p.tracker("8.8.8.8:443".parse().unwrap()) && p.tracker("8.8.8.8:69".parse().unwrap()), "trackers on any port");
        assert!(!p.tracker("8.8.8.8:0".parse().unwrap()));
        assert!(!p.tracker("127.0.0.1:80".parse().unwrap()));
    }
}
