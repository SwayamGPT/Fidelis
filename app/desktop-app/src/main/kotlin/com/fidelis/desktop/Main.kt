package com.fidelis.desktop

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.fidelis.desktop.ui.FidelisDesktop
import java.io.File

/** Points JNA at the bundled fidelis_audio.dll (packaged app) unless jna.library.path is already set. */
fun configureNativePath() {
    if (System.getProperty("jna.library.path") != null) return
    val res = System.getProperty("compose.application.resources.dir") ?: return
    System.setProperty("jna.library.path", File(res).absolutePath)
}

fun main(args: Array<String>) {
    configureNativePath()
    val instance = SingleInstance.tryAcquire(File(System.getProperty("user.home"), ".fidelis"))
    if (instance == null) {
        javax.swing.JOptionPane.showMessageDialog(null, "Fidelis is already running.", "Fidelis", javax.swing.JOptionPane.INFORMATION_MESSAGE)
        return
    }
    Runtime.getRuntime().addShutdownHook(Thread { instance.close() })
    val app = DesktopApp(parseOptions(args))
    val saved = WindowMemory.load()
    application {
        val state = rememberWindowState(placement = saved.placement, position = saved.position, size = saved.size)
        val nav = androidx.compose.runtime.remember { com.fidelis.desktop.ui.NavRequests() }
        Window(
            onCloseRequest = { WindowMemory.save(state); app.close(); exitApplication() },
            title = "Fidelis",
            icon = androidx.compose.ui.res.painterResource("fidelis-icon.png"), // title bar and taskbar
            state = state,
            onKeyEvent = { e -> Shortcuts.handle(e, app, nav) },
        ) {
            window.minimumSize = java.awt.Dimension(720, 520)
            FidelisDesktop(app, nav)
        }
    }
}

/** Size, position and maximised state, restored at the next start. */
object WindowMemory {
    private val p = java.util.prefs.Preferences.userRoot().node("fidelis/window")
    data class Saved(val placement: androidx.compose.ui.window.WindowPlacement, val position: androidx.compose.ui.window.WindowPosition, val size: DpSize)

    fun load(): Saved {
        val w = p.getFloat("w", 1200f).coerceIn(720f, 7680f); val h = p.getFloat("h", 800f).coerceIn(520f, 4320f)
        val x = p.getFloat("x", Float.NaN); val y = p.getFloat("y", Float.NaN)
        // A saved position is used only if it is still on a connected screen (monitors change).
        val onScreen = !x.isNaN() && !y.isNaN() && runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any { it.defaultConfiguration.bounds.contains(x.toInt() + 40, y.toInt() + 20) }
        }.getOrDefault(false)
        return Saved(
            if (p.getBoolean("max", false)) androidx.compose.ui.window.WindowPlacement.Maximized else androidx.compose.ui.window.WindowPlacement.Floating,
            if (onScreen) androidx.compose.ui.window.WindowPosition(x.dp, y.dp) else androidx.compose.ui.window.WindowPosition.PlatformDefault,
            DpSize(w.dp, h.dp))
    }

    fun save(s: androidx.compose.ui.window.WindowState) = runCatching {
        p.putBoolean("max", s.placement == androidx.compose.ui.window.WindowPlacement.Maximized)
        if (s.placement == androidx.compose.ui.window.WindowPlacement.Floating) {
            p.putFloat("w", s.size.width.value); p.putFloat("h", s.size.height.value)
            if (s.position.isSpecified) { p.putFloat("x", s.position.x.value); p.putFloat("y", s.position.y.value) }
        }
        p.flush()
    }
}

/**
 * Keyboard: Space play/pause, Ctrl+→/← next/previous, Ctrl+F search, Ctrl+L library, Ctrl+, settings.
 * Handled after focused controls, so typing in a text field is never intercepted. (There is no
 * volume shortcut: Fidelis keeps the signal bit-perfect and leaves volume to the device.)
 */
object Shortcuts {
    fun handle(e: androidx.compose.ui.input.key.KeyEvent, app: DesktopApp, nav: com.fidelis.desktop.ui.NavRequests): Boolean {
        if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return false
        val k = e.key; val ctrl = e.isCtrlPressed
        val p = app.player
        return when {
            !ctrl && k == androidx.compose.ui.input.key.Key.Spacebar -> { p?.toggle(); p != null }
            ctrl && k == androidx.compose.ui.input.key.Key.DirectionRight -> { p?.next(); p != null }
            ctrl && k == androidx.compose.ui.input.key.Key.DirectionLeft -> { p?.previous(); p != null }
            ctrl && k == androidx.compose.ui.input.key.Key.F -> { nav.go(com.fidelis.desktop.ui.Page.SEARCH); true }
            ctrl && k == androidx.compose.ui.input.key.Key.L -> { nav.go(com.fidelis.desktop.ui.Page.LIBRARY); true }
            ctrl && k == androidx.compose.ui.input.key.Key.Comma -> { nav.go(com.fidelis.desktop.ui.Page.SETTINGS); true }
            else -> false
        }
    }
}
