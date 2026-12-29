package dev.droidcue.app.realtime

import dev.droidcue.app.safety.LiveBlock

/**
 * Tracks one tool-call batch for the Live worker (M7/H5):
 * - once any call hits a protected/sensitive/locked/unknown screen or a user-take-over state, the
 *   remaining calls in the same batch lose the old observation snapshot;
 * - a post-action readback failure never lets the stale snapshot/summary be echoed back;
 * - DroidCue's own UI is never attached to a tool receipt;
 * - the batch keeps the newest valid observation; a call that merely echoes the old context
 *   (e.g. finish / validation error) can never overwrite a newer fresh snapshot.
 */
class LiveBatchTracker(private val selfPackage: String? = null) {
    /** M-08: the full immutable block (code+message+package) invalidates the rest of the batch. */
    private var invalidatedBlock: LiveBlock? = null
    private var invalidatedSensitive: Boolean = false
    private var invalidatedSelf: Boolean = false
    private var latestFresh: LiveScreenSnapshot? = null

    /** Applies batch-level invalidation to the per-call context built by the manager. */
    fun contextFor(context: LiveToolContext, callName: String? = null): LiveToolContext {
        if (invalidatedBlock == null && !invalidatedSensitive && !invalidatedSelf) {
            val receipt = latestFresh ?: context.receiptSnapshot ?: context.snapshot
            if (callName == "finish" && latestFresh != null) {
                return context.copy(snapshot = latestFresh, receiptSnapshot = receipt)
            }
            // The batch snapshot remains authoritative for snapshotId validation; receipts use the
            // newest safe observation so a validation/confirmation failure never shows old summary.
            return context.copy(receiptSnapshot = receipt)
        }
        val snapshot = null // any invalidation discards the old observation context for the rest of the batch
        val block = invalidatedBlock
        if (block != null) {
            // M-08: code/message/package always come from the same cached block; never combine an
            // old block code with a newer context package.
            return context.copy(
                snapshot = snapshot,
                receiptSnapshot = null,
                blockedCode = block.code,
                blockedMessage = block.message,
                blockedPackageName = block.packageName,
                block = block,
                sensitiveFieldPage = invalidatedSensitive || context.sensitiveFieldPage,
            )
        }
        return context.copy(
            snapshot = snapshot,
            receiptSnapshot = null,
            blockedCode = null,
            blockedMessage = null,
            blockedPackageName = "",
            block = null,
            sensitiveFieldPage = invalidatedSensitive || context.sensitiveFieldPage,
        )
    }

    fun latestFreshSnapshot(): LiveScreenSnapshot? = latestFresh

    data class Observation(
        /** Outcome with stale/self screen summaries removed; use this for the function response. */
        val outcome: LiveToolOutcome,
        /** M-08: complete immutable block attribution (null for sensitive/self invalidations). */
        val block: LiveBlock?,
        val needsUser: Boolean,
        val selfApp: Boolean,
        /** Only a real fresh observation; echoed old context is never reported as fresh. */
        val freshSnapshot: LiveScreenSnapshot?,
    ) {
        val blockCode: String? get() = block?.code
        val blockMessage: String? get() = block?.message
    }

    fun observe(outcome: LiveToolOutcome): Observation {
        val raw = outcome.screenSnapshot
        val isSelf = raw != null && isSelfSnapshot(raw)
        val sanitized = if (isSelf) outcome.copy(screenSummary = null, screenSnapshot = null) else outcome
        val explicitBlock = sanitized.block?.let { block ->
            if (block.message.isBlank()) block.copy(message = sanitized.screenBlockMessage ?: sanitized.message) else block
        }
        val blocking = explicitBlock ?: sanitized.screenBlockCode?.let { code ->
            LiveBlock(code, sanitized.screenBlockMessage ?: sanitized.message, sanitized.blockedPackageName)
        }
        val blockCode = blocking?.code
        return when {
            blockCode == dev.droidcue.app.safety.ScreenAccessPolicy.CODE_SELF_APP -> {
                invalidatedSelf = true
                invalidatedBlock = null
                invalidateSnapshot()
                Observation(
                    outcome = sanitized.copy(screenSummary = null, screenSnapshot = null),
                    block = blocking,
                    needsUser = false,
                    selfApp = true,
                    freshSnapshot = null,
                )
            }
            blocking != null -> {
                invalidate(blocking)
                Observation(
                    outcome = sanitized.copy(screenSummary = null, screenSnapshot = null),
                    block = blocking,
                    needsUser = false,
                    selfApp = false,
                    freshSnapshot = null,
                )
            }
            sanitized.status == LiveToolOutcome.STATUS_BLOCKED_PROTECTED ||
                sanitized.status == LiveToolOutcome.STATUS_BLOCKED_SENSITIVE ||
                sanitized.status == LiveToolOutcome.STATUS_DEVICE_LOCKED ||
                sanitized.status == LiveToolOutcome.STATUS_TAKE_OVER -> {
                val block = LiveBlock(sanitized.status, sanitized.message, sanitized.blockedPackageName)
                invalidate(block)
                Observation(
                    outcome = sanitized.copy(screenSummary = null, screenSnapshot = null),
                    block = block,
                    needsUser = false,
                    selfApp = false,
                    freshSnapshot = null,
                )
            }
            sanitized.status == LiveToolOutcome.STATUS_NEEDS_USER -> {
                invalidatedSensitive = true
                invalidatedBlock = null
                invalidateSnapshot()
                Observation(
                    outcome = sanitized.copy(screenSummary = null, screenSnapshot = null),
                    block = null,
                    needsUser = true,
                    selfApp = false,
                    freshSnapshot = null,
                )
            }
            isSelf -> {
                invalidatedSelf = true
                invalidatedBlock = null
                invalidateSnapshot()
                Observation(
                    outcome = sanitized,
                    block = null,
                    needsUser = false,
                    selfApp = true,
                    freshSnapshot = null,
                )
            }
            sanitized.sensitiveFieldPage() -> {
                invalidatedSensitive = true
                invalidatedBlock = null
                invalidateSnapshot()
                Observation(
                    outcome = sanitized.copy(screenSummary = null, screenSnapshot = null),
                    block = null,
                    needsUser = true,
                    selfApp = false,
                    freshSnapshot = null,
                )
            }
            else -> {
                val fresh = if (outcome.freshObservation) raw else null
                if (fresh != null && !sanitized.sensitiveFieldPage() && !isSelfSnap(fresh)) {
                    latestFresh = fresh
                }
                Observation(
                    outcome = sanitized,
                    block = null,
                    needsUser = false,
                    selfApp = false,
                    freshSnapshot = fresh,
                )
            }
        }
    }

    private fun isSelfSnap(snapshot: LiveScreenSnapshot): Boolean = isSelfSnapshot(snapshot)

    private fun invalidateSnapshot() {
        latestFresh = null
    }

    private fun LiveToolOutcome.sensitiveFieldPage(): Boolean =
        screenSnapshot?.hasSensitiveField == true || screenSnapshot?.sensitiveScanIncomplete == true

    private fun isSelfSnapshot(snapshot: LiveScreenSnapshot): Boolean {
        // DroidCue's own UI is a normal observation now; secret controls are filtered from the
        // snapshot and refused at execution, so no self-package invalidation is needed here.
        return false
    }

    private fun invalidate(block: LiveBlock) {
        invalidatedBlock = block
        invalidatedSensitive = false
        invalidatedSelf = false
        latestFresh = null
    }
}

/** Receipt delivery classification for Live tool responses (M2). */
object LiveReceiptPolicy {
    sealed interface SendResult {
        data object Delivered : SendResult
        /** The action ran but the model never received its result: outcome is uncertain, no replay. */
        data object Uncertain : SendResult
    }

    fun classify(sent: Boolean): SendResult = if (sent) SendResult.Delivered else SendResult.Uncertain

    /** Once a receipt failed, the worker must not keep executing queued calls blindly. */
    fun allowFurtherToolCalls(uncertain: Boolean): Boolean = !uncertain

    fun uncertainNotice(): String = "动作已执行，但工具回执未能送达模型（结果不确定，不会自动重放）。请结束并重新开启会话。"
}


/**
 * Tracks side-effecting Live actions whose tool receipt has not been confirmed by the server yet.
 * H3: Gemini Live has no explicit per-receipt acknowledgement, and an unrelated inbound audio /
 * transcript / toolCall / turnComplete message does NOT prove our specific toolResponse was
 * delivered. A receipt handed to OkHttp is only "queued"; unless a future protocol acknowledgement
 * calls [markDelivered] with correlated call ids, pending receipts stay pending and a disconnect
 * turns them into a persistent uncertain state (never auto-replayed).
 */
class LiveDeliveryTracker {
    private val pending = linkedSetOf<String>()
    private val queued = linkedSetOf<String>()

    @Volatile
    var uncertain: Boolean = false
        private set

    @Synchronized
    fun registerDispatched(callId: String) {
        if (callId.isNotBlank()) pending += callId
    }

    /** Receipt was accepted by the local WebSocket send queue; remote delivery is still unproven. */
    @Synchronized
    fun markQueued(callIds: Collection<String>) {
        if (callIds.isEmpty()) return
        val keep = callIds.toSet()
        pending.forEach { if (it in keep) queued += it }
    }

    /** Only an explicit, call-correlated delivery acknowledgement may clear pending receipts. */
    @Synchronized
    fun markDelivered(callIds: Collection<String>) {
        if (callIds.isEmpty()) return
        val remove = callIds.toSet()
        pending.removeAll(remove)
        queued.removeAll(remove)
    }

    @Synchronized
    fun markUncertain() {
        uncertain = true
    }

    /**
     * Connection/session ended: every still-pending dispatched action has an unknown delivery
     * outcome. Returns whether the session is (now) uncertain.
     */
    @Synchronized
    fun onConnectionLost(): Boolean {
        if (pending.isNotEmpty()) {
            pending.clear()
            queued.clear()
            uncertain = true
        }
        return uncertain
    }

    @Synchronized
    fun pendingCount(): Int = pending.size

    @Synchronized
    fun queuedCount(): Int = queued.size

    @Synchronized
    fun reset() {
        pending.clear()
        queued.clear()
        uncertain = false
    }
}
