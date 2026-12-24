package com.fidelis.stream

import com.fidelis.playback.PlayState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Gate 6: the label for every source and state (spec §7, C3, C4). */
class StreamLabelsTest {
    private fun l(p: String, play: PlayState, s: SourceState?, note: String? = null) = StreamLabels.label(p, play, s, note)

    @Test fun streaming_labels_per_source() {
        assertEquals("Streaming · Soulseek · source not verified", l("soulseek", PlayState.PLAYING, SourceState.ACTIVE))
        assertEquals("Streaming · BitTorrent · pieces verified so far", l("bittorrent", PlayState.PLAYING, SourceState.ACTIVE))
        assertEquals("Streaming · Internet Archive", l("archive", PlayState.PLAYING, SourceState.ACTIVE))
        assertEquals("Streaming · Internet Archive", l("archive", PlayState.PLAYING, null), "before the stream is open")
    }

    @Test fun complete_labels_come_from_the_provider_and_soulseek_is_never_verified() {
        assertEquals("Complete · integrity checked (matches the Archive's listed MD5)", l("archive", PlayState.PLAYING, SourceState.COMPLETE, "integrity checked (matches the Archive's listed MD5)"))
        assertEquals("Complete · unverified (the Archive lists no checksum for this file)", l("archive", PlayState.PAUSED, SourceState.COMPLETE, "unverified (the Archive lists no checksum for this file)"))
        assertEquals("Complete · integrity not checked (v2-only torrent)", l("bittorrent", PlayState.PLAYING, SourceState.COMPLETE, "integrity not checked (v2-only torrent)"))
        assertEquals("Complete · decode checked · source not verified", l("soulseek", PlayState.PLAYING, SourceState.COMPLETE))
        for (p in listOf("soulseek")) for (play in PlayState.values()) for (s in SourceState.values())
            assertFalse(l(p, play, s).contains("verified") && !l(p, play, s).contains("not verified"), "Soulseek is never called verified: ${l(p, play, s)}")
    }

    @Test fun engine_states_win_over_source_states() {
        assertEquals("Buffering · BitTorrent", l("bittorrent", PlayState.BUFFERING, SourceState.ACTIVE))
        assertEquals("Soulseek is very slow or not responding", l("soulseek", PlayState.RETRY_REQUIRED, SourceState.ACTIVE))
        assertEquals("Soulseek is very slow or not responding", l("soulseek", PlayState.PAUSED, SourceState.RETRY_REQUIRED))
        assertEquals("Internet Archive: the source changed: block 3 differs from the cached copy",
            l("archive", PlayState.SOURCE_UNAVAILABLE, SourceState.SOURCE_UNAVAILABLE, "the source changed: block 3 differs from the cached copy"))
        assertEquals("BitTorrent: source unavailable", l("bittorrent", PlayState.SOURCE_UNAVAILABLE, null))
        assertEquals("Damaged · MD5 does not match", l("archive", PlayState.ERROR, SourceState.INTEGRITY_FAILURE, "MD5 does not match"))
    }
}
