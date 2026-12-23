package com.fidelis.torrent.discovery

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** The same classification as the engine's (windows/fidelis-torrent/src/policy.rs), for HTTP clients. */
object AddressPolicy {
    enum class Class { REFUSED, LOCAL, PUBLIC }

    /** IPv4-mapped and IPv4-compatible IPv6 addresses are unwrapped first. */
    fun unwrap(a: InetAddress): InetAddress {
        if (a !is Inet6Address) return a
        val b = a.address
        val mapped = (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte()
        val compat = (0 until 12).all { b[it] == 0.toByte() } && !(b[12] == 0.toByte() && b[13] == 0.toByte() && b[14] == 0.toByte() && (b[15].toInt() and 0xff) <= 1)
        return if (mapped || compat) InetAddress.getByAddress(b.copyOfRange(12, 16)) else a
    }

    fun classify(addr: InetAddress): Class {
        val a = unwrap(addr)
        val b = a.address.map { it.toInt() and 0xff }
        if (a is Inet4Address) {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isMulticastAddress || a.isAnyLocalAddress || b == listOf(255, 255, 255, 255)) return Class.REFUSED
            if (b[0] == 0 || b[0] >= 240 || (b[0] == 192 && b[1] == 0 && b[2] in listOf(0, 2)) || (b[0] == 198 && b[1] in 18..19) || (b[0] == 198 && b[1] == 51 && b[2] == 100) || (b[0] == 203 && b[1] == 0 && b[2] == 113)) return Class.REFUSED
            if (b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168) || (b[0] == 100 && b[1] in 64..127)) return Class.LOCAL
            return Class.PUBLIC
        }
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress || a.isLinkLocalAddress) return Class.REFUSED
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8) return Class.REFUSED // documentation
        if ((b[0] and 0xfe) == 0xfc) return Class.LOCAL // ULA
        return Class.PUBLIC
    }

    /** Loopback counts as local for a host the user configured (a local Jackett/Prowlarr). */
    fun allowed(a: InetAddress, configuredLocal: Boolean): Boolean = when (classify(a)) {
        Class.PUBLIC -> true
        Class.LOCAL -> configuredLocal
        Class.REFUSED -> configuredLocal && unwrap(a).isLoopbackAddress
    }
}
