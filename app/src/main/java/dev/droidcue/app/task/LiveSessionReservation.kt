package dev.droidcue.app.task

/**
 * Device-wide atomic reservation shared by Gemini Live, phone live instructions, web live
 * instructions and dictation (H1). It owns both the single-session slot and the microphone/execution
 * ownership so two concurrent starts cannot both succeed.
 *
 * Every acquisition returns a generation-bound [Lease]; releasing with a stale generation is
 * ignored so cleanup from an old session can never release a newer reservation of the same kind.
 */
class LiveSessionReservation {
    enum class Kind { REALTIME, PHONE_LIVE, WEB_LIVE, DICTATION }

    data class Lease(val kind: Kind, val generation: Long)

    sealed interface AcquireResult {
        data class Acquired(val lease: Lease) : AcquireResult
        data class Conflict(val owner: Kind) : AcquireResult
    }

    private var owner: Kind? = null
    private var generation: Long = 0L
    private var ownerGeneration: Long = 0L

    @Synchronized
    fun tryAcquire(kind: Kind): AcquireResult {
        val current = owner
        if (current != null) return AcquireResult.Conflict(current)
        owner = kind
        ownerGeneration = ++generation
        return AcquireResult.Acquired(Lease(kind, ownerGeneration))
    }

    /**
     * Releases the reservation when it is still owned by [kind]. When [generation] is provided the
     * release only succeeds if it matches the current ownership generation (stale cleanup ignored).
     * The no-generation overload stays for legacy call sites/tests.
     */
    @Synchronized
    fun release(kind: Kind, generation: Long? = null): Boolean {
        if (owner != kind) return false
        if (generation != null && generation != ownerGeneration) return false
        owner = null
        ownerGeneration = 0L
        return true
    }

    @Synchronized
    fun release(lease: Lease): Boolean = release(lease.kind, lease.generation)

    @Synchronized
    fun currentLease(): Lease? = owner?.let { Lease(it, ownerGeneration) }

    @Synchronized
    fun isHeld(): Boolean = owner != null

    @Synchronized
    fun owner(): Kind? = owner

    @Synchronized
    fun isHeldBy(kind: Kind): Boolean = owner == kind

    fun conflictMessage(other: Kind): String = when (other) {
        Kind.REALTIME -> "手机正在 Gemini 实时会话中，请先在手机停止实时会话"
        Kind.PHONE_LIVE -> "手机正在实时指令中，请先在手机停止实时指令"
        Kind.WEB_LIVE -> "网页正在实时指令中，请先在网页停止实时指令"
        Kind.DICTATION -> "手机正在语音听写中，请先结束听写"
    }
}

/**
 * Checks caller preconditions and acquires the reservation in one synchronized critical section,
 * so concurrent Live / web-live / phone-live / dictation starts are decided atomically.
 */
class LiveSessionAdmission(private val reservation: LiveSessionReservation) {
    sealed interface Result {
        data class Acquired(val lease: LiveSessionReservation.Lease) : Result
        data class Rejected(val message: String) : Result
    }

    @Synchronized
    fun tryAcquire(kind: LiveSessionReservation.Kind, precheck: () -> String?): Result {
        reservation.owner()?.let { other ->
            return Result.Rejected(reservation.conflictMessage(other))
        }
        precheck()?.let { return Result.Rejected(it) }
        return when (val acquired = reservation.tryAcquire(kind)) {
            is LiveSessionReservation.AcquireResult.Acquired -> Result.Acquired(acquired.lease)
            is LiveSessionReservation.AcquireResult.Conflict -> Result.Rejected(reservation.conflictMessage(acquired.owner))
        }
    }

    fun release(kind: LiveSessionReservation.Kind) = reservation.release(kind)

    fun release(lease: LiveSessionReservation.Lease) = reservation.release(lease)
}
