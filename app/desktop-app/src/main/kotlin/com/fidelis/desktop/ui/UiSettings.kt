package com.fidelis.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** "Show technical details" on Windows: off by default; the switch is on the Sound page. */
object UiSettings {
    private val prefs = java.util.prefs.Preferences.userRoot().node("fidelis/ui")
    var advanced by mutableStateOf(prefs.getBoolean("advanced", false))
        private set
    fun showAdvanced(on: Boolean) { prefs.putBoolean("advanced", on); advanced = on }
    init { Fx.black = prefs.getBoolean("black", false) }
    fun useBlack(on: Boolean) { prefs.putBoolean("black", on); Fx.black = on }
}
