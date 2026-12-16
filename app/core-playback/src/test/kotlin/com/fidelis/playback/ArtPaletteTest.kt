package com.fidelis.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArtPaletteTest {
    private fun img(vararg parts: Pair<Int, Int>) = parts.flatMap { (c, n) -> List(n) { c } }.toIntArray()

    @Test fun picksTheVividColourNotTheGreyBackground() {
        val pixels = img(0xFF202020.toInt() to 7000, 0xFF1E88E5.toInt() to 2500, 0xFFFFFFFF.toInt() to 500)
        val a = ArtPalette.accent(pixels)
        val (h, s, _) = ArtPalette.hsl(a)
        assertTrue(h in 0.55..0.65, "hue ${h * 360}")   // blue
        assertTrue(s > 0.4)
        assertTrue(ArtPalette.contrast(a, 0xFF0B0B0D.toInt()) >= 4.5)
    }

    @Test fun greyCoverFallsBack() {
        assertEquals(ArtPalette.FALLBACK, ArtPalette.accent(img(0xFF808080.toInt() to 5000, 0xFF101010.toInt() to 5000)))
        assertEquals(ArtPalette.FALLBACK, ArtPalette.accent(IntArray(0)))
    }

    @Test fun darkRedIsLiftedToBeReadable() {
        val a = ArtPalette.accent(img(0xFF5A0000.toInt() to 9000))
        assertTrue(ArtPalette.contrast(a, 0xFF0B0B0D.toInt()) >= 4.5)
    }
}
