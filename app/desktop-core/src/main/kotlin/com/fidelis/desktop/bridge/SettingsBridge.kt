package com.fidelis.desktop.bridge

import com.fidelis.acquisition.DownloadSettings
import com.fidelis.audio.api.pipeline.BufferProfile
import com.fidelis.desktop.DesktopApp
import com.fidelis.torrent.TorrentSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Settings that are not on a topic: playback, updates and the stream cache (settings.get). */
data class SettingsView(
    /** Null without an audio engine. */
    val playback: PlaybackSettingsView?,
    val bufferProfiles: List<Choice>,
    val autoCheck: Boolean,
    val testBuilds: Boolean,
    val currentVersion: String,
    val streamQuota: Long,
    val streamReservedShare: Double,
    val streamUsedBytes: Long,
)

data class PlaybackSettingsView(val crossfadeMs: Int, val bufferProfile: String, val bufferMs: Int, val adaptiveQuality: Boolean, val sharedFallback: Boolean, val autoplay: Boolean)

/** The old Settings page's playback, updates, downloads, BitTorrent and Advanced controls, over the bridge. */
class SettingsBridge(private val app: DesktopApp) {
    private val json = Json { ignoreUnknownKeys = false }

    fun get(): SettingsView {
        val p = app.player
        val a = app.acquire
        return SettingsView(
            p?.let { PlaybackSettingsView(it.crossfadeMs, it.bufferProfile.name, it.bufferMs, it.adaptiveQuality, it.sharedFallback, it.autoplay) },
            BufferProfile.entries.map { Choice(it.name, it.label) },
            app.updates.autoCheck, app.updates.testBuilds, app.updates.currentVersion,
            a.streamQuota(), a.streamReservedShare(), runCatching { a.streaming.usedBytes() }.getOrDefault(0))
    }

    /** Changes the playback settings named in [p] (crossfadeMs, bufferProfile, bufferMs, adaptiveQuality, sharedFallback). */
    fun playback(p: JsonObject) {
        val pl = app.player ?: error("the audio engine is not available")
        p["crossfadeMs"]?.jsonPrimitive?.intOrNull?.let { ms ->
            require(ms in 0..12_000) { "crossfade out of range" }
            pl.crossfadeMs = ms; java.util.prefs.Preferences.userRoot().node("fidelis/playback").putInt("crossfade_ms", ms)
        }
        p["bufferProfile"]?.jsonPrimitive?.content?.let { pl.bufferProfile = BufferProfile.valueOf(it) }
        p["bufferMs"]?.jsonPrimitive?.intOrNull?.let { require(it in 0..200) { "buffer out of range" }; pl.bufferMs = it }
        p["adaptiveQuality"]?.jsonPrimitive?.booleanOrNull?.let { pl.adaptiveQuality = it }
        p["sharedFallback"]?.jsonPrimitive?.booleanOrNull?.let { pl.sharedFallback = it }
        p["autoplay"]?.jsonPrimitive?.booleanOrNull?.let { pl.autoplay = it }
    }

    fun setDownloads(e: JsonElement) = app.acquire.setDownloadSettings(json.decodeFromJsonElement(DownloadSettings.serializer(), e))
    fun setTorrent(e: JsonElement) = app.acquire.setTorrentSettings(torrentSettings(e))

    companion object {
        private val strict = Json { ignoreUnknownKeys = false }
        /** Torrent settings as the front end sends them back (as the bridge encoded them, nested "type" names included). */
        fun torrentSettings(e: JsonElement): TorrentSettings = strict.decodeFromJsonElement(TorrentSettings.serializer(), withoutTypes(e))

        /** The "type" names the bridge adds to nested classes (here each indexer), dropped before decoding. */
        private fun withoutTypes(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> JsonObject(e.filterKeys { it != "type" }.mapValues { withoutTypes(it.value) })
            is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(e.map(::withoutTypes))
            else -> e
        }
    }

    /** Stores an indexer's API key (sealed with DPAPI) and returns the reference the indexer keeps. */
    fun saveIndexerKey(key: String): String = java.util.UUID.randomUUID().toString().also { app.acquire.saveIndexerKey(it, key) }

    /** Tests indexer [index]; the answer in words. */
    fun testIndexer(index: Int): String {
        val ix = app.acquire.state.value.torrent.settings.indexers.getOrNull(index) ?: error("no indexer $index")
        val f = CompletableFuture<String>()
        app.acquire.testIndexer(ix) { f.complete(it) }
        return runCatching { f.get(60, TimeUnit.SECONDS) }.getOrElse { "no answer within a minute" }
    }

    fun clearStreamCache() = app.acquire.streaming.clearCache()

    /** Decodes the playing file and measures it (upsampling, lossy origin, clipping). */
    fun inspect(): String = runCatching { app.player?.inspectCurrent()?.toText() ?: "Inspection covers FLAC files; nothing FLAC is playing." }.getOrElse { "Inspection failed: ${it.message}" }

    /** Probes the output device's formats; the hardware profile as YAML. */
    fun certify(): String = app.player?.certificationYaml() ?: error("no output device")
}
