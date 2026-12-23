# Fidelis patch to librqbit-tracker-comms 9.1.0

librqbit-tracker-comms 9.1.0 (Apache-2.0, https://github.com/ikatson/rqbit) with one change, marked
`FIDELIS PATCH`: `UdpTrackerClient::new` falls back to an IPv4 socket when the host cannot create an
IPv6 one, instead of failing the whole session. Nothing else is modified. The licence is in LICENSE.

Second change: `TRACKER_ADDR_FILTER` / `tracker_addr_allowed`. UDP tracker addresses (resolved or
literal) and literal-IP HTTP tracker URLs must pass it; the socket then uses exactly that address.
