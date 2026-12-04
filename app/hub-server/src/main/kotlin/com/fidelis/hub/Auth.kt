package com.fidelis.hub

import com.fidelis.hub.api.DeviceInfo
import com.fidelis.hub.db.HubDatabase
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

data class Device(val id: String, val name: String, val scopes: Set<String>)

sealed interface PairResult {
    data class Paired(val deviceId: String, val token: String, val scopes: Set<String>) : PairResult
    data object Invalid : PairResult
    data object RateLimited : PairResult
}

/** Sliding-window failure counter per key (client address). */
class FailureLimiter(private val max: Int, private val windowMs: Long, private val clock: () -> Long) {
    private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()
    fun blocked(key: String): Boolean = synchronized(hits) { prune(key).size >= max }
    fun fail(key: String) = synchronized(hits) { prune(key).addLast(clock()) }
    private fun prune(key: String): ArrayDeque<Long> {
        val q = hits.getOrPut(key) { ArrayDeque() }
        val cutoff = clock() - windowMs
        while (q.isNotEmpty() && q.first() < cutoff) q.removeFirst()
        return q
    }
}

/**
 * Pairing and device tokens. Codes are short-lived and single-use; tokens are random, stored only
 * as SHA-256, scoped and revocable. Failed pairing and failed token checks are rate-limited.
 */
class Auth(private val driver: app.cash.sqldelight.db.SqlDriver, private val clock: () -> Long = System::currentTimeMillis) {
    private val db = HubDatabase(driver)
    private val rng = SecureRandom()
    private val q get() = db.hubQueries
    val pairFailures = FailureLimiter(max = 5, windowMs = 10 * 60_000, clock = clock)
    val tokenFailures = FailureLimiter(max = 30, windowMs = 10 * 60_000, clock = clock)
    private val lastTouch = ConcurrentHashMap<String, Long>()

    companion object {
        /** No 0/O, 1/I/L: codes are read off a screen and typed on a phone. */
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        const val CODE_LENGTH = 8
        const val CODE_TTL_MS = 5 * 60_000L
        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        fun normalizeCode(c: String) = c.uppercase().filter { it.isLetterOrDigit() }
    }

    fun createPairingCode(scopes: Set<String>, ttlMs: Long = CODE_TTL_MS): Pair<String, Long> {
        val code = (1..CODE_LENGTH).map { ALPHABET[rng.nextInt(ALPHABET.length)] }.joinToString("")
        val expires = clock() + ttlMs
        q.purgeCodes(clock())
        q.insertCode(sha256(code), scopes.joinToString(" "), expires)
        return code.chunked(4).joinToString("-") to expires
    }

    fun pair(code: String, deviceName: String, clientKey: String): PairResult {
        if (pairFailures.blocked(clientKey)) return PairResult.RateLimited
        val hash = sha256(normalizeCode(code))
        val result = db.transactionWithResult {
            val row = q.codeByHash(hash).executeAsOneOrNull()
            // Claim the code atomically: exactly one row changes, or someone else used it / it expired.
            val claimed = driver.execute(null, "UPDATE pairing_codes SET used_at = ? WHERE code_hash = ? AND used_at IS NULL AND expires_at > ?", 3) {
                bindLong(0, clock()); bindString(1, hash); bindLong(2, clock())
            }.value
            if (row == null || claimed != 1L) return@transactionWithResult null
            val token = randomToken()
            val id = randomId()
            q.insertDevice(id, deviceName.take(64).ifBlank { "device" }, sha256(token), row.scopes, clock())
            PairResult.Paired(id, token, row.scopes.split(' ').filter { it.isNotEmpty() }.toSet())
        }
        if (result == null) { pairFailures.fail(clientKey); return PairResult.Invalid }
        return result
    }

    /** Validates "Bearer <token>"; null if missing, unknown or revoked. */
    fun authenticate(header: String?, clientKey: String): Device? {
        if (tokenFailures.blocked(clientKey)) return null
        val token = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
        val row = token?.let { q.deviceByTokenHash(sha256(it)).executeAsOneOrNull() }
        if (row == null) { if (header != null) tokenFailures.fail(clientKey); return null }
        val now = clock()
        if (now - (lastTouch[row.id] ?: 0) > 60_000) { lastTouch[row.id] = now; q.touchDevice(now, row.id) }
        return Device(row.id, row.name, row.scopes.split(' ').toSet())
    }

    fun devices(): List<DeviceInfo> = q.allDevices().executeAsList().map {
        DeviceInfo(it.id, it.name, it.scopes.split(' '), it.created_at, it.last_seen_at, it.revoked_at != null)
    }

    fun revoke(id: String): Boolean = driver.execute(null, "UPDATE devices SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", 2) {
        bindLong(0, clock()); bindString(1, id)
    }.value == 1L

    fun activeDevices(): Long = q.activeDeviceCount().executeAsOne()

    private fun randomToken(): String = ByteArray(32).also(rng::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private fun randomId(): String = ByteArray(9).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
}
