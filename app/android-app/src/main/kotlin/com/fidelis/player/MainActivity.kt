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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindService(Intent(this, PlayerService::class.java), conn, BIND_AUTO_CREATE)
        AcquireController.init(this)
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED) scan()
        else askPermissions.launch(arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        destFrom(intent)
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
        deliverSpotifyRedirect()
        service.value?.spotify?.setVisible(true)
    }

    override fun onStop() {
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
}
