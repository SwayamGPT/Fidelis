package com.fidelis.soulseek

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class SoulseekConfig(
    val username: String,
    val password: String,
    val host: String = "server.slsknet.org",
    val port: Int = 2242,
    /** Port we listen on for peers; 0 picks a free one. Behind NAT, peers reach us indirectly anyway. */
    val listenPort: Int = 2234,
    /** Tests only: the port reported to the server instead of the real one (forces indirect connections). */
    val advertisedPort: Int? = null,
    val minorVersion: Int = 1,
    val description: String = "Fidelis: bit-perfect FLAC library.",
    val connectTimeoutMs: Int = 8_000,
    val indirectTimeoutMs: Long = 20_000,
    val uploadSlots: Int = 2,
    val maxQueuedPerUser: Int = 100,
    /** Minimum gap between our searches, so the server does not ban the account for flooding. */
    val minSearchIntervalMs: Long = 2_500,
    val reconnectDelaysMs: List<Long> = listOf(5_000, 15_000, 60_000, 300_000),
    /** Searches from the distributed network handled per second; the rest are dropped to save CPU and battery. */
    val maxSearchesPerSecond: Int = 20,
    val pingIntervalMs: Long = 4 * 60_000,
) {
    override fun toString() = "SoulseekConfig(username=$username, host=$host:$port, listenPort=$listenPort)" // never the password
}

sealed class ClientState {
    object Disconnected : ClientState() { override fun toString() = "disconnected" }
    object Connecting : ClientState() { override fun toString() = "connecting" }
    data class LoggedIn(val motd: String) : ClientState() { override fun toString() = "connected" }
    /** The server refused the login (wrong password, invalid username). No automatic retry. */
    data class Rejected(val reason: String) : ClientState() { override fun toString() = "login refused: $reason" }
    /** The same account logged in elsewhere; we stop until started again. */
    object Relogged : ClientState() { override fun toString() = "logged in from another device" }
    data class Offline(val error: String) : ClientState() { override fun toString() = "offline: $error" }
}

enum class TransferState { REQUESTED, QUEUED_REMOTELY, CONNECTING, TRANSFERRING, COMPLETED, FAILED, CANCELLED;
    val terminal get() = this == COMPLETED || this == FAILED || this == CANCELLED }

/**
 * Receives a streamed download's bytes instead of a `.part` file (streaming). The uploader is asked
 * for [startOffset]; every chunk arrives with its absolute offset.
 */
interface StreamReceiver {
    fun startOffset(): Long
    /** Bytes at [offset]. Return false to stop the transfer. */
    fun accept(offset: Long, buf: ByteArray, len: Int): Boolean
}

/** A download from one peer. Bytes land in `<dest>.part` and are renamed to [dest] when complete. */
class Download internal constructor(val user: String, val path: String, size: Long, val dest: File, private val client: SoulseekClient) {
    /** Set for a streamed download: bytes go to it, not to a file. */
    @Volatile internal var receiver: StreamReceiver? = null
    val streaming: Boolean get() = receiver != null
    /** A download that replaced a stream of the same file: the sender may still be finishing that upload. */
    @Volatile internal var replacedStream = false
    @Volatile var size: Long = size; internal set
    @Volatile var state: TransferState = TransferState.REQUESTED; internal set
    @Volatile var bytes: Long = 0; internal set
    @Volatile var placeInQueue: Long? = null; internal set
    @Volatile var error: String? = null; internal set
    @Volatile internal var token: Long? = null
    @Volatile internal var socket: Socket? = null
    @Volatile var updatedAt: Long = System.currentTimeMillis(); internal set
    val part get() = File(dest.path + ".part")
    fun cancel() = client.cancelDownload(this)
    override fun toString() = "Download($user, ${path.substringAfterLast('\\')}, $state, $bytes/$size${error?.let { ", $it" } ?: ""})"
}

class Upload internal constructor(val user: String, val path: String, val size: Long) {
    @Volatile var state: TransferState = TransferState.REQUESTED; internal set
    @Volatile var bytes: Long = 0; internal set
    @Volatile internal var socket: Socket? = null
}

/** A running search. Results keep arriving until [close]; [results] is a snapshot. */
class SearchHandle internal constructor(val token: Long, val query: String, private val onClose: (SearchHandle) -> Unit) : Closeable {
    private val list = CopyOnWriteArrayList<SearchResult>()
    private val listeners = CopyOnWriteArrayList<(SearchResult) -> Unit>()
    val startedAt = System.currentTimeMillis()
    val results: List<SearchResult> get() = list.toList()
    fun onResult(l: (SearchResult) -> Unit) { listeners += l; list.forEach(l) }
    internal fun add(r: SearchResult) { list += r; listeners.forEach { runCatching { it(r) } } }
    override fun close() = onClose(this)
}

/**
 * A Soulseek client in plain Kotlin/JVM (no slskd), used by the phone and the Windows player.
 *
 * It follows the Nicotine+ protocol documentation: one server connection (login, searches, peer
 * addresses, indirect connection requests), peer `P` connections for messages, `F` connections for
 * file data and, while sharing, a `D` connection to a parent in the distributed search network.
 * Peers are reached directly when possible and otherwise by asking the server to have them
 * connect to us ("PierceFirewall"); the reverse also works, which is what makes a phone behind
 * carrier NAT usable.
 */
class SoulseekClient(val config: SoulseekConfig) : Closeable {
    private val pool = Executors.newCachedThreadPool { Thread(it, "slsk").apply { isDaemon = true } }
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "slsk-timer").apply { isDaemon = true } }
    private val tokens = AtomicLong((System.nanoTime() and 0x3FFF_FFFF) + 1)
    private fun nextToken() = tokens.incrementAndGet() and 0xFFFF_FFFFL

    @Volatile var state: ClientState = ClientState.Disconnected; private set

    /** Phrases the server bans from the search network (sent after login). */
    @Volatile var excludedPhrases: List<String> = emptyList(); private set
    /** The excluded phrases, normalised once when the server sends them. */
    @Volatile private var excludedNorm: List<String> = emptyList()
    /** Distributed searches handled per second at most; the rest are dropped (the network does not need every reply). */
    private val searchWindow = java.util.concurrent.atomic.AtomicLong(0)
    private val searchesInWindow = java.util.concurrent.atomic.AtomicInteger(0)
    private fun allowSearch(): Boolean {
        val sec = System.nanoTime() / 1_000_000_000L
        if (searchWindow.getAndSet(sec) != sec) searchesInWindow.set(0)
        return searchesInWindow.incrementAndGet() <= config.maxSearchesPerSecond
    }

    /** The banned phrase a query contains, if any: the network returns nothing for it. */
    fun blockedPhrase(query: String): String? {
        val q = " ${ShareIndex.normalize(query)} "
        val i = excludedNorm.indexOfFirst { q.contains(" $it ") }
        return if (i < 0) null else excludedPhrases.getOrNull(i) ?: excludedNorm[i]
    }

    /** Connection counters, for diagnosing searches that get no answers. */
    class Stats {
        val incomingDirect = java.util.concurrent.atomic.AtomicInteger()
        val indirectOk = java.util.concurrent.atomic.AtomicInteger()
        val indirectFailed = java.util.concurrent.atomic.AtomicInteger()
        val searchResponses = java.util.concurrent.atomic.AtomicInteger()
        override fun toString() = "peers reached us directly ${incomingDirect.get()} · via the server ${indirectOk.get()} (failed ${indirectFailed.get()}) · search answers ${searchResponses.get()}"
    }
    val stats = Stats()
    private val stateListeners = CopyOnWriteArrayList<(ClientState) -> Unit>()
    fun onState(l: (ClientState) -> Unit) { stateListeners += l }
    private fun setState(s: ClientState) { state = s; log("state: $s"); stateListeners.forEach { runCatching { it(s) } } }

    // A short in-memory log of connection events (never the password), copyable from the app.
    private val events = ArrayDeque<String>()
    private val clock = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT)
    fun log(msg: String) = synchronized(events) { events.addLast("${clock.format(java.util.Date())} $msg"); while (events.size > 400) events.removeFirst() }
    fun logText(): String = synchronized(events) { events.joinToString("\n") }
    val isLoggedIn get() = state is ClientState.LoggedIn
    val username get() = config.username

    @Volatile private var stopped = true
    @Volatile private var server: Socket? = null
    private val serverLock = Any()
    private var listener: ServerSocket? = null
    val listenPort get() = listener?.localPort ?: 0

    // pending work keyed by token or user
    private class Pending(val user: String, val type: String, val future: CompletableFuture<Socket> = CompletableFuture()) {
        @Volatile var directFailed = false
        @Volatile var indirectFailed = false
    }
    private val pierce = ConcurrentHashMap<Long, Pending>()
    /** Tokens of finished connection attempts, so a late second connection is still recognised. */
    private val recentPierce = ConcurrentHashMap<Long, Pair<Pending, Long>>()
    private val addressWaiters = ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableFuture<Server.PeerAddress>>>()
    private val peers = ConcurrentHashMap<String, PeerConn>()
    private val searches = ConcurrentHashMap<Long, SearchHandle>()
    private val folderWaiters = ConcurrentHashMap<Long, CompletableFuture<Peer.FolderContents>>()
    private val transferWaiters = ConcurrentHashMap<Long, CompletableFuture<Peer.TransferResponse>>()
    private val downloads = CopyOnWriteArrayList<Download>()
    private val uploadQueue = ArrayDeque<Upload>()
    private val activeUploads = CopyOnWriteArrayList<Upload>()
    private val searchReplies = Semaphore(4)
    private var lastSearchAt = 0L

    @Volatile private var shares: ShareIndex = ShareIndex.EMPTY
    /** Sharing on/off (e.g. Wi-Fi only on the phone). Off: no search replies, no browsing, no new uploads. */
    @Volatile var sharingEnabled: Boolean = false
        private set
    @Volatile private var averageUploadSpeed: Long = 0

    // distributed network (leaf only: we never accept children)
    @Volatile private var parent: DistribConn? = null
    private val parentCandidates = ConcurrentHashMap<String, DistribConn>()

    // ---- lifecycle --------------------------------------------------------------------------------

    @Synchronized fun start() {
        if (!stopped) return
        stopped = false
        if (listener == null) listener = openListener()
        pool.execute { acceptLoop(listener!!) }
        pool.execute { sessionLoop() }
        timer.scheduleWithFixedDelay({ runCatching { maintenance() } }, 30, 30, TimeUnit.SECONDS)
        timer.scheduleWithFixedDelay({ runCatching { if (isLoggedIn) sendServer(Server.ping()) } }, config.pingIntervalMs, config.pingIntervalMs, TimeUnit.MILLISECONDS)
    }

    private fun openListener(): ServerSocket = try { ServerSocket(config.listenPort) } catch (_: IOException) { ServerSocket(0) }

    override fun close() {
        stopped = true
        runCatching { server?.close() }
        runCatching { listener?.close() }
        peers.values.forEach { it.close() }
        parent?.close(); parentCandidates.values.forEach { it.close() }
        downloads.forEach { d -> d.socket?.let { runCatching { it.close() } } }
        activeUploads.forEach { u -> u.socket?.let { runCatching { it.close() } } }
        pierce.values.forEach { it.future.completeExceptionally(IOException("client closed")) }
        timer.shutdownNow(); pool.shutdownNow()
        setState(ClientState.Disconnected)
    }

    private fun sessionLoop() {
        var attempt = 0
        while (!stopped) {
            setState(ClientState.Connecting)
            val outcome = runCatching { runSession() }
            if (stopped) break
            when (state) {
                is ClientState.Rejected, ClientState.Relogged -> { stopped = true; break }
                is ClientState.LoggedIn -> attempt = 0
                else -> {}
            }
            setState(ClientState.Offline(outcome.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "server closed the connection"))
            val delay = config.reconnectDelaysMs[attempt.coerceAtMost(config.reconnectDelaysMs.lastIndex)]
            attempt++
            Thread.sleep(delay)
        }
    }

    private fun runSession() {
        val s = Socket()
        s.keepAlive = true; s.tcpNoDelay = true
        s.connect(InetSocketAddress(config.host, config.port), config.connectTimeoutMs)
        server = s
        try {
            val input = s.getInputStream().buffered(64 * 1024)
            sendServer(Server.login(config.username, config.password, config.minorVersion))
            s.soTimeout = 30_000
            val first = Reader(Frames.read(input))
            if (first.u32().toInt() != Server.LOGIN) throw ProtocolException("expected login response")
            when (val r = Server.decodeLogin(first)) {
                is Server.LoginRejected -> { setState(ClientState.Rejected(r.reason + (r.detail?.let { " ($it)" } ?: ""))); return }
                is Server.LoggedIn -> { log("logged in; server sees us as ${r.ownIp}; listening on $listenPort"); setState(ClientState.LoggedIn(r.motd)) }
            }
            s.soTimeout = 0
            sendServer(Server.setWaitPort(config.advertisedPort ?: listenPort))
            sendServer(Server.setStatus(Server.STATUS_ONLINE))
            announceShares()
            sendServer(Server.haveNoParent(true))
            sendServer(Server.branchLevel(0))
            sendServer(Server.branchRoot(config.username))
            sendServer(Server.acceptChildren(false))
            while (!stopped) {
                val r = Reader(Frames.read(input))
                val code = r.u32().toInt()
                runCatching { onServer(code, r) }
            }
        } finally {
            server = null
            runCatching { s.close() }
            dropParent()
        }
    }

    internal fun sendServer(body: ByteArray) {
        val s = server ?: throw IOException("not connected to the server")
        synchronized(serverLock) { Frames.write(s.getOutputStream(), body) }
    }

    private fun onServer(code: Int, r: Reader) {
        when (code) {
            Server.GET_PEER_ADDRESS -> {
                val a = Server.decodePeerAddress(r)
                addressWaiters.remove(a.user)?.forEach { it.complete(a) }
            }
            Server.CONNECT_TO_PEER -> {
                // (decoded below; logged in answerIndirect)
                val req = Server.decodeConnectToPeer(r)
                pool.execute { answerIndirect(req) }
            }
            Server.FILE_SEARCH -> { val user = r.str(); val token = r.u32(); val q = r.str(); onSearchRequest(user, token, q) }
            Server.CANT_CONNECT_TO_PEER -> {
                val p = pierce[r.u32()] ?: return
                p.indirectFailed = true
                if (p.directFailed) p.future.completeExceptionally(IOException("${p.user} is unreachable"))
            }
            Server.POSSIBLE_PARENTS -> { val list = Server.decodePossibleParents(r); if (sharingEnabled && parent == null) list.take(5).forEach { p -> pool.execute { tryParent(p) } } }
            Server.EMBEDDED_MESSAGE -> {
                if (r.u8() == Distrib.SEARCH) Distrib.decodeSearch(r)?.let { onSearchRequest(it.user, it.token, it.query) }
            }
            Server.RESET_DISTRIBUTED -> dropParent()
            Server.EXCLUDED_SEARCH_PHRASES -> {
                val list = Server.decodeExcludedPhrases(r)
                val pairs = list.map { it to ShareIndex.normalize(it) }.filter { it.second.isNotBlank() }
                excludedPhrases = pairs.map { it.first }; excludedNorm = pairs.map { it.second }
                log("server: ${excludedPhrases.size} banned search phrases")
            }
            Server.RELOGGED -> { setState(ClientState.Relogged); stopped = true; runCatching { server?.close() } }
        }
    }

    // ---- connections ------------------------------------------------------------------------------

    private fun peerAddress(user: String): Server.PeerAddress {
        val f = CompletableFuture<Server.PeerAddress>()
        addressWaiters.computeIfAbsent(user) { CopyOnWriteArrayList() } += f
        sendServer(Server.getPeerAddress(user))
        return f.get(10, TimeUnit.SECONDS)
    }

    /**
     * Opens a connection of [type] to [user]: a direct attempt and an indirect request race; the
     * first that works wins (modern peer connection order in the protocol doc).
     */
    internal fun connect(user: String, type: String): Socket {
        val token = nextToken()
        val p = Pending(user, type)
        pierce[token] = p
        try {
            sendServer(Server.connectToPeer(token, user, type))
            pool.execute {
                val sock = runCatching {
                    val a = peerAddress(user)
                    if (a.port == 0 || a.ip == "0.0.0.0") throw IOException("no address")
                    Socket().apply { connect(InetSocketAddress(a.ip, a.port), config.connectTimeoutMs); tcpNoDelay = true }
                        .also { s -> Frames.write(s.getOutputStream(), PeerInit.peerInit(config.username, type)) }
                }.getOrNull()
                if (sock != null) { if (!p.future.complete(sock)) surplus(sock, user, type) }
                else { p.directFailed = true; if (p.indirectFailed) p.future.completeExceptionally(IOException("$user is unreachable")) }
            }
            return try { p.future.get(config.indirectTimeoutMs, TimeUnit.MILLISECONDS) }
            catch (e: java.util.concurrent.TimeoutException) { log("connect $type to $user: no answer (direct and via server)"); throw IOException("$user did not answer") }
            catch (e: java.util.concurrent.ExecutionException) { throw (e.cause as? IOException) ?: IOException(e.cause) }
        } finally { pierce.remove(token); recentPierce[token] = p to System.currentTimeMillis() }
    }

    /**
     * Both the direct and the indirect attempt worked. The peer may already be sending on either,
     * so a surplus message connection stays open as an extra reader; a surplus file connection is closed.
     */
    private fun surplus(s: Socket, user: String, type: String) {
        if (type == "P") PeerConn(user, s).start(primary = false) else runCatching { s.close() }
    }

    /** The server tells us a peer wants a connection it could not open itself: we connect to it. */
    private fun answerIndirect(req: Server.ConnectRequest) {
        val s = try {
            Socket().apply { connect(InetSocketAddress(req.ip, req.port), config.connectTimeoutMs); tcpNoDelay = true }
                .also { Frames.write(it.getOutputStream(), PeerInit.pierceFirewall(req.token)) }
        } catch (_: IOException) {
            stats.indirectFailed.incrementAndGet()
            log("server asked us to connect to ${req.user} (${req.type}) at ${req.ip}:${req.port}: failed")
            runCatching { sendServer(Server.cantConnectToPeer(req.token, req.user)) }; return
        }
        stats.indirectOk.incrementAndGet()
        log("connected to ${req.user} (${req.type}) at ${req.ip}:${req.port} via the server")
        accepted(s, req.user, req.type)
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!stopped && !ss.isClosed) {
            val s = try { ss.accept() } catch (_: IOException) { break }
            pool.execute {
                try {
                    s.soTimeout = 30_000; s.tcpNoDelay = true
                    val r = Reader(Frames.read(s.getInputStream()))
                    when (r.u8()) {
                        PeerInit.PIERCE_FIREWALL -> {
                            val token = r.u32()
                            val p = pierce[token]
                            when {
                                p != null && p.future.complete(s) -> {}
                                p != null -> surplus(s, p.user, p.type)
                                else -> recentPierce[token]?.first?.let { surplus(s, it.user, it.type) } ?: s.close()
                            }
                        }
                        PeerInit.PEER_INIT -> { val user = r.str(); val type = r.str(); stats.incomingDirect.incrementAndGet(); log("$user connected to us directly ($type)"); accepted(s, user, type) }
                        else -> s.close()
                    }
                } catch (_: Exception) { runCatching { s.close() } }
            }
        }
    }

    /** A connection is up (either direction) and the next bytes belong to [type]. */
    private fun accepted(s: Socket, user: String, type: String) {
        when (type) {
            "P" -> PeerConn(user, s).start()
            "F" -> pool.execute { incomingFile(user, s) }
            "D" -> if (sharingEnabled && parent == null) DistribConn(user, s).start() else runCatching { s.close() }
            else -> runCatching { s.close() }
        }
    }

    private fun peer(user: String): PeerConn {
        peers[user]?.takeIf { it.open }?.let { return it }
        val c = PeerConn(user, connect(user, "P"))
        peers[user] = c; c.start(primary = false)
        return c
    }

    inner class PeerConn(val user: String, private val s: Socket) {
        @Volatile var open = true; private set
        private val out: OutputStream = s.getOutputStream()
        fun send(body: ByteArray) = synchronized(this) { Frames.write(out, body) }
        /** [primary]: becomes the connection we send on, unless an open one exists. */
        fun start(primary: Boolean = true): PeerConn {
            if (primary) peers.compute(user) { _, old -> if (old != null && old.open) old else this }
            pool.execute {
                try {
                    s.soTimeout = 5 * 60_000
                    val input = s.getInputStream().buffered(64 * 1024)
                    while (open && !stopped) {
                        val r = Reader(Frames.read(input))
                        val code = r.u32().toInt()
                        try { onPeer(this, code, r) } catch (_: ProtocolException) {}
                    }
                } catch (_: Exception) {} finally { close() }
            }
            return this
        }
        fun close() { open = false; runCatching { s.close() }; peers.remove(user, this) }
    }

    private fun onPeer(c: PeerConn, code: Int, r: Reader) {
        when (code) {
            Peer.FILE_SEARCH_RESPONSE -> {
                val res = Peer.decodeFileSearchResponse(r); stats.searchResponses.incrementAndGet()
                val h = searches[res.token]
                log("results from ${c.user}: ${res.files.size} files (${res.files.count { it.extension == "flac" }} FLAC)" + if (h == null) ", for a search no longer open" else "")
                h?.add(res.copy(username = c.user))
            }
            Peer.TRANSFER_REQUEST -> onTransferRequest(c, Peer.decodeTransferRequest(r))
            Peer.TRANSFER_RESPONSE -> { val t = Peer.decodeTransferResponse(r); transferWaiters.remove(t.token)?.complete(t) }
            Peer.QUEUE_UPLOAD -> onQueueUpload(c, r.str())
            Peer.PLACE_IN_QUEUE_RESPONSE -> { val path = r.str(); val place = r.u32(); findDownload(c.user, path)?.let { it.placeInQueue = place; if (it.state == TransferState.REQUESTED) it.state = TransferState.QUEUED_REMOTELY; touch(it) } }
            Peer.PLACE_IN_QUEUE_REQUEST -> { val path = r.str(); val place = synchronized(uploadQueue) { uploadQueue.indexOfFirst { it.user == c.user && it.path == path } }
                if (place >= 0) c.send(Peer.placeInQueueResponse(path, place + 1L)) }
            Peer.UPLOAD_FAILED -> { val path = r.str(); findDownload(c.user, path)?.let {
                // The message names only the path. A stream restarted at a new offset (a seek) gets the
                // sender's report about the transfer it just cancelled: only a stream that has been offered
                // a transfer (CONNECTING) can be the one that failed.
                val stale = (it.streaming || it.replacedStream) && it.state == TransferState.QUEUED_REMOTELY
                // The sender dropped our new queue request as a duplicate while that old upload ran: ask again.
                if (stale) pool.execute { runCatching { c.send(Peer.queueUpload(path)) } }
                if (it.state != TransferState.TRANSFERRING && !stale) failDownload(it, "the sender's upload failed") } }
            Peer.UPLOAD_DENIED -> { val path = r.str(); val why = r.str(); findDownload(c.user, path)?.let { failDownload(it, "refused: $why") } }
            Peer.SHARED_FILE_LIST_REQUEST -> c.send(Peer.sharedFileListResponse(if (sharingEnabled) shares.folders else emptyList()))
            Peer.USER_INFO_REQUEST -> c.send(Peer.userInfoResponse(UserInfo(config.description, config.uploadSlots, synchronized(uploadQueue) { uploadQueue.size.toLong() }, slotFree())))
            Peer.FOLDER_CONTENTS_REQUEST -> { val token = r.u32(); val folder = r.str(); c.send(Peer.folderContentsResponse(token, folder, if (sharingEnabled) shares.folderContents(folder) else emptyList())) }
            Peer.FOLDER_CONTENTS_RESPONSE -> { val f = Peer.decodeFolderContents(r); folderWaiters.remove(f.token)?.complete(f) }
        }
    }

    // ---- searching --------------------------------------------------------------------------------

    /** Starts a network-wide search. Results stream into the handle until it is closed. */
    fun search(query: String): SearchHandle {
        synchronized(this) {
            val wait = lastSearchAt + config.minSearchIntervalMs - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastSearchAt = System.currentTimeMillis()
        }
        val h = SearchHandle(nextToken(), query) { searches.remove(it.token) }
        searches[h.token] = h
        sendServer(Server.fileSearch(h.token, query))
        log("search sent: \"$query\"" + (blockedPhrase(query)?.let { " (contains banned phrase \"$it\")" } ?: ""))
        return h
    }

    /** Lists a folder (with subfolders) on a peer: used to fetch a whole album from one search hit. */
    fun folderContents(user: String, folder: String, timeoutMs: Long = 30_000): List<FileInfo> {
        val token = nextToken()
        val f = CompletableFuture<Peer.FolderContents>().also { folderWaiters[token] = it }
        try {
            peer(user).send(Peer.folderContentsRequest(token, folder))
            return f.get(timeoutMs, TimeUnit.MILLISECONDS).folders.flatMap { it.files }
        } finally { folderWaiters.remove(token) }
    }

    // ---- downloading ------------------------------------------------------------------------------

    val activeDownloads: List<Download> get() = downloads.filter { !it.state.terminal }
    fun download(user: String, path: String): Download? = findDownload(user, path)
    /** The newest download of this file, finished or not. */
    fun lastDownload(user: String, path: String): Download? = downloads.lastOrNull { it.user == user && it.path == path }
    private fun findDownload(user: String, path: String) = downloads.lastOrNull { it.user == user && it.path == path && !it.state.terminal }
    private fun touch(d: Download) { d.updatedAt = System.currentTimeMillis() }

    /**
     * Asks [user] to send [path]. Resumes from `<dest>.part` when it exists. Returns the existing
     * download if one is already running for the same file; a stream of it is replaced (Save to library
     * after streaming: the download resumes after the stream's cached bytes).
     */
    fun download(user: String, path: String, size: Long, dest: File): Download {
        synchronized(downloads) {
            findDownload(user, path)?.let { if (it.receiver == null) return it; cancelDownload(it) }
            // A stream of this file (running, or just cancelled by Save to library): the sender may still be uploading it.
            val replaced = lastDownload(user, path)?.let { it.receiver != null && System.currentTimeMillis() - it.updatedAt < 120_000 } ?: false
            downloads.removeIf { it.state.terminal && it.user == user && it.path == path }
            val d = Download(user, path, size, dest, this).also { it.replacedStream = replaced }
            downloads += d
            pool.execute {
                // Marked queued before sending: on a fast link the whole transfer can finish before send() returns.
                try { d.state = TransferState.QUEUED_REMOTELY; touch(d); peer(user).send(Peer.queueUpload(path)) }
                catch (e: Exception) { failDownload(d, e.message ?: "could not reach $user"); return@execute }
                // The sender drops a queue request for a file it is still uploading (the stream it replaces):
                // ask again while there is no answer.
                if (replaced) repeat(3) {
                    try { Thread.sleep(3_000) } catch (_: InterruptedException) { return@execute }
                    if (d.state != TransferState.QUEUED_REMOTELY || d.placeInQueue != null) return@execute
                    requeue(d)
                }
            }
            return d
        }
    }

    /**
     * Streams [path] from [user] into [receiver], starting at the offset it asks for (the protocol's
     * resume offset). A running stream of the same file is replaced; a normal download of it is not
     * disturbed (the stream is refused).
     */
    fun stream(user: String, path: String, size: Long, receiver: StreamReceiver): Download {
        synchronized(downloads) {
            findDownload(user, path)?.let { if (it.receiver == null) throw IllegalStateException("$path is already being downloaded"); cancelDownload(it) }
            val d = Download(user, path, size, File(""), this).also { it.receiver = receiver }
            downloads += d
            pool.execute {
                try { d.state = TransferState.QUEUED_REMOTELY; touch(d); peer(user).send(Peer.queueUpload(path)) }
                catch (e: Exception) { failDownload(d, e.message ?: "could not reach $user") }
            }
            return d
        }
    }

    /** Asks the sender again to queue [d] (a request it dropped, e.g. while an earlier upload of the file ran). */
    fun requeue(d: Download) {
        if (d.state.terminal || d.state == TransferState.TRANSFERRING) return
        pool.execute { runCatching { peer(d.user).send(Peer.queueUpload(d.path)) } }
    }

    internal fun cancelDownload(d: Download) {
        if (d.state.terminal) return
        d.state = TransferState.CANCELLED; d.error = "cancelled"; touch(d)
        d.socket?.let { runCatching { it.close() } }
    }

    private fun failDownload(d: Download, why: String) {
        log("download from ${d.user} failed: $why")
        if (d.state.terminal) return
        d.error = why; d.state = TransferState.FAILED; touch(d)
        d.socket?.let { runCatching { it.close() } }
    }

    /** The uploader is ready (direction 1): accept if we asked for this file. */
    private fun onTransferRequest(c: PeerConn, t: Peer.TransferRequest) {
        if (t.direction == Peer.DIRECTION_DOWNLOAD) {
            // Legacy download request (slskd, Seeker): queue it like QueueUpload and answer "Queued".
            c.send(Peer.transferResponse(t.token, false, Reasons.QUEUED)); onQueueUpload(c, t.path); return
        }
        val d = findDownload(c.user, t.path)
        if (d == null) { c.send(Peer.transferResponse(t.token, false, Reasons.CANCELLED)); return }
        val size = t.size?.takeIf { it > 0 } ?: d.size
        if (size != d.size && d.receiver != null) {
            // A stream never mixes two versions of a file (C3): the source changed.
            c.send(Peer.transferResponse(t.token, false, Reasons.CANCELLED)); failDownload(d, "the file changed at the sender (size $size, expected ${d.size})"); return
        }
        if (size != d.size) { d.part.delete(); d.size = size }
        d.token = t.token; d.state = TransferState.CONNECTING; touch(d)
        c.send(Peer.transferResponse(t.token, true))
    }

    /** An `F` connection: the uploader sends the transfer token, we answer with our offset. */
    private fun incomingFile(user: String, s: Socket) {
        try {
            s.soTimeout = 60_000
            val input = s.getInputStream()
            val token = Reader(Frames.readExactly(input, 4)).u32()
            val d = downloads.lastOrNull { it.user == user && it.token == token && !it.state.terminal }
            if (d == null) { s.close(); return }
            receive(d, s, input)
        } catch (_: Exception) { runCatching { s.close() } }
    }

    private fun receive(d: Download, s: Socket, input: InputStream) {
        d.socket = s
        d.receiver?.let { r -> receiveStream(d, r, s, input); return }
        try {
            d.dest.parentFile?.mkdirs()
            RandomAccessFile(d.part, "rw").use { raf ->
                var offset = raf.length().coerceAtMost(d.size)
                raf.setLength(offset); raf.seek(offset)
                s.getOutputStream().apply { write(Writer().u64(offset).toByteArray()); flush() }
                d.bytes = offset; d.state = TransferState.TRANSFERRING; touch(d)
                val buf = ByteArray(64 * 1024)
                while (offset < d.size) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), d.size - offset).toInt())
                    if (n < 0) throw IOException("connection closed at $offset of ${d.size} bytes")
                    raf.write(buf, 0, n); offset += n; d.bytes = offset; touch(d)
                    if (d.state == TransferState.CANCELLED) return
                }
            }
            Files.move(d.part.toPath(), d.dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            d.state = TransferState.COMPLETED; d.error = null; touch(d)
        } catch (e: Exception) {
            if (d.state != TransferState.CANCELLED) failDownload(d, (e as? SocketTimeoutException)?.let { "transfer stalled" } ?: (e.message ?: "transfer failed"))
        } finally { runCatching { s.close() }; d.socket = null }
    }

    private fun receiveStream(d: Download, r: StreamReceiver, s: Socket, input: InputStream) {
        try {
            var offset = r.startOffset().coerceIn(0, d.size)
            s.getOutputStream().apply { write(Writer().u64(offset).toByteArray()); flush() }
            d.bytes = offset; d.state = TransferState.TRANSFERRING; touch(d)
            val buf = ByteArray(64 * 1024)
            while (offset < d.size) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), d.size - offset).toInt())
                if (n < 0) throw IOException("connection closed at $offset of ${d.size} bytes")
                if (d.state == TransferState.CANCELLED) return
                if (!r.accept(offset, buf, n)) { cancelDownload(d); return }
                offset += n; d.bytes = offset; touch(d)
            }
            d.state = TransferState.COMPLETED; d.error = null; touch(d)
        } catch (e: Exception) {
            if (d.state != TransferState.CANCELLED) failDownload(d, (e as? SocketTimeoutException)?.let { "transfer stalled" } ?: (e.message ?: "transfer failed"))
        } finally { runCatching { s.close() }; d.socket = null }
    }

    // ---- sharing ----------------------------------------------------------------------------------

    val sharedFileCount get() = shares.fileCount
    fun setShares(index: ShareIndex) { shares = index; runCatching { if (isLoggedIn) announceShares() } }

    fun setSharing(enabled: Boolean) {
        if (sharingEnabled == enabled) return
        sharingEnabled = enabled
        if (!enabled) {
            activeUploads.forEach { u -> u.socket?.let { runCatching { it.close() } } }
            dropParent()
        } else pool.execute { pumpUploads() }
        runCatching { if (isLoggedIn) announceShares() }
    }

    private fun announceShares() =
        if (sharingEnabled) sendServer(Server.sharedFoldersFiles(shares.folderCount, shares.fileCount)) else sendServer(Server.sharedFoldersFiles(0, 0))

    val uploads: List<Upload> get() = activeUploads.toList() + synchronized(uploadQueue) { uploadQueue.toList() }
    @Volatile private var uploadSlots = config.uploadSlots
    /** Upload speed limit for all uploads together, bytes per second (0 = unlimited). */
    @Volatile var uploadLimitBps: Long = 0; private set

    /** Per-service controls: upload slots and the total upload speed limit. */
    fun setUploadLimits(slots: Int, limitBps: Long) { uploadSlots = slots.coerceIn(0, 20); uploadLimitBps = limitBps.coerceAtLeast(0) }

    private fun slotFree() = sharingEnabled && activeUploads.size < uploadSlots

    private fun onSearchRequest(user: String, token: Long, query: String) {
        if (!sharingEnabled || user == config.username || !allowSearch()) return
        // The server's banned phrases: never answer them, and never offer paths containing them.
        if (blockedPhrase(query) != null) return
        val hits = shares.match(query, excluded = excludedNorm)
        if (hits.isEmpty() || !searchReplies.tryAcquire()) return
        pool.execute {
            try {
                val q = synchronized(uploadQueue) { uploadQueue.size.toLong() }
                peer(user).send(Peer.fileSearchResponse(config.username, token, hits, slotFree(), averageUploadSpeed.coerceAtLeast(1), q))
            } catch (_: Exception) {} finally { searchReplies.release() }
        }
    }

    private fun onQueueUpload(c: PeerConn, path: String) {
        val e = if (sharingEnabled) shares[path] else null
        if (e == null) { c.send(Peer.uploadDenied(path, Reasons.NOT_SHARED)); return }
        synchronized(uploadQueue) {
            if (uploadQueue.any { it.user == c.user && it.path == path } || activeUploads.any { it.user == c.user && it.path == path }) return
            if (uploadQueue.count { it.user == c.user } >= config.maxQueuedPerUser) { c.send(Peer.uploadDenied(path, Reasons.TOO_MANY_FILES)); return }
            uploadQueue.addLast(Upload(c.user, path, e.info.size))
        }
        pool.execute { pumpUploads() }
    }

    private fun pumpUploads() {
        while (sharingEnabled && !stopped) {
            val u = synchronized(uploadQueue) {
                if (activeUploads.size >= uploadSlots) return
                // One active upload per user at a time, like other clients.
                val next = uploadQueue.firstOrNull { q -> activeUploads.none { it.user == q.user } } ?: return
                uploadQueue.remove(next); activeUploads += next; next
            }
            pool.execute { try { sendFile(u) } finally { activeUploads.remove(u); pumpUploads() } }
        }
    }

    private fun sendFile(u: Upload) {
        val e = shares[u.path] ?: return
        val token = nextToken()
        val waiter = CompletableFuture<Peer.TransferResponse>().also { transferWaiters[token] = it }
        try {
            val c = peer(u.user)
            c.send(Peer.transferRequest(Peer.TransferRequest(Peer.DIRECTION_UPLOAD, token, u.path, e.info.size)))
            val resp = waiter.get(60, TimeUnit.SECONDS)
            if (!resp.allowed) { u.state = TransferState.CANCELLED; return }
            u.state = TransferState.CONNECTING
            val s = connect(u.user, "F"); u.socket = s
            s.use {
                s.soTimeout = 60_000
                val out = s.getOutputStream()
                out.write(Writer().u32(token).toByteArray()); out.flush()
                val offset = Reader(Frames.readExactly(s.getInputStream(), 8)).u64().coerceIn(0, e.info.size)
                u.state = TransferState.TRANSFERRING
                val started = System.currentTimeMillis()
                e.open().use { input ->
                    var skipped = 0L
                    while (skipped < offset) { val n = input.skip(offset - skipped); if (n <= 0) throw IOException("cannot seek"); skipped += n }
                    val buf = ByteArray(64 * 1024); var sent = offset
                    while (sent < e.info.size) {
                        if (!sharingEnabled) throw IOException("sharing paused")
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), e.info.size - sent).toInt())
                        if (n < 0) throw IOException("file shorter than shared size")
                        out.write(buf, 0, n); sent += n; u.bytes = sent
                        // The limit is shared by every running upload.
                        val limit = uploadLimitBps
                        if (limit > 0) {
                            val perUpload = (limit / activeUploads.size.coerceAtLeast(1)).coerceAtLeast(1)
                            val due = started + (sent - offset) * 1000 / perUpload
                            val wait = due - System.currentTimeMillis()
                            if (wait > 0) Thread.sleep(minOf(wait, 2_000))
                        }
                    }
                    out.flush()
                    val secs = ((System.currentTimeMillis() - started) / 1000.0).coerceAtLeast(0.1)
                    averageUploadSpeed = ((sent - offset) / secs).toLong()
                }
                // The downloader closes the connection when it has everything.
                runCatching { s.soTimeout = 30_000; s.getInputStream().read() }
                u.state = TransferState.COMPLETED
            }
        } catch (_: Exception) {
            if (u.state != TransferState.COMPLETED) {
                u.state = TransferState.FAILED
                runCatching { peers[u.user]?.send(Peer.uploadFailed(u.path)) }
            }
        } finally { transferWaiters.remove(token); u.socket = null }
    }

    // ---- distributed network (search requests from others, only while sharing) -------------------

    private fun tryParent(p: Server.Parent) {
        if (parent != null || parentCandidates.containsKey(p.user)) return
        val s = try {
            Socket().apply { connect(InetSocketAddress(p.ip, p.port), config.connectTimeoutMs) }.also { Frames.write(it.getOutputStream(), PeerInit.peerInit(config.username, "D")) }
        } catch (_: IOException) { runCatching { connect(p.user, "D") }.getOrNull() } ?: return
        DistribConn(p.user, s).start()
    }

    private fun adopt(c: DistribConn) {
        synchronized(parentCandidates) {
            if (parent != null) { if (parent !== c) c.close(); return }
            parent = c
            parentCandidates.values.filter { it !== c }.forEach { it.close() }
        }
        runCatching {
            sendServer(Server.haveNoParent(false))
            sendServer(Server.branchLevel((c.level ?: 0) + 1))
            sendServer(Server.branchRoot(c.root ?: c.user))
        }
    }

    private fun dropParent() {
        val p = parent ?: return
        parent = null; p.close()
        runCatching { sendServer(Server.haveNoParent(true)); sendServer(Server.branchLevel(0)); sendServer(Server.branchRoot(config.username)) }
    }

    inner class DistribConn(val user: String, private val s: Socket) {
        @Volatile var level: Int? = null
        @Volatile var root: String? = null
        fun start() {
            parentCandidates[user] = this
            pool.execute {
                try {
                    s.soTimeout = 10 * 60_000
                    val input = s.getInputStream().buffered(64 * 1024)
                    while (!stopped && sharingEnabled) {
                        val r = Reader(Frames.read(input))
                        when (r.u8()) {
                            Distrib.BRANCH_LEVEL -> level = r.i32()
                            Distrib.BRANCH_ROOT -> root = r.str()
                            Distrib.SEARCH -> Distrib.decodeSearch(r)?.let { q ->
                                if (parent == null && level != null) adopt(this)
                                if (parent === this) onSearchRequest(q.user, q.token, q.query)
                            }
                            Distrib.EMBEDDED -> if (r.u8() == Distrib.SEARCH) Distrib.decodeSearch(r)?.let { q -> if (parent === this) onSearchRequest(q.user, q.token, q.query) }
                        }
                    }
                } catch (_: Exception) {} finally {
                    close()
                    if (parent === this) dropParent()
                }
            }
        }
        fun close() { runCatching { s.close() }; parentCandidates.remove(user, this) }
    }

    // ---- housekeeping -----------------------------------------------------------------------------

    private fun maintenance() {
        if (!isLoggedIn) return
        val now = System.currentTimeMillis()
        // Ask queued senders where we are in their queue, at most every few minutes.
        downloads.filter { it.state == TransferState.QUEUED_REMOTELY && now - it.updatedAt > 3 * 60_000 }.forEach { d ->
            pool.execute { runCatching { peer(d.user).send(Peer.placeInQueueRequest(d.path)); touch(d) } }
        }
        downloads.removeIf { it.state.terminal && now - it.updatedAt > 60 * 60_000 }
        searches.values.filter { now - it.startedAt > 10 * 60_000 }.forEach { it.close() }
        recentPierce.entries.removeIf { now - it.value.second > 120_000 }
    }
}
