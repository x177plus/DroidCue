package dev.droidcue.app.agent

/**
 * Per-task approval memory for confirmation-protected actions.
 *
 * Once the user approves an action, a failed/retried attempt of the exact same action in the same
 * task reuses that approval instead of asking again. The grant is removed when the action succeeds,
 * and the ledger is discarded when the task ends.
 */
internal class ApprovalLedger {
    private val approved = mutableSetOf<String>()

    @Synchronized
    fun approve(signature: String) {
        approved += signature
    }

    @Synchronized
    fun isApproved(signature: String): Boolean = signature in approved

    @Synchronized
    fun markSucceeded(signature: String) {
        approved -= signature
    }

    /** Invalidates an approval when the bound screen/target/risk changed (snapshot_stale etc.). */
    @Synchronized
    fun revoke(signature: String) {
        approved -= signature
    }
}
