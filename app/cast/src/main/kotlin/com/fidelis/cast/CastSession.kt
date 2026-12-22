package com.fidelis.cast

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Decoders
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** What the UI shows while casting. */
data class CastState(
    val renderer: String,
    val title: String,
    val format: CastFormat,
    val transport: String = "STARTING",
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val connected: Boolean = true,
    val error: String? = null,
    /** Bytes of the media the renderer has received (union of ranges) and the total. */
    val deliveredBytes: Long = 0,
    val totalBytes: Long = 0,
    /** Position in the cast queue and its length. */
    val index: Int = 0,
    val count: Int = 1,
    /** The renderer's own volume (0..100), when it reports one. */
    val volume: Int? = null,
) {
    /** The claim, limited to what is known: delivery, not what the renderer does with it. */
    val status: String get() = when (format) {
        is CastFormat.Original -> if (deliveredBytes >= totalBytes && totalBytes > 0) "Cast · Original FLAC delivered" else "Cast · Original FLAC (${pct()}% delivered)"
        is CastFormat.Wav, is CastFormat.L16 -> if (deliveredBytes >= totalBytes && totalBytes > 0) "Cast · LPCM delivered (bit-exact decode)" else "Cast · LPCM (${pct()}% delivered)"
        is CastFormat.Refused -> "Cast refused: ${format.why}"
    }
    private fun pct() = if (totalBytes <= 0) 0 else (deliveredBytes * 100 / totalBytes)
    val note: String get() = "Delivery is verified; what the renderer does after receiving the file (its DSP, its DAC) is not."
}

/** The track to cast. */
data class CastItem(val title: String, val artist: String, val album: String, val open: () -> ByteSource)

/**
 * One cast to one renderer: negotiates the format (original FLAC, else bit-exact WAV/L16, else
 * refuse), serves it, drives AVTransport, polls the position every second, and after a dropped
 * connection or a renderer that lost the media, sets the media again and resumes at the last
 * position.
 */
class CastSession(
    private val renderer: Renderer,
    private val server: MediaServer,
    private val host: String = localAddress(),
    private val soap: Soap = Soap(),
    private val pollMs: Long = 1000,
    private val onState: (CastState) -> Unit = {},
) : AutoCloseable {
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fidelis-cast").apply { isDaemon = true } }
    private var poller: ScheduledFuture<*>? = null
    @Volatile var state: CastState? = null; private set
    private var media: String? = null
    private var item: CastItem? = null
    private var queue: List<CastItem> = emptyList()
    private var index = 0
    private var monitor: AutoCloseable? = null
    private var wantPlaying = false
    private var lastPositionMs = 0L

    private fun avt(action: String, vararg args: Pair<String, String>) = soap.call(renderer.avTransport, Soap.AVT, action, listOf("InstanceID" to "0") + args)

    /** Starts [item] at [startMs]. Returns the negotiated format (Refused = nothing was sent). */
    fun cast(item: CastItem, startMs: Long = 0): CastFormat = cast(listOf(item), 0, startMs)

    /**
     * Casts a queue from [start] at [startMs]; when a track ends on the renderer the next one is
     * set and played (tracks the renderer refuses are skipped and named in the state).
     */
    fun cast(items: List<CastItem>, start: Int, startMs: Long = 0): CastFormat = run(exec) {
        queue = items; index = start.coerceIn(0, items.size - 1)
        if (monitor == null) monitor = runCatching { Ssdp.monitor(renderer.usn) { gone() } }.getOrNull()
        prepare(startMs)
    }

    /** The renderer said goodbye (ssdp:byebye): report it; polling keeps trying and resumes if it returns. */
    private fun gone() { state?.let { publish(it.copy(connected = false, error = "${renderer.name} left the network")) } }

    fun next() = run(exec) { if (index + 1 < queue.size) { index++; prepare(0) } else null }
    fun previous() = run(exec) { if ((state?.positionMs ?: 0) > 3000 || index == 0) { avt("Seek", "Unit" to "REL_TIME", "Target" to hms(0)); null } else { index--; prepare(0) } }

    /** Sets the renderer's own volume (RenderingControl), 0..100. */
    fun setVolume(v: Int) = run(exec) {
        renderer.renderingControl?.let { soap.call(it, Soap.RC, "SetVolume", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to v.coerceIn(0, 100).toString())) }
        state?.let { publish(it.copy(volume = v)) }; Unit
    }

    private fun prepare(startMs: Long): CastFormat {
        val item = queue[index]
        this.item = item
        val (rate, bits, ch, durationMs) = Decoders.open(item.open()).use { d -> listOf(d.info.sampleRate.toLong(), d.info.bitsPerSample.toLong(), d.info.channels.toLong(), d.info.durationMs) }
        val sinks = renderer.connectionManager?.let { runCatching { soap.call(it, Soap.CM, "GetProtocolInfo", emptyList())["Sink"] }.getOrNull() }
        val format = if (sinks == null) CastFormat.Original("audio/flac") // no ConnectionManager: offer the original
            else CastNegotiator.choose(sinks, rate.toInt(), bits.toInt(), ch.toInt())
        if (format is CastFormat.Refused) {
            publish(CastState(renderer.name, item.title, format, index = index, count = queue.size))
            // In a queue, skip a track the renderer cannot take; the first one's refusal is returned.
            if (wantPlaying && index + 1 < queue.size) { index++; return prepare(0) }
            return format
        }
        val name = UUID.randomUUID().toString() + when (format) { is CastFormat.Original -> ".flac"; is CastFormat.Wav -> ".wav"; else -> ".pcm" }
        media?.let { server.unregister(it) }
        val m = when (format) {
            is CastFormat.Original -> FileMedia(item.open(), format.mime)
            is CastFormat.Wav -> PcmMedia(item.open, wav = true)
            else -> PcmMedia(item.open, wav = false)
        }
        server.register(name, m); media = name
        publish(CastState(renderer.name, item.title, format, durationMs = durationMs, totalBytes = m.length, index = index, count = queue.size, volume = volume()))
        lastPositionMs = startMs
        load(startMs)
        wantPlaying = true
        poller?.cancel(false)
        poller = exec.scheduleWithFixedDelay({ poll() }, pollMs, pollMs, TimeUnit.MILLISECONDS)
        return format
    }

    private fun mimeOf(f: CastFormat) = when (f) { is CastFormat.Original -> f.mime; is CastFormat.Wav -> f.mime; is CastFormat.L16 -> f.mime; else -> "" }

    private fun load(startMs: Long) {
        val st = state ?: return
        val url = "http://$host:${server.port}/media/$media"
        val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""" +
            """<item id="1" parentID="0" restricted="1"><dc:title>${Soap.escape(st.title)}</dc:title><dc:creator>${Soap.escape(item?.artist.orEmpty())}</dc:creator>""" +
            """<upnp:album>${Soap.escape(item?.album.orEmpty())}</upnp:album><upnp:class>object.item.audioItem.musicTrack</upnp:class>""" +
            """<res protocolInfo="http-get:*:${mimeOf(st.format)}:*" size="${st.totalBytes}">${Soap.escape(url)}</res></item></DIDL-Lite>"""
        avt("SetAVTransportURI", "CurrentURI" to url, "CurrentURIMetaData" to didl)
        avt("Play", "Speed" to "1")
        if (startMs > 1000) avt("Seek", "Unit" to "REL_TIME", "Target" to hms(startMs))
    }

    private fun poll() {
        val st = state ?: return
        try {
            val pos = avt("GetPositionInfo")
            val tr = avt("GetTransportInfo")["CurrentTransportState"] ?: "UNKNOWN"
            val p = parseHms(pos["RelTime"]); val d = parseHms(pos["TrackDuration"]).takeIf { it > 0 } ?: st.durationMs
            // The renderer lost the media (rebooted, or the network dropped long enough): load it again.
            // The track ended on the renderer: next in the queue.
            if (wantPlaying && st.connected && tr == "STOPPED" && d > 0 && lastPositionMs >= d - 2500) {
                if (index + 1 < queue.size) { index++; prepare(0); return }
                wantPlaying = false
            }
            if (wantPlaying && (tr == "NO_MEDIA_PRESENT" || (tr == "STOPPED" && !st.connected))) { load(lastPositionMs); publish(st.copy(connected = true, error = null, transport = "RESUMED")); return }
            if (p > 0) lastPositionMs = p
            val cov = media?.let { server.coverage(it) }
            publish(st.copy(transport = tr, positionMs = p, durationMs = d, connected = true, error = null, deliveredBytes = cov?.covered() ?: 0))
        } catch (e: IOException) {
            publish(st.copy(connected = false, error = "renderer not answering: ${e.message}"))
        }
    }

    private fun publish(s: CastState) { state = s; onState(s) }

    fun pause() = run(exec) { wantPlaying = false; avt("Pause"); Unit }
    fun play() = run(exec) { wantPlaying = true; avt("Play", "Speed" to "1"); Unit }
    fun seek(ms: Long) = run(exec) { lastPositionMs = ms; avt("Seek", "Unit" to "REL_TIME", "Target" to hms(ms)); Unit }
    fun stop() = run(exec) { wantPlaying = false; runCatching { avt("Stop") }; Unit }

    /** The renderer's volume (RenderingControl, 0..100), if it has one. Read only by default. */
    fun currentVolume(): Int? = volume()
    private fun volume(): Int? = renderer.renderingControl?.let { runCatching { soap.call(it, Soap.RC, "GetVolume", listOf("InstanceID" to "0", "Channel" to "Master"))["CurrentVolume"]?.toInt() }.getOrNull() }

    override fun close() {
        runCatching { monitor?.close() }
        poller?.cancel(false)
        runCatching { stop() }
        media?.let { server.unregister(it) }
        exec.shutdownNow()
    }

    companion object {
        fun hms(ms: Long): String { val s = ms / 1000; return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) }
        fun parseHms(t: String?): Long {
            if (t.isNullOrBlank() || t.startsWith("NOT")) return 0
            val p = t.split(':'); if (p.size != 3) return 0
            return ((p[0].toLongOrNull() ?: 0) * 3600 + (p[1].toLongOrNull() ?: 0) * 60) * 1000 + ((p[2].toDoubleOrNull() ?: 0.0) * 1000).toLong()
        }

        /** This machine's LAN address (IPv4, not loopback): what the renderer fetches from. */
        fun localAddress(): String = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
            ?: InetAddress.getLocalHost().hostAddress

        private fun <T> run(exec: java.util.concurrent.ScheduledExecutorService, f: () -> T): T = exec.submit(f).get(15, TimeUnit.SECONDS)
    }
}
