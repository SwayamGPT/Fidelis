package com.fidelis.player

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import com.fidelis.player.library.LocalLibrary
import com.fidelis.player.library.LibrarySnapshot
import com.fidelis.player.service.PlayerService
import com.fidelis.player.ui.FidelisApp
import com.fidelis.player.ui.Dest
import com.fidelis.player.acquire.AcquireController
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private val service = mutableStateOf<PlayerService?>(null)
    private val library = mutableStateOf<LibrarySnapshot?>(null)
    private val permissionDenied = mutableStateOf(false)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.value = (binder as PlayerService.LocalBinder).service
            deliverSpotifyRedirect()
            service.value?.spotify?.setVisible(true)
        }
        override fun onServiceDisconnected(name: ComponentName) { service.value = null }
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.READ_MEDIA_AUDIO] == true) scan() else permissionDenied.value = true
    }

    private val startDest = mutableStateOf(Dest.NOW)

    /** Files waiting for the system's delete confirmation (Android asks the user itself). */
    private var pendingDelete: List<android.net.Uri> = emptyList()
    private val deleteRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val gone = pendingDelete; pendingDelete = emptyList()
        if (r.resultCode == RESULT_OK) afterDelete(gone)
    }

    /** Deletes [uris] from the phone (after Android's confirmation), then updates the library and the queue. */
    fun deleteFiles(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        pendingDelete = uris
        val pi = android.provider.MediaStore.createDeleteRequest(contentResolver, uris)
        deleteRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
    }

    private fun afterDelete(uris: List<android.net.Uri>) {
        val ids = uris.map { it.toString() }.toSet()
        service.value?.removeFromLibrary(ids)
        thread(name = "library-delete") { library.value = LocalLibrary.scan(applicationContext) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindService(Intent(this, PlayerService::class.java), conn, BIND_AUTO_CREATE)
        AcquireController.init(this)
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED) scan()
        else askPermissions.launch(arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        destFrom(intent)
        com.fidelis.player.update.AppUpdater.checkOnStart(this)
        com.fidelis.player.ui.theme.ThemeSettings.load(this)
        com.fidelis.player.service.ExitReport.installCrashLog(this)
        com.fidelis.player.service.ExitReport.check(this)
        setContent {
            // Imports land in the library DB already; refresh what the screens show.
            val imports = AcquireController.ui.collectAsState().value.imports
            LaunchedEffect(imports) { if (imports > 0) thread(name = "library-refresh") { library.value = LocalLibrary.snapshot(applicationContext) } }
            FidelisApp(
                service = service.value,
                library = library.value,
                permissionDenied = permissionDenied.value,
                onRescan = ::scan,
                startDest = startDest.value,
                onDelete = { uris -> deleteFiles(uris.map { android.net.Uri.parse(it) }) },
            )
        }
    }

    private fun destFrom(i: Intent?) { if (i?.getStringExtra("tab") == "downloads") startDest.value = Dest.DOWNLOADS }

    /** The Spotify login redirect lands in SpotifyAuthActivity, which brings us back here. */
    private fun deliverSpotifyRedirect() {
        val svc = service.value ?: return
        PlayerService.pendingSpotifyRedirect?.let { PlayerService.pendingSpotifyRedirect = null; svc.handleSpotifyRedirect(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        destFrom(intent)
        deliverSpotifyRedirect()
    }

    override fun onStart() {
        super.onStart()
        com.fidelis.player.acquire.TorrentController.setForeground(true)
        deliverSpotifyRedirect()
        service.value?.spotify?.setVisible(true)
    }

    override fun onStop() {
        com.fidelis.player.acquire.TorrentController.setForeground(false)
        service.value?.spotify?.setVisible(false)
        super.onStop()
    }

    private fun scan() {
        permissionDenied.value = false
        thread(name = "library-scan") {
            // Show what is indexed at once, then rescan changes.
            if (library.value == null) library.value = LocalLibrary.snapshot(applicationContext).takeIf { it.tracks.isNotEmpty() }
            library.value = LocalLibrary.scan(applicationContext)
            // Then inspect files not yet checked, in small batches, refreshing the chips as they come.
            while (runCatching { LocalLibrary.verifySome(applicationContext) }.getOrDefault(0) > 0) {
                library.value = LocalLibrary.snapshot(applicationContext, library.value?.report)
            }
            // Loudness (EBU R128) for normalisation, measured once per file.
            while (runCatching { LocalLibrary.scanLoudness(applicationContext) }.getOrDefault(0) > 0) { /* next batch */ }
        }
    }

    override fun onDestroy() {
        unbindService(conn)
        super.onDestroy()
    }

    /** Light/dark switches are handled here (the manifest keeps the activity), so playback UI state is never rebuilt. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        com.fidelis.player.ui.theme.ThemeSettings.refreshSystem(this)
    }

    override fun onResume() { super.onResume(); com.fidelis.player.ui.theme.ThemeSettings.refreshSystem(this) }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) { com.fidelis.player.ui.ArtCache.trim(all = true); com.fidelis.player.ui.BackdropCache.trim() }
    }
}
