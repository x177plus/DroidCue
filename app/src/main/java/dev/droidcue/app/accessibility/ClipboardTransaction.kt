package dev.droidcue.app.accessibility

import java.util.UUID

/** Snapshot of the primary clipboard used by [ClipboardTransaction]. */
data class ClipboardSnapshot(
    val present: Boolean,
    val label: String?,
    val text: String?,
    val isText: Boolean,
    val timestamp: Long = 0L,
    /** Android adapter carries the original ClipData here so non-text clips can be restored intact. */
    val payload: Any? = null,
)

interface ClipboardPort {
    /** Returns null when the clipboard could not be read (unreadable), not when it is empty. */
    fun current(): ClipboardSnapshot?
    fun setText(label: String, text: String): Boolean
    fun clear()
    fun restore(snapshot: ClipboardSnapshot): Boolean
}

data class ClipboardWrite(val label: String, val text: String, val timestamp: Long)

/**
 * One input action's clipboard transaction (B4/H13/H15).
 *
 * - Every write uses a random per-transaction prefix plus a sequence number, so labels are unique
 *   across transactions and process restarts.
 * - The original clipboard state must be established (readable) before the transaction may write:
 *   an empty clipboard and an unreadable clipboard are distinguished, and when the original state
 *   cannot be proven the clipboard fallback is disabled instead of writing blindly.
 * - A write is only considered successful when a readback confirms the exact label and text.
 * - Before ACTION_PASTE, [confirmPaste] requires the clipboard to still carry this exact write
 *   (label + expected text + timestamp) and callers invoke it immediately before ACTION_PASTE.
 * - A WebView cut is recorded only when the expected cut text is observed, the clipboard actually
 *   changed from its pre-cut snapshot, and both snapshots were readable; otherwise the content
 *   cannot be attributed to this transaction and restoration never overwrites it.
 * - Restoration only overwrites the clipboard when it still matches the LAST known content written
 *   by this transaction (label, text and timestamp). User clears, non-text clips, user re-copies and
 *   any unattributable content are left alone.
 */
class ClipboardTransaction(
    private val clip: ClipboardPort?,
    private val idFactory: () -> String = { UUID.randomUUID().toString().replace("-", "").take(12) },
) {
    private val transactionId: String = idFactory().ifBlank { UUID.randomUUID().toString().replace("-", "").take(12) }
    private val oldRead: ClipboardSnapshot? = runCatching { clip?.current() }.getOrNull()
    private val old: ClipboardSnapshot? = oldRead
    private val oldPresent: Boolean = oldRead?.present == true
    /** Safe transaction possible only when the original clipboard state was actually readable. */
    private val transactionAvailable: Boolean = clip != null && oldRead != null
    private var sequence = 0
    private var wroteAny = false
    private var lastKnown: ClipboardWrite? = null
    private val knownLabels = mutableSetOf<String>()
    private val knownContents = mutableSetOf<String>()

    val lastKnownText: String get() = lastKnown?.text.orEmpty()

    fun write(labelBase: String, text: String): ClipboardWrite? {
        if (!transactionAvailable) return null
        val manager = clip ?: return null
        val label = "droidcue-$transactionId-$labelBase-${++sequence}"
        val ok = runCatching { manager.setText(label, text) }.getOrDefault(false)
        if (!ok) return null
        val current = runCatching { manager.current() }.getOrNull() ?: return null
        if (!current.present || !current.isText) return null
        if (current.label != label || current.text != text) return null
        val written = ClipboardWrite(label, text, current.timestamp)
        wroteAny = true
        lastKnown = written
        knownLabels += label
        knownContents += text
        return written
    }

    /** Must be called immediately before ACTION_PASTE: proves the clip still belongs to [expected]. */
    fun confirmPaste(expected: ClipboardWrite, expectedText: String): Boolean {
        if (expected.text != expectedText) return false
        val current = runCatching { clip?.current() }.getOrNull() ?: return false
        if (!current.present || !current.isText) return false
        if (current.label != expected.label || current.text != expectedText) return false
        if (expected.timestamp != 0L && current.timestamp != expected.timestamp) return false
        return true
    }

    /** Reads the clipboard immediately before ACTION_CUT so the post-cut change can be verified. */
    fun snapshotBeforeCut(): ClipboardSnapshot? =
        if (!transactionAvailable) null else runCatching { clip?.current() }.getOrNull()

    /**
     * Records the clipboard produced by a WebView ACTION_CUT only when it can be attributed to this
     * cut: expected cut text matches exactly, the clipboard actually changed from [beforeCut], and
     * the pre-cut snapshot was readable. Returns true only when it was recorded.
     */
    fun recordCut(expectedText: String, beforeCut: ClipboardSnapshot?): Boolean {
        if (!transactionAvailable || expectedText.isEmpty() || beforeCut == null) return false
        val current = runCatching { clip?.current() }.getOrNull() ?: return false
        if (!current.present || !current.isText) return false
        val text = current.text ?: return false
        if (text != expectedText) return false
        val changed = current.label != beforeCut.label || current.text != beforeCut.text ||
            current.timestamp != beforeCut.timestamp || current.present != beforeCut.present
        if (!changed) return false
        val label = current.label
        wroteAny = true
        val recorded = ClipboardWrite(label.orEmpty(), text, current.timestamp)
        lastKnown = recorded
        if (label != null) knownLabels += label
        knownContents += text
        return true
    }

    fun restore() {
        val manager = clip ?: return
        if (!transactionAvailable) return
        runCatching {
            val current = manager.current()
            val decision = ClipboardRestorePolicy.decide(
                wroteAny = wroteAny,
                oldPresent = oldPresent,
                currentPresent = current?.present == true,
                currentIsText = current?.isText == true,
                currentLabel = current?.label,
                currentText = current?.text,
                currentTimestamp = current?.timestamp ?: 0L,
                ourLabels = knownLabels,
                knownContents = knownContents,
                lastKnownLabel = lastKnown?.label,
                lastKnownText = lastKnown?.text,
                lastKnownTimestamp = lastKnown?.timestamp ?: 0L,
                hasLastKnown = lastKnown != null,
            )
            when (decision) {
                ClipboardRestorePolicy.RestoreDecision.RESTORE_OLD -> old?.let { manager.restore(it) }
                ClipboardRestorePolicy.RestoreDecision.CLEAR_OURS -> manager.clear()
                ClipboardRestorePolicy.RestoreDecision.LEAVE -> Unit
            }
        }
    }
}

/**
 * Production paste gate shared by WebView and native input paths (B4):
 * 1. write our text and verify label+text readback;
 * 2. re-resolve the target and run every guard/safety check ([targetReady]);
 * 3. FINAL ownership check (label+text+timestamp) immediately before the actual ACTION_PASTE call;
 * 4. invoke [paste] which must only perform ACTION_PASTE.
 * A clipboard replaced during targetReady() therefore never gets pasted.
 */
class SafePasteCoordinator(private val transaction: ClipboardTransaction) {
    fun paste(
        labelBase: String,
        text: String,
        targetReady: () -> Boolean,
        paste: () -> Boolean,
    ): Boolean {
        val written = transaction.write(labelBase, text) ?: return false
        if (!targetReady()) return false
        if (!transaction.confirmPaste(written, text)) return false
        return paste()
    }
}
