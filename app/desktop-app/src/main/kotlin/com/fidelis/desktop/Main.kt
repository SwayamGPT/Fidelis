package com.fidelis.desktop

import androidx.compose.ui.unit.DpSize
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
    application {
        Window(
            onCloseRequest = { app.close(); exitApplication() },
            title = "Fidelis",
            state = rememberWindowState(size = DpSize(1200.dp, 800.dp)),
        ) { FidelisDesktop(app) }
    }
}
