package com.fidelis.acquisition

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchTextTest {
    @Test fun one_character_is_enough_in_cjk_scripts_only() {
        assertTrue(SearchText.searchable("愛"), "a one-character Japanese title")
        assertTrue(SearchText.searchable("ア"), "katakana")
        assertTrue(SearchText.searchable("봄"), "Korean")
        assertFalse(SearchText.searchable("a"), "one Latin letter is still too short")
        assertFalse(SearchText.searchable("  "))
        assertTrue(SearchText.searchable("YOASOBI"))
        assertTrue(SearchText.hasCjk("YOASOBI 夜に駆ける"))
        assertFalse(SearchText.hasCjk("Kenshi Yonezu"))
    }
}
