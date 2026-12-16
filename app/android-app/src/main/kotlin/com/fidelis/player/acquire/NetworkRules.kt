package com.fidelis.player.acquire

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the network and battery allow right now. */
data class Conditions(val online: Boolean = false, val metered: Boolean = true, val wifi: Boolean = false, val batteryPct: Int = 100, val charging: Boolean = false) {
    /** Sharing: Wi-Fi (unmetered) only, and not on a low battery unless charging. */
    val sharingAllowed get() = online && wifi && !metered && (charging || batteryPct >= 20)
    val sharingNote get() = when {
        !online -> "offline"
        !wifi || metered -> "paused: mobile data"
        !charging && batteryPct < 20 -> "paused: battery below 20%"
        else -> "on Wi-Fi"
    }
}

class NetworkRules(ctx: Context) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(Conditions())
    val state: StateFlow<Conditions> = _state

    private fun update(caps: NetworkCapabilities?) {
        _state.value = _state.value.copy(
            online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true,
            wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true || caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true,
        )
    }

    init {
        update(cm.getNetworkCapabilities(cm.activeNetwork))
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(caps)
            override fun onLost(network: Network) = update(null)
        })
        val battery = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                _state.value = _state.value.copy(batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else 100, charging = plugged)
            }
        }
        ctx.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }
}
