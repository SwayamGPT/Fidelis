package com.fidelis.player

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Android 14 requires a foreground service to declare its type in the manifest, or startForeground crashes.
 * Lint cannot check this here (it misreads the debug-only manifest), so this test does.
 */
class ForegroundServiceTypeTest {
    @Test fun both_foreground_services_declare_their_type() {
        val f = listOf(File("src/main/AndroidManifest.xml"), File("android-app/src/main/AndroidManifest.xml")).first { it.isFile }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(f)
        val ns = "http://schemas.android.com/apk/res/android"
        val services = doc.getElementsByTagName("service")
        val types = (0 until services.length).map { services.item(it) as org.w3c.dom.Element }
            .associate { it.getAttributeNS(ns, "name") to it.getAttributeNS(ns, "foregroundServiceType") }
        assertEquals("mediaPlayback", types[".service.PlayerService"])
        assertEquals("dataSync", types[".acquire.AcquisitionService"])
        assertEquals("dataSync", types[".dj.ModelDownloadService"])
    }
}
