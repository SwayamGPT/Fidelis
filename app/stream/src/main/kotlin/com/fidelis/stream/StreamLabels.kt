package com.fidelis.stream

import com.fidelis.playback.PlayState

/** What the UI says about a streamed item (spec §7 and C4's completion table), for both apps. */
object StreamLabels {
    /** "Soulseek", "BitTorrent", "Internet Archive" for a provider name. */
    fun sourceName(provider: String): String = when (provider) { "soulseek" -> "Soulseek"; "bittorrent" -> "BitTorrent"; "archive" -> "Internet Archive"; else -> provider }

    /**
     * The label for an item from [provider] in the engine state [play], with the source's [state] and
     * completion [note] when its stream is open. Soulseek is never called verified (C3).
     */
    fun label(provider: String, play: PlayState, state: SourceState?, note: String?): String {
        val src = sourceName(provider)
        return when {
            play == PlayState.BUFFERING -> "Buffering · $src"
            play == PlayState.RETRY_REQUIRED || state == SourceState.RETRY_REQUIRED -> "$src is very slow or not responding"
            play == PlayState.SOURCE_UNAVAILABLE || state == SourceState.SOURCE_UNAVAILABLE -> "$src: " + (note ?: "source unavailable")
            state == SourceState.INTEGRITY_FAILURE -> "Damaged" + (note?.let { " · $it" } ?: "")
            state == SourceState.COMPLETE -> "Complete · " + (note ?: completeDefault(provider))
            provider == "soulseek" -> "Streaming · Soulseek · source not verified"
            provider == "bittorrent" -> "Streaming · BitTorrent · pieces verified so far"
            else -> "Streaming · $src"
        }
    }

    private fun completeDefault(provider: String) = when (provider) {
        "soulseek" -> "decode checked · source not verified"
        "bittorrent" -> "integrity checked"
        else -> "unverified"
    }
}
