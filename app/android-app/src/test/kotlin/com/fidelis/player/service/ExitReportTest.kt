package com.fidelis.player.service

import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitReportTest {
    @Test fun anIdleBackgroundCloseIsNotReported() {
        // OnePlus "o-kill" of an idle Fidelis (importance 300): harmless, no banner.
        assertNull(ExitReport.decide(ApplicationExitInfo.REASON_OTHER, IMPORTANCE_SERVICE, exempt = true))
        assertNull(ExitReport.decide(ApplicationExitInfo.REASON_OTHER, IMPORTANCE_SERVICE, exempt = false))
        assertNull(ExitReport.decide(ApplicationExitInfo.REASON_LOW_MEMORY, 400, exempt = false))
    }

    @Test fun aCloseDuringPlaybackOffersTheExemptionOnlyWhenMissing() {
        val (text, offer) = ExitReport.decide(ApplicationExitInfo.REASON_OTHER, IMPORTANCE_FOREGROUND_SERVICE, exempt = false)!!
        assertTrue(offer); assertTrue(text.contains("while it was playing"))
        val (text2, offer2) = ExitReport.decide(ApplicationExitInfo.REASON_OTHER, IMPORTANCE_FOREGROUND_SERVICE, exempt = true)!!
        assertEquals(false, offer2)
        assertTrue(text2.contains("Allow background activity"))
    }

    @Test fun crashesAreAlwaysReported() {
        assertTrue(ExitReport.decide(ApplicationExitInfo.REASON_CRASH, IMPORTANCE_SERVICE, exempt = true) != null)
        assertTrue(ExitReport.decide(ApplicationExitInfo.REASON_ANR, IMPORTANCE_FOREGROUND, exempt = true)!!.first.contains("using it"))
    }
}
