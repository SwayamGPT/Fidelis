package com.fidelis.desktop.bridge

import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.SingleInstance
import com.fidelis.desktop.parseOptions
import java.io.File
import java.io.PrintStream

/**
 * The Windows player without a window, driven by the WinUI front end (Fidelis.exe), which starts it with its
 * standard input and output as the bridge. Diagnostics go to standard error. When the front end goes away its
 * end of the pipe closes, [UiBridge.run] returns and the core shuts down: it is never left running alone.
 */
fun main(args: Array<String>) {
    val bridgeOut = System.out
    System.setOut(PrintStream(System.err, true, "UTF-8")) // nothing else may write to the bridge
    val instance = SingleInstance.tryAcquire(File(System.getProperty("user.home"), ".fidelis"))
    if (instance == null) { System.err.println("fidelis-core: another Fidelis is already running"); kotlin.system.exitProcess(3) }
    val app = DesktopApp(parseOptions(args))
    val bridge = UiBridge(DesktopBridgeApi(app), System.`in`, bridgeOut)
    try { bridge.run() } finally {
        bridge.close()
        runCatching { app.close() }
        instance.close()
    }
    kotlin.system.exitProcess(0)
}
