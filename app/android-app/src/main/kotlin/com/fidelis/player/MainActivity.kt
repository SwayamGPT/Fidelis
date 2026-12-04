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
import com.fidelis.player.library.LocalTrack
import com.fidelis.player.service.PlayerService
import com.fidelis.player.ui.FidelisApp
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private val service = mutableStateOf<PlayerService?>(null)
    private val tracks = mutableStateOf<List<LocalTrack>?>(null)
    private val permissionDenied = mutableStateOf(false)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) { service.value = (binder as PlayerService.LocalBinder).service }
        override fun onServiceDisconnected(name: ComponentName) { service.value = null }
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.READ_MEDIA_AUDIO] == true) scan() else permissionDenied.value = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindService(Intent(this, PlayerService::class.java), conn, BIND_AUTO_CREATE)
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED) scan()
        else askPermissions.launch(arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        setContent {
            FidelisApp(
                service = service.value,
                tracks = tracks.value,
                permissionDenied = permissionDenied.value,
                onRescan = ::scan,
            )
        }
    }

    private fun scan() {
        permissionDenied.value = false
        thread(name = "library-scan") { tracks.value = LocalLibrary.scan(applicationContext) }
    }

    override fun onDestroy() {
        unbindService(conn)
        super.onDestroy()
    }
}
