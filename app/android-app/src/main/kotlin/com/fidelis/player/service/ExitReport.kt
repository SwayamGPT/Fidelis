package com.fidelis.player.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

/**
 * Why Fidelis last stopped, from Android's own record (ApplicationExitInfo), plus Fidelis' crash
 * log. When the app was closed without the user asking (low memory, a crash, the system or the
 * phone's battery manager), the next start says so, so a silent close is never a mystery.
 */
object ExitReport {
    /** A notice for the app bar, or null. */
    var notice by mutableStateOf<String?>(null)
    /** Everything known about recent closes, for Settings → Advanced. */
    var details by mutableStateOf("")
        private set
    /** The last close looked like the phone's battery manager or system stopping Fidelis. */
    var suggestBatteryExemption by mutableStateOf(false)
        private set

    private fun crashFile(ctx: Context) = File(ctx.filesDir, "last-crash.txt")

    /** Writes uncaught Java exceptions to a file (then lets Android handle the crash as usual). */
    fun installCrashLog(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { crashFile(app).writeText("${java.time.Instant.now()} thread ${t.name}\n${e.stackTraceToString().take(16_000)}") }
            prev?.uncaughtException(t, e)
        }
    }

    fun describe(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Android closed Fidelis because the phone ran low on memory"
        ApplicationExitInfo.REASON_CRASH -> "Fidelis crashed"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Fidelis crashed in native audio code"
        ApplicationExitInfo.REASON_ANR -> "Fidelis stopped responding and Android closed it"
        ApplicationExitInfo.REASON_SIGNALED -> "the system stopped Fidelis (often the phone's battery manager)"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android stopped Fidelis for using too many resources"
        ApplicationExitInfo.REASON_FREEZER -> "Android froze and closed Fidelis in the background"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a system service Fidelis depends on stopped"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "a permission changed"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Fidelis failed to start"
        ApplicationExitInfo.REASON_OTHER -> "the system closed Fidelis (other reason)"
        ApplicationExitInfo.REASON_EXIT_SELF -> "Fidelis exited"
        ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED -> "closed by you"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "updated"
        else -> "unknown reason ($reason)"
    }

    private val expected = setOf(ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED,
        ApplicationExitInfo.REASON_PACKAGE_UPDATED, ApplicationExitInfo.REASON_EXIT_SELF, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE)

    /** Reads Android's record once per start. */
    fun check(ctx: Context) {
        val prefs = ctx.getSharedPreferences("exits", Context.MODE_PRIVATE)
        val seen = prefs.getLong("seen", 0)
        val list = runCatching { ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName, 0, 8) }.getOrDefault(emptyList())
            .filter { it.processName == ctx.packageName }
        val crash = crashFile(ctx).takeIf { it.exists() }?.readText()
        details = buildString {
            for (e in list) {
                append("${java.time.Instant.ofEpochMilli(e.timestamp)}: ${describe(e.reason)}")
                append(" · importance ${e.importance} · memory ${e.pss / 1024} MB (PSS), ${e.rss / 1024} MB (RSS)")
                e.description?.let { append(" · $it") }
                append('\n')
                if (e.reason == ApplicationExitInfo.REASON_ANR) runCatching { e.traceInputStream?.bufferedReader()?.use { r -> append(r.readText().take(6000)).append('\n') } }
            }
            if (crash != null) append("\nLast Java crash:\n").append(crash)
            if (isEmpty()) append("No recent closes recorded by Android.")
        }
        val latest = list.maxByOrNull { it.timestamp } ?: return
        prefs.edit().putLong("seen", latest.timestamp).apply()
        if (latest.timestamp <= seen || latest.reason in expected) return
        suggestBatteryExemption = latest.reason == ApplicationExitInfo.REASON_SIGNALED || latest.reason == ApplicationExitInfo.REASON_OTHER ||
            latest.reason == ApplicationExitInfo.REASON_FREEZER
        notice = "Last time, ${describe(latest.reason)}." + when (latest.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> " Fidelis now uses less memory; closing other apps also helps."
            ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_OTHER, ApplicationExitInfo.REASON_FREEZER ->
                " Allowing Fidelis to run without battery restrictions usually stops this."
            else -> " Details: Settings → Advanced → Recent closes."
        }
    }
}
