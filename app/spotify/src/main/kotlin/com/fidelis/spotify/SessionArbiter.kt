package com.fidelis.spotify

/** The local (bit-perfect) player as the arbiter sees it. */
interface LocalSession {
    fun pauseLocal()
    /** True while local audio can be heard (playing, or still draining). */
    fun localAudible(): Boolean
}

enum class Session { NONE, LOCAL, SPOTIFY }

data class Handoff(val ok: Boolean, val reason: String)

/**
 * Frozen decision 8 and Policy III.7: Spotify and local playback never overlap. Every start goes
 * through here: the other session is paused, and the start is refused unless it confirms it stopped.
 * A playing track is never swapped mid-play for the other source.
 */
class SessionArbiter(
    private val local: LocalSession,
    private val spotify: () -> StreamingProvider?,
    private val settleMs: Long = 8000,
    private val pollMs: Long = 50,
) {
    @Volatile var active: Session = Session.NONE; private set

    @Synchronized
    fun beginLocal(): Handoff {
        val sp = spotify()
        if (sp != null && active == Session.SPOTIFY) sp.refresh() // the polled state may be a second old
        if (sp != null && sp.state.value.playing) {
            if (!sp.pauseAndConfirm(settleMs)) return Handoff(false, "Spotify did not confirm it stopped: local playback was not started")
        }
        active = Session.LOCAL
        return Handoff(true, "local")
    }

    @Synchronized
    fun beginSpotify(): Handoff {
        if (local.localAudible()) {
            local.pauseLocal()
            val end = System.currentTimeMillis() + settleMs
            while (local.localAudible()) {
                if (System.currentTimeMillis() > end) return Handoff(false, "Local playback did not stop: Spotify was not started")
                Thread.sleep(pollMs)
            }
        }
        active = Session.SPOTIFY
        return Handoff(true, "spotify")
    }

    /** Spotify was started elsewhere (its own app, another device) while local plays: the newer action wins. */
    @Synchronized
    fun onSpotifyObservedPlaying() {
        if (local.localAudible()) local.pauseLocal()
        active = Session.SPOTIFY
    }
}
