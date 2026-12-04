package com.fidelis.player.spotify

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.fidelis.spotify.SpotifyItem
import com.fidelis.spotify.StreamingCapabilities
import com.fidelis.spotify.StreamingProvider
import com.fidelis.spotify.StreamingState
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.protocol.types.PlayerState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Controls the Spotify app on this phone through the App Remote SDK (compiled in only when the
 * SDK's AAR is present, see android-app/fetch-spotify-sdk.sh). Loaded by reflection from AndroidSpotify.
 */
class AppRemoteProvider(private val ctx: Context, private val clientId: String, private val redirectUri: String) : StreamingProvider {
    override val capabilities = StreamingCapabilities("Spotify App Remote", controlsPlayback = true, canSeek = true, canSearch = false)
    private val _state = MutableStateFlow(StreamingState())
    override val state: StateFlow<StreamingState> = _state.asStateFlow()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var remote: SpotifyAppRemote? = null

    /** Connects on first use (the Spotify app shows its own consent screen once). Blocks up to 30 s. */
    @Synchronized private fun remote(): SpotifyAppRemote? {
        remote?.takeIf { it.isConnected }?.let { return it }
        if (!SpotifyAppRemote.isSpotifyInstalled(ctx)) { _state.value = _state.value.copy(error = "The Spotify app is not installed"); return null }
        val latch = CountDownLatch(1)
        val out = AtomicReference<SpotifyAppRemote?>(null)
        val params = ConnectionParams.Builder(clientId).setRedirectUri(redirectUri).showAuthView(true).build()
        main.post {
            SpotifyAppRemote.connect(ctx, params, object : Connector.ConnectionListener {
                override fun onConnected(r: SpotifyAppRemote) { out.set(r); latch.countDown() }
                override fun onFailure(t: Throwable) {
                    if (latch.count > 0) { _state.value = _state.value.copy(connected = false, error = "Spotify: ${t.message ?: t.javaClass.simpleName}"); latch.countDown() }
                    else { remote = null; _state.value = _state.value.copy(connected = false, playing = false) }
                }
            })
        }
        latch.await(30, TimeUnit.SECONDS)
        val r = out.get() ?: return null
        remote = r
        r.playerApi.subscribeToPlayerState().setEventCallback(::onPlayerState)
        return r
    }

    private fun onPlayerState(ps: PlayerState) {
        val t = ps.track
        _state.value = StreamingState(
            connected = true,
            playing = !ps.isPaused,
            item = t?.let { SpotifyItem(it.uri, it.name, listOfNotNull(it.artist?.name), it.album?.name.orEmpty(), null, it.duration, SpotifyItem.openUrl(it.uri)) },
            positionMs = ps.playbackPosition,
            device = "this phone",
        )
    }

    private fun run(block: (SpotifyAppRemote) -> Unit) {
        val r = remote() ?: return
        runCatching { block(r) }.onFailure { _state.value = _state.value.copy(error = it.message) }
    }

    override fun play(uri: String) = run { it.playerApi.play(uri).await(10, TimeUnit.SECONDS) }
    override fun pause() = run { it.playerApi.pause().await(10, TimeUnit.SECONDS) }
    override fun resume() = run { it.playerApi.resume().await(10, TimeUnit.SECONDS) }
    override fun seek(ms: Long) = run { it.playerApi.seekTo(ms).await(10, TimeUnit.SECONDS) }
    override fun next() = run { it.playerApi.skipNext().await(10, TimeUnit.SECONDS) }
    override fun previous() = run { it.playerApi.skipPrevious().await(10, TimeUnit.SECONDS) }
    override fun refresh() = run { r -> r.playerApi.playerState.await(5, TimeUnit.SECONDS).data?.let(::onPlayerState) }

    override fun pauseAndConfirm(timeoutMs: Long): Boolean {
        val r = remote ?: return !_state.value.playing // never connected: nothing of ours is playing
        val now = r.playerApi.playerState.await(5, TimeUnit.SECONDS).data ?: return false
        if (now.isPaused) return true
        r.playerApi.pause().await(5, TimeUnit.SECONDS)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (r.playerApi.playerState.await(5, TimeUnit.SECONDS).data?.isPaused == true) return true
            Thread.sleep(200)
        }
        return false
    }

    override fun close() { remote?.let { r -> main.post { SpotifyAppRemote.disconnect(r) } }; remote = null }
}
