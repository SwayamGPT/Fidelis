package com.fidelis.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** "Show technical details" on Windows: off by default; the switch is in Settings → Advanced. */
object UiSettings {
    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/ui")
    var advanced by mutableStateOf(prefs.getBoolean("advanced", false))
        private set
    fun showAdvanced(on: Boolean) { prefs.putBoolean("advanced", on); advanced = on }
}
