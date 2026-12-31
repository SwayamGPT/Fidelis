package com.fidelis.desktop.bridge

import com.fidelis.dsp.ChannelMap
import com.fidelis.dsp.DspSettings
import com.fidelis.dsp.DspStore
import com.fidelis.dsp.GraphicEq
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoundBridgeTest {
    private val tmp = Files.createTempDirectory("sound").toFile()
    private val store = DspStore(File(tmp, "dsp.json"))
    private var s = DspSettings()
    private val b = SoundBridge(store, { s }, { s = it })
    private fun set(json: String) = b.set(Json.parseToJsonElement(json).jsonObject)
    private fun view() = SoundBridge.view(s, "DAC", true, store.profiles().presets)

    @Test fun settings_change_one_at_a_time_and_off_is_bit_perfect() {
        assertFalse(view().active)
        set("""{"outputRate":96000,"enabled":true}""")
        assertEquals(96000, s.outputRate); assertTrue(view().active)
        set("""{"outputRate":null}""")
        assertNull(s.outputRate); assertFalse(view().active)
        set("""{"quality":"MAXIMUM","normalize":"ALBUM","ditherKind":"SHAPED","limiter":true}""")
        assertEquals("MAXIMUM", s.quality.name); assertTrue(s.limiter)
        // A channel map turns processing on (as the old page).
        s = s.copy(enabled = false)
        set("""{"channelMap":"SWAP"}""")
        assertEquals(ChannelMap.SWAP, s.channelMap); assertTrue(s.enabled)
    }

    @Test fun graphic_eq_and_imported_presets() {
        val gains = GraphicEq.PRESETS.first { it.first == "Bass boost" }.second
        b.graphic(gains, on = true)
        assertEquals(gains, view().graphicGains); assertTrue(view().active); assertFalse(view().imported)
        b.graphic(gains, on = false)
        assertNull(view().graphicGains)

        val txt = File(tmp, "My Phones ParametricEQ.txt").apply {
            writeText("Preamp: -6.2 dB\nFilter 1: ON PK Fc 105 Hz Gain 5.5 dB Q 0.70\nFilter 2: ON HSC Fc 10000 Hz Gain -3.0 dB Q 0.70\nnonsense line\n")
        }
        val note = b.importAutoEq(txt.path)
        assertTrue(note.startsWith("Imported 2 filters from My Phones ParametricEQ.txt"), note)
        assertEquals(listOf("My Phones"), view().presets); assertTrue(view().imported); assertTrue(view().maxBoostDb > 0)
        set("""{"filter":{"index":0,"on":false}}""")
        assertFalse(s.preset!!.filters[0].enabled)
        set("""{"preampDb":-7.26}""")
        assertEquals(-7.5, s.preset!!.preampDb)
        set("""{"preset":null}"""); assertNull(s.preset)
        set("""{"preset":"My Phones"}"""); assertEquals("My Phones", s.preset?.name)
        b.deletePreset("My Phones")
        assertNull(s.preset); assertEquals(emptyList(), view().presets)
    }
}
