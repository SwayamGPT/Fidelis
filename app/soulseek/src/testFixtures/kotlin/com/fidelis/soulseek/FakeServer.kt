package com.fidelis.soulseek

import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * A minimal Soulseek server for tests: logins, wait ports, peer addresses, indirect connection
 * requests, and searches delivered to every other user as embedded distributed searches (as if
 * each were a branch root). Peers talk to each other directly, as on the real network.
 */
class FakeServer(private val passwords: Map<String, String> = emptyMap(), private val excluded: List<String> = emptyList()) : Closeable {
    private val ss = ServerSocket(0)
    val port get() = ss.localPort
    private val pool = Executors.newCachedThreadPool { Thread(it, "fake-slsk").apply { isDaemon = true } }
    private class User(val name: String, val sock: Socket) { @Volatile var port = 0; fun send(b: ByteArray) = synchronized(this) { Frames.write(sock.getOutputStream(), b) } }
    private val users = ConcurrentHashMap<String, User>()
    val searches = java.util.concurrent.CopyOnWriteArrayList<String>()

    init { pool.execute { while (!ss.isClosed) { val s = runCatching { ss.accept() }.getOrNull() ?: break; pool.execute { serve(s) } } } }

    private fun serve(s: Socket) {
        var me: User? = null
        try {
            val input = s.getInputStream()
            while (true) {
                val r = Reader(Frames.read(input))
                when (r.u32().toInt()) {
                    Server.LOGIN -> {
                        val name = r.str(); val pass = r.str(); r.u32(); r.str(); r.u32()
                        val expected = passwords[name]
                        if (expected != null && expected != pass) { Frames.write(s.getOutputStream(), Writer().u32(Server.LOGIN).bool(false).str("INVALIDPASS").toByteArray()); s.close(); return }
                        users[name]?.let { old -> runCatching { old.send(Writer().u32(Server.RELOGGED).toByteArray()) } }
                        me = User(name, s).also { users[name] = it }
                        me.send(Writer().u32(Server.LOGIN).bool(true).str("welcome").u32(Ip.toU32("127.0.0.1")).str(Server.md5Hex(pass)).bool(false).toByteArray())
                        if (excluded.isNotEmpty()) me.send(Writer().u32(Server.EXCLUDED_SEARCH_PHRASES).u32(excluded.size).apply { excluded.forEach { str(it) } }.toByteArray())
                    }
                    Server.SET_WAIT_PORT -> me?.port = r.u32().toInt()
                    Server.GET_PEER_ADDRESS -> {
                        val name = r.str(); val u = users[name]
                        me?.send(Writer().u32(Server.GET_PEER_ADDRESS).str(name).u32(Ip.toU32(if (u == null) "0.0.0.0" else "127.0.0.1")).u32(u?.port ?: 0).u32(0).u16(0).toByteArray())
                    }
                    Server.CONNECT_TO_PEER -> {
                        val token = r.u32(); val target = r.str(); val type = r.str()
                        val from = me ?: continue
                        val u = users[target]
                        if (u == null) { from.send(Writer().u32(Server.CANT_CONNECT_TO_PEER).u32(token).toByteArray()); continue }
                        u.send(Writer().u32(Server.CONNECT_TO_PEER).str(from.name).str(type).u32(Ip.toU32("127.0.0.1")).u32(from.port).u32(token).bool(false).u32(0).u32(0).toByteArray())
                    }
                    Server.CANT_CONNECT_TO_PEER -> {
                        val token = r.u32(); val target = r.str()
                        users[target]?.send(Writer().u32(Server.CANT_CONNECT_TO_PEER).u32(token).toByteArray())
                    }
                    Server.FILE_SEARCH -> {
                        val token = r.u32(); val q = r.str(); val from = me ?: continue
                        searches += q
                        val embedded = Writer().u32(Server.EMBEDDED_MESSAGE).raw(Distrib.search(from.name, token, q)).toByteArray()
                        users.values.filter { it !== from }.forEach { runCatching { it.send(embedded) } }
                    }
                    else -> {}
                }
            }
        } catch (_: Exception) {} finally { me?.let { users.remove(it.name, it) }; runCatching { s.close() } }
    }

    override fun close() { runCatching { ss.close() }; users.values.forEach { runCatching { it.sock.close() } }; pool.shutdownNow() }
}
