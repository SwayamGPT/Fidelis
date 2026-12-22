package com.fidelis.desktop

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceResolverTest {
    private val dac = OutputDevice("{new-id}", "Headphone Zone x ddHiFi DAC", false, "wasapi")
    private val speakers = OutputDevice("{spk}", "Speakers", true, "wasapi")
    private val sim = OutputDevice("null", "Simulated output", false, "null")

    @Test fun aMovedDacIsFoundByName() {
        assertEquals(dac, DeviceResolver.pick(listOf(speakers, dac, sim), "{old-id}", "Headphone Zone x ddHiFi DAC"))
        assertEquals(dac, DeviceResolver.pick(listOf(speakers, dac), "{new-id}", null))
        assertEquals(speakers, DeviceResolver.pick(listOf(speakers, sim), "{old-id}", "Headphone Zone x ddHiFi DAC"), "not plugged in: the Windows default")
    }

    @Test fun staleEndpointErrorsAreRecognised() {
        assertTrue(DeviceResolver.isStale("activate IAudioClient: Windows returned an error: 0x88890004"))
        assertTrue(!DeviceResolver.isStale("IsFormatSupported: 0x88890008 (AUDCLNT_E_UNSUPPORTED_FORMAT)"))
    }
}
