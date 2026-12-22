package com.fidelis.cast

/**
 * App-facing casting: discovery, one session at a time, its state. The media server starts on
 * first use and listens on all interfaces (the renderer fetches from this machine's LAN address).
 */
class CastController(private val onState: (CastState?) -> Unit) : AutoCloseable {
    private var server: MediaServer? = null
    private var session: CastSession? = null
    @Volatile var renderers: List<Renderer> = emptyList(); private set

    /** SSDP search (a few seconds); blocking. */
    fun discover(timeoutMs: Int = 3000): List<Renderer> = Ssdp.search(timeoutMs).also { renderers = it }

    /** Casts [item] to [r] from [startMs]; blocking. Returns the negotiated format. */
    @Synchronized fun start(r: Renderer, item: CastItem, startMs: Long): CastFormat = start(r, listOf(item), 0, startMs)

    /** Casts a whole queue from [index]; the renderer moves to the next track when one ends. */
    @Synchronized fun start(r: Renderer, items: List<CastItem>, index: Int, startMs: Long): CastFormat {
        session?.close()
        val srv = server ?: MediaServer().also { server = it }
        val s = CastSession(r, srv, onState = onState)
        session = s
        return s.cast(items, index, startMs).also { if (it is CastFormat.Refused) { s.close(); session = null } }
    }

    fun next() = session?.next()
    fun previous() = session?.previous()
    fun setVolume(v: Int) = session?.setVolume(v)

    val active: Boolean get() = session != null
    fun pause() = session?.pause()
    fun play() = session?.play()
    fun seek(ms: Long) = session?.seek(ms)
    @Synchronized fun stop() { session?.close(); session = null; onState(null) }

    override fun close() { stop(); server?.close(); server = null }
}
