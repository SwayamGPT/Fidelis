package com.fidelis.desktop

import com.fidelis.update.Asset
import com.fidelis.update.Release
import com.fidelis.update.Target
import com.fidelis.update.Updater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

sealed interface DesktopUpdate {
    data object Idle : DesktopUpdate
    data object Checking : DesktopUpdate
    data class UpToDate(val version: String) : DesktopUpdate
    data class Available(val release: Release, val asset: Asset) : DesktopUpdate
    data class Downloading(val release: Release, val percent: Int) : DesktopUpdate
    data class Failed(val message: String) : DesktopUpdate
}

/**
 * Updates on Windows from the project's GitHub Releases: the MSI is downloaded, checked against
 * its published SHA-256 and handed to Windows Installer, which upgrades the installed app in
 * place (same upgrade code); Fidelis then closes so its files can be replaced.
 */
class DesktopUpdater(private val onQuit: () -> Unit) {
    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/updates")
    private val updater = Updater()
    private val _state = MutableStateFlow<DesktopUpdate>(DesktopUpdate.Idle)
    val state: StateFlow<DesktopUpdate> = _state.asStateFlow()

    var autoCheck: Boolean
        get() = prefs.getBoolean("auto", true)
        set(v) { prefs.putBoolean("auto", v) }
    var testBuilds: Boolean
        get() = prefs.getBoolean("prerelease", true)
        set(v) { prefs.putBoolean("prerelease", v) }

    /** This build's version (from the build info; "0.0.0-dev" when run from source). */
    val currentVersion: String = runCatching {
        DesktopUpdater::class.java.getResourceAsStream("/fidelis-build.properties")?.use { java.util.Properties().apply { load(it) } }?.getProperty("version")
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0-dev"

    private val installable get() = System.getProperty("os.name").lowercase().contains("win") && !currentVersion.endsWith("-dev")

    fun checkOnStart() {
        if (!autoCheck || !installable) return
        if (System.currentTimeMillis() - prefs.getLong("last", 0) < 20 * 60 * 60 * 1000L) return
        check()
    }

    fun check() = Thread({
        _state.value = DesktopUpdate.Checking
        prefs.putLong("last", System.currentTimeMillis())
        _state.value = runCatching { updater.check(currentVersion, Target.WINDOWS_MSI, testBuilds) }.fold(
            { f -> f?.let { (r, a) -> DesktopUpdate.Available(r, a) } ?: DesktopUpdate.UpToDate(currentVersion) },
            { DesktopUpdate.Failed("Could not check for updates: ${it.message}") })
    }, "fidelis-update-check").apply { isDaemon = true; start() }

    fun dismiss() { if (_state.value is DesktopUpdate.Available || _state.value is DesktopUpdate.Failed) _state.value = DesktopUpdate.Idle }

    /** Downloads and verifies the MSI, starts Windows Installer and closes Fidelis. */
    fun install() {
        val s = _state.value as? DesktopUpdate.Available ?: return
        Thread({
            try {
                val dir = File(System.getProperty("java.io.tmpdir"), "fidelis-update").apply { listFiles()?.forEach { it.delete() } }
                val msi = updater.download(s.release, s.asset, dir) { done, total -> if (total > 0) _state.value = DesktopUpdate.Downloading(s.release, (done * 100 / total).toInt()) }
                if (!installable) { _state.value = DesktopUpdate.Failed("Downloaded and verified ${msi.name}; install it on Windows."); return@Thread }
                // msiexec shows its own progress and replaces the installed version (same upgrade code).
                ProcessBuilder("msiexec", "/i", msi.absolutePath, "/passive").start()
                onQuit()
            } catch (e: Exception) {
                _state.value = DesktopUpdate.Failed("Update failed: ${e.message}")
            }
        }, "fidelis-update-install").apply { isDaemon = true; start() }
    }
}
