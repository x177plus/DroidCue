package dev.droidcue.app.perception

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * H-02: bounds OCR work by one absolute monotonic deadline.
 * - waiting for the OCR mutex is clipped to the remaining time;
 * - the deadline is checked before inference starts and again after it finishes;
 * - a null result means the deadline elapsed and callers must not continue with stale OCR.
 */
internal class OcrDeadlineGate(
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    fun expired(deadlineElapsedMs: Long?): Boolean =
        deadlineElapsedMs != null && clock() >= deadlineElapsedMs

    suspend fun <T> withDeadline(
        deadlineElapsedMs: Long?,
        mutex: Mutex,
        block: suspend () -> T,
    ): T? {
        if (deadlineElapsedMs == null) return mutex.withLock { block() }
        if (expired(deadlineElapsedMs)) return null
        val waitMs = (deadlineElapsedMs - clock()).coerceAtLeast(0L)
        if (waitMs <= 0L) return null
        return withTimeoutOrNull(waitMs) {
            mutex.withLock {
                if (expired(deadlineElapsedMs)) {
                    null
                } else {
                    val value = block()
                    if (expired(deadlineElapsedMs)) null else value
                }
            }
        }
    }
}
