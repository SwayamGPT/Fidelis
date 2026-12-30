package com.fidelis.desktop.acquire

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.Properties

/**
 * The Soulseek login on this PC. On Windows the password is sealed with DPAPI (only this Windows
 * user can unseal it); elsewhere the file is readable by the user only.
 */
class CredentialStore(private val file: File) {
    private val windows = System.getProperty("os.name").lowercase().contains("win")

    fun load(): Pair<String, String>? = runCatching {
        if (!file.isFile) return null
        val p = Properties().apply { file.inputStream().use { load(it) } }
        val user = p.getProperty("user") ?: return null
        val sealed = Base64.getDecoder().decode(p.getProperty("password") ?: return null)
        user to String(if (windows && p.getProperty("dpapi") == "1") com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(sealed) else sealed, Charsets.UTF_8)
    }.getOrNull()

    fun save(user: String, password: String) {
        file.parentFile.mkdirs()
        val raw = password.toByteArray(Charsets.UTF_8)
        val sealed = if (windows) com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(raw) else raw
        val p = Properties().apply { setProperty("user", user); setProperty("password", Base64.getEncoder().encodeToString(sealed)); setProperty("dpapi", if (windows) "1" else "0") }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { p.store(it, "Fidelis Soulseek login") }
        if (!windows) runCatching { Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    fun clear() { file.delete() }
}
