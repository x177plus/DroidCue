package dev.droidcue.app.service

/**
 * Coordinates TaskForegroundService.start()/finish() across threads.
 *
 * Android 12+ throws ForegroundServiceDidNotStartInTimeException if stopService() brings down a
 * service that is still waiting to call startForeground(). A task can finish within milliseconds
 * (e.g. instant failure or cancel), so finish() must be deferred until the service reports that
 * startForeground() has actually run.
 */
class TaskForegroundGate {
    enum class FinishDecision { STOP_NOW, DEFER_UNTIL_STARTED, NOOP }

    private var startRequested = false
    private var running = false
    private var finishAfterStart = false
    /** M6-02/M7-05: instance token of the current start/finish request (null = legacy API). */
    private var startToken: Long? = null
    private var runningToken: Long? = null
    private var deferredToken: Long? = null

    @Synchronized
    fun onStartRequested() = onStartRequested(null)

    @Synchronized
    fun onStartRequested(token: Long?) {
        startRequested = true
        running = false
        finishAfterStart = false
        startToken = token
        runningToken = null
        deferredToken = null
    }

    @Synchronized
    fun onStartFailed() = onStartFailed(null)

    @Synchronized
    fun onStartFailed(token: Long?) {
        if (token != null && startToken != null && token != startToken) return
        startRequested = false
        finishAfterStart = false
        deferredToken = null
        if (token == null || startToken == token) startToken = null
    }

    /** Called from onStartCommand(ACTION_START) once startForeground() has run. Returns true if the service should stop itself. */
    @Synchronized
    fun onServiceStarted(): Boolean = onServiceStarted(null)

    @Synchronized
    fun onServiceStarted(token: Long?): Boolean {
        // M6-02: a stale start intent never consumes the newer owner's start state.
        if (token != null && startToken != null && token != startToken) return false
        val deferred = finishAfterStart && (token == null || deferredToken == null || deferredToken == token)
        startRequested = false
        finishAfterStart = false
        deferredToken = null
        running = !deferred
        runningToken = if (running) (token ?: startToken) else null
        if (!running && token != null && startToken == token) startToken = null
        return deferred
    }

    @Synchronized
    fun onFinishRequested(): FinishDecision = onFinishRequested(null)

    @Synchronized
    fun onFinishRequested(token: Long?): FinishDecision {
        if (token != null) {
            val matchesRunning = running && runningToken == token
            val matchesStart = startRequested && startToken == token
            if (!matchesRunning && !matchesStart) return FinishDecision.NOOP
        }
        return when {
            running -> {
                running = false
                runningToken = null
                if (token == null || startToken == token) {
                    startRequested = false
                    finishAfterStart = false
                    deferredToken = null
                    if (token != null && startToken == token) startToken = null
                }
                FinishDecision.STOP_NOW
            }
            startRequested -> {
                finishAfterStart = true
                deferredToken = token ?: startToken
                FinishDecision.DEFER_UNTIL_STARTED
            }
            else -> FinishDecision.NOOP
        }
    }

    @Synchronized
    fun onServiceDestroyed() = onServiceDestroyed(null)

    @Synchronized
    fun reset() {
        startRequested = false
        running = false
        finishAfterStart = false
        startToken = null
        runningToken = null
        deferredToken = null
    }

    @Synchronized
    fun onServiceDestroyed(token: Long?) {
        // M8-06: an unbound service instance (never consumed a matching START token) must not
        // touch global gate state — a successor start/finish may already be in flight.
        if (token == null) return
        // M6-02: only clear state belonging to the destroyed service instance/start token.
        if (startRequested && startToken == token) {
            startRequested = false
            finishAfterStart = false
            deferredToken = null
        }
        if (running && runningToken == token) {
            running = false
            runningToken = null
        }
        if (startToken == token) startToken = null
    }
}
