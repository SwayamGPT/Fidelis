package com.fidelis.player.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import com.fidelis.update.Asset
import com.fidelis.update.Release
import com.fidelis.update.Target
import com.fidelis.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/** What the update banner and Settings show. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val version: String) : UpdateState
    data class Available(val release: Release, val asset: Asset) : UpdateState
    data class Downloading(val release: Release, val percent: Int) : UpdateState
    data class Installing(val release: Release) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Updates from the project's GitHub Releases. The APK is downloaded, checked against its
 * published SHA-256, and handed to Android's package installer: Android asks the user to
 * confirm and only accepts an APK signed with the same key as the installed app.
 */
object AppUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private val updater = Updater()
    private const val ACTION = "com.fidelis.player.UPDATE_INSTALL"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)
    fun autoCheck(ctx: Context) = prefs(ctx).getBoolean("auto", true)
    fun setAutoCheck(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("auto", on).apply()
    fun testBuilds(ctx: Context) = prefs(ctx).getBoolean("prerelease", true)
    fun setTestBuilds(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("prerelease", on).apply()

    fun currentVersion(ctx: Context): String = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0.0.0"
    /** A debug-signed install can only be replaced by the debug-signed APK of a release, and vice versa. */
    private fun target(ctx: Context) = if (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) Target.ANDROID_DEBUG else Target.ANDROID_SIGNED

    /** At app start: at most once a day, when automatic checks are on. */
    fun checkOnStart(ctx: Context) {
        if (!autoCheck(ctx)) return
        val last = prefs(ctx).getLong("last", 0)
        if (System.currentTimeMillis() - last < 20 * 60 * 60 * 1000L) return
        check(ctx)
    }

    fun check(ctx: Context) {
        val app = ctx.applicationContext
        _state.value = UpdateState.Checking
        scope.launch {
            prefs(app).edit().putLong("last", System.currentTimeMillis()).apply()
            _state.value = runCatching { updater.check(currentVersion(app), target(app), testBuilds(app)) }.fold(
                { found -> found?.let { (r, a) -> UpdateState.Available(r, a) } ?: UpdateState.UpToDate(currentVersion(app)) },
                { UpdateState.Failed("Could not check for updates: ${it.message}") })
        }
    }

    fun dismiss() { if (_state.value is UpdateState.Available || _state.value is UpdateState.Failed) _state.value = UpdateState.Idle }

    /** Downloads, verifies and installs the available update. */
    fun install(ctx: Context) {
        val s = _state.value as? UpdateState.Available ?: return
        val app = ctx.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
            // Android lets the user allow installs from Fidelis once; then they press Update again.
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        _state.value = UpdateState.Downloading(s.release, 0)
        scope.launch {
            try {
                val dir = File(app.cacheDir, "updates").apply { listFiles()?.forEach { it.delete() } }
                val apk = updater.download(s.release, s.asset, dir) { done, total ->
                    if (total > 0) _state.value = UpdateState.Downloading(s.release, (done * 100 / total).toInt())
                }
                _state.value = UpdateState.Installing(s.release)
                val pi = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName) }
                val id = pi.createSession(params)
                pi.openSession(id).use { session ->
                    session.openWrite("fidelis.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
                    val intent = Intent(ACTION).setPackage(app.packageName)
                    val sender = PendingIntent.getBroadcast(app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
                    session.commit(sender)
                }
            } catch (e: Exception) {
                _state.value = UpdateState.Failed("Update failed: ${e.message}")
            }
        }
    }

    /** Package installer callbacks: asks the user to confirm, reports failures. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> _state.value = UpdateState.Idle
                else -> _state.value = UpdateState.Failed("Android did not install the update: " +
                    (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason") + " (an update must be signed with the same key as the installed app)")
            }
        }
    }
}
