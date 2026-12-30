package com.fidelis.desktop.library

import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.ShellAPI
import java.io.File

/**
 * Moves files to the Windows Recycle Bin with the shell's own undoable delete (SHFileOperation, FOF_ALLOWUNDO),
 * which works without a window, unlike java.awt.Desktop. Off Windows (tests) it returns false.
 */
object RecycleBin {
    val available: Boolean get() = System.getProperty("os.name").startsWith("Windows")

    fun move(f: File): Boolean {
        if (!available || !f.exists()) return false
        val op = ShellAPI.SHFILEOPSTRUCT().apply {
            wFunc = ShellAPI.FO_DELETE
            pFrom = f.absolutePath + "\u0000" // double-NUL terminated (JNA adds the last NUL)
            fFlags = (ShellAPI.FOF_ALLOWUNDO or ShellAPI.FOF_NOCONFIRMATION or ShellAPI.FOF_SILENT or ShellAPI.FOF_NOERRORUI).toShort()
        }
        return Shell32.INSTANCE.SHFileOperation(op) == 0 && !op.fAnyOperationsAborted && !f.exists()
    }
}
