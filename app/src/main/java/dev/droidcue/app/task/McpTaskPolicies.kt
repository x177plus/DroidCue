package dev.droidcue.app.task

/** Shared MCP task duration constants used by TaskEngine/McpServer/queue propagation tests. */
object McpTaskLimits {
    const val DEFAULT_MAX_DURATION_MS: Long = 300_000L
    const val MIN_MAX_DURATION_MS: Long = 5_000L
    const val MAX_MAX_DURATION_MS: Long = 1_800_000L
}

/**
 * H2: MCP automation executions inherit max_duration_ms; ordinary app/voice/manual automation
 * keeps null (no added task deadline).
 */
object McpAutomationBudgetPolicy {
    fun effectiveMaxDurationMs(sourceIsMcp: Boolean, requestedMs: Long?): Long? =
        if (!sourceIsMcp) null else (requestedMs ?: McpTaskLimits.DEFAULT_MAX_DURATION_MS)

    fun queuedTaskMaxDurationMs(requestedMs: Long?): Long =
        requestedMs ?: McpTaskLimits.DEFAULT_MAX_DURATION_MS
}

/**
 * H3/MC-P: shared busy/take-over decision for both MCP on_busy policies. A user-attention hold
 * (NEEDS_USER / take_over) is a blocker even after the original task released the device lock.
 */
object McpBusyBlockerPolicy {
    enum class OnBusyAction { START, ENQUEUE, REJECT }

    fun resolveBlocker(
        activeTaskId: String?,
        taskActive: Boolean,
        executionGateHeld: Boolean,
        executionGateOwner: String?,
        attentionHoldActive: Boolean,
        userHoldTaskId: String?,
        hasDeferredInstructions: Boolean,
        /** H5-03/M5-02: queue head already in STARTING admission occupies the device order. */
        startingTaskId: String? = null,
        /** M5-02: waiting queue head / an in-progress drain owns the next start slot. */
        queuedHeadId: String? = null,
        drainInProgress: Boolean = false,
    ): String? = when {
        activeTaskId != null && taskActive -> activeTaskId
        executionGateHeld -> executionGateOwner.orEmpty()
        attentionHoldActive -> userHoldTaskId ?: "needs_user"
        startingTaskId != null -> startingTaskId
        queuedHeadId != null -> queuedHeadId
        drainInProgress -> "mcp_queue_drain"
        hasDeferredInstructions -> "deferred_instruction"
        else -> null
    }

    fun onBusy(blockerId: String?, queueIfBusy: Boolean): OnBusyAction = when {
        blockerId == null -> OnBusyAction.START
        queueIfBusy -> OnBusyAction.ENQUEUE
        else -> OnBusyAction.REJECT
    }

    fun rejectsMcpStartForAttentionHold(sourceIsMcp: Boolean, attentionHoldActive: Boolean): Boolean =
        sourceIsMcp && attentionHoldActive
}

/**
 * M9: external stable task id vs internal redirected run id. MCP callers keep the original
 * queued/direct task id for status, idempotency reuse and cancellation; internal execution keeps
 * resolving through the redirect map.
 */
object McpTaskIdentityPolicy {
    fun resolveInternalId(requestedId: String?, resolveAlias: (String) -> String?): String? {
        val requested = requestedId?.takeIf { it.isNotBlank() } ?: return null
        var current = requested
        repeat(4) {
            val next = resolveAlias(current)
            if (next == null || next == current) return current
            current = next
        }
        return current
    }

    fun displayId(requestedId: String?, internalId: String, reverseAlias: (String) -> String?): String {
        val requested = requestedId?.takeIf { it.isNotBlank() }
        // An explicitly requested external alias is preserved; an internal run id (or omitted id)
        // always maps back to the stable external task id when a redirect exists.
        if (requested != null && requested != internalId) return requested
        return reverseAlias(internalId)?.takeIf { it.isNotBlank() } ?: requested ?: internalId
    }
}
