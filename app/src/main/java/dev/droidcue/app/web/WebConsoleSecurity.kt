package dev.droidcue.app.web

import dev.droidcue.app.data.SecureStore
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Random

interface SecretKv {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

class SecureStoreKv(private val store: SecureStore) : SecretKv {
    override fun get(key: String): String? = store.getSecret(key)
    override fun put(key: String, value: String) = store.putSecret(key, value)
    override fun remove(key: String) = store.remove(key)
}

sealed interface PairOutcome {
    data class Ok(val sessionId: String) : PairOutcome
    data object Invalid : PairOutcome
    data class Locked(val retryAfterSeconds: Int) : PairOutcome
}

/**
 * PIN, persisted browser sessions, and failed-attempt throttling for the web console.
 * Compared in constant time; PIN never appears in logs or URLs.
 */
class WebConsoleSecurity(
    private val kv: SecretKv,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val random: Random = SecureRandom(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val sessionsSerializer = MapSerializer(String.serializer(), Long.serializer())
    private val failures = ArrayDeque<Long>()
    private var lockedUntil = 0L

    @Synchronized
    fun ensurePin(): String {
        val existing = kv.get(KEY_PIN)
        if (existing != null && existing.length == PIN_LENGTH && existing.all { it in '0'..'9' }) return existing
        val pin = generatePin()
        kv.put(KEY_PIN, pin)
        return pin
    }

    @Synchronized
    fun currentPin(): String = ensurePin()

    @Synchronized
    fun refreshPin(): String {
        val old = kv.get(KEY_PIN)
        var pin = generatePin()
        var guard = 0
        while (pin == old && guard < 16) {
            pin = generatePin()
            guard++
        }
        kv.put(KEY_PIN, pin)
        kv.remove(KEY_SESSIONS)
        failures.clear()
        lockedUntil = 0L
        return pin
    }

    /**
     * Verifies the code and, on success, creates and persists a session.
     * The 5th wrong attempt within 60 s locks pairing for 60 s and returns Locked.
     */
    @Synchronized
    fun attemptPair(code: String): PairOutcome {
        val t = now()
        val remaining = lockRemaining(t)
        if (remaining > 0) return PairOutcome.Locked(remaining)
        pruneFailures(t)
        val expected = ensurePin()
        val candidate = code.trim()
        val matches = MessageDigest.isEqual(sha256(expected), sha256(candidate))
        if (matches) {
            failures.clear()
            return PairOutcome.Ok(createSessionInternal(t))
        }
        failures.addLast(t)
        if (failures.size >= MAX_FAILURES) {
            failures.clear()
            lockedUntil = t + LOCK_MS
            return PairOutcome.Locked(ceilSeconds(LOCK_MS))
        }
        return PairOutcome.Invalid
    }

    @Synchronized
    fun createSession(): String = createSessionInternal(now())

    @Synchronized
    fun validateSession(sessionId: String?): Boolean {
        if (sessionId.isNullOrBlank()) return false
        val t = now()
        val stored = readSessionsRaw()
        val expires = stored[sessionId] ?: return false
        if (expires <= t) {
            val cleaned = stored.toMutableMap().apply { remove(sessionId) }
            writeSessions(cleaned)
            return false
        }
        return true
    }

    @Synchronized
    fun revokeSession(sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        val stored = readSessionsRaw()
        if (!stored.containsKey(sessionId)) return
        val cleaned = stored.toMutableMap().apply { remove(sessionId) }
        writeSessions(cleaned)
    }

    @Synchronized
    fun revokeAllSessions() {
        kv.remove(KEY_SESSIONS)
    }

    private fun createSessionInternal(t: Long): String {
        val id = randomHex(SESSION_ID_BYTES)
        val sessions = readSessionsRaw().filterValues { it > t }.toMutableMap()
        sessions[id] = t + SESSION_TTL_MS
        writeSessions(sessions)
        return id
    }

    private fun lockRemaining(t: Long): Int {
        if (lockedUntil <= 0L) return 0
        if (t >= lockedUntil) {
            lockedUntil = 0L
            return 0
        }
        return ceilSeconds(lockedUntil - t)
    }

    private fun pruneFailures(t: Long) {
        while (failures.isNotEmpty() && t - failures.first() >= RATE_WINDOW_MS) {
            failures.removeFirst()
        }
    }

    private fun ceilSeconds(ms: Long): Int = ((ms + 999L) / 1000L).toInt().coerceAtLeast(1)

    private fun generatePin(): String = random.nextInt(1_000_000).toString().padStart(PIN_LENGTH, '0')

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return buildString(bytes * 2) {
            data.forEach { b ->
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
    }

    private fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    private fun readSessionsRaw(): Map<String, Long> {
        val raw = kv.get(KEY_SESSIONS) ?: return emptyMap()
        return runCatching { json.decodeFromString(sessionsSerializer, raw) }.getOrDefault(emptyMap())
            .filterKeys { it.isNotBlank() }
    }

    private fun writeSessions(sessions: Map<String, Long>) {
        if (sessions.isEmpty()) {
            kv.remove(KEY_SESSIONS)
        } else {
            kv.put(KEY_SESSIONS, json.encodeToString(sessionsSerializer, sessions))
        }
    }

    companion object {
        const val KEY_PIN = SecureStore.WEB_PIN
        const val KEY_SESSIONS = SecureStore.WEB_SESSIONS
        const val PIN_LENGTH = 6
        const val SESSION_ID_BYTES = 32
        const val SESSION_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val SESSION_MAX_AGE_SECONDS = 2_592_000
        const val MAX_FAILURES = 5
        const val RATE_WINDOW_MS = 60_000L
        const val LOCK_MS = 60_000L
        private const val HEX = "0123456789abcdef"
    }
}
