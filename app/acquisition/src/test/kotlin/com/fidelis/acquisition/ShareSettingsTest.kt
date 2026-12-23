package com.fidelis.acquisition

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShareSettingsTest {
    @Test fun onlyVerifiedByDefault() {
        val s = ShareSettings(enabled = true)
        assertTrue(s.allows("/m/a.wav", "WAV", "VERIFIED"))
        assertFalse(s.allows("/m/a.wav", "WAV", "PENDING"))
        assertFalse(s.allows("/m/a.flac", "FLAC", "DAMAGED"))
        assertTrue(s.allows("/m/a.dsf", "DSD", "NOT_APPLICABLE"), "DSD has no PCM verification")
        assertTrue(s.copy(onlyVerified = false).allows("/m/a.wav", "WAV", "PENDING"))
    }

    @Test fun foldersAndFormats() {
        val s = ShareSettings(folders = listOf("/music/Jazz"), formats = setOf("FLAC"))
        assertTrue(s.allows("/music/Jazz/a.flac", "FLAC", "VERIFIED"))
        assertFalse(s.allows("/music/Jazzy/a.flac", "FLAC", "VERIFIED"), "a prefix of a name is not the folder")
        assertFalse(s.allows("/music/Jazz/a.wav", "WAV", "VERIFIED"))
    }
}
