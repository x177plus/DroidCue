package dev.droidcue.app.accessibility

/**
 * Decides whether an input action may restore the clipboard it replaced (B4/H15 privacy fix).
 *
 * A transaction writes with a unique random label and records the exact clip (label, text and
 * timestamp) produced by its own writes or a verified WebView cut (expected cut text + observed
 * clipboard change from a readable pre-cut snapshot). Restoration is allowed only when the current
 * clipboard still matches the LAST known attributable clip; when the original clipboard was
 * unreadable no transaction write/cut is recorded at all and restoration never touches it:
 * - user cleared the clipboard (no primary clip) -> never restore the old content;
 * - user copied non-text content (image/URI/etc.) -> never overwrite;
 * - content/label/timestamp that cannot be attributed to the latest write -> never overwrite;
 * - when a transaction supplies last-known fields, label + text (+ timestamp when known) must match.
 */
object ClipboardRestorePolicy {
    enum class RestoreDecision {
        RESTORE_OLD,
        CLEAR_OURS,
        LEAVE,
    }

    fun decide(
        wroteAny: Boolean,
        oldPresent: Boolean,
        currentPresent: Boolean,
        currentIsText: Boolean,
        currentLabel: String?,
        currentText: String?,
        ourLabels: Set<String>,
        knownContents: Set<String>,
        currentTimestamp: Long = 0L,
        lastKnownLabel: String? = null,
        lastKnownText: String? = null,
        lastKnownTimestamp: Long = 0L,
        hasLastKnown: Boolean = lastKnownLabel != null || lastKnownText != null,
    ): RestoreDecision {
        if (!wroteAny) return RestoreDecision.LEAVE
        // A missing primary clip means the user/system cleared it after our write: do not rewrite old content.
        if (!currentPresent) return RestoreDecision.LEAVE
        if (!currentIsText) return RestoreDecision.LEAVE
        if (hasLastKnown) {
            val labelMatches = (currentLabel.orEmpty()) == (lastKnownLabel.orEmpty())
            val textMatches = currentText != null && currentText == lastKnownText
            val timeMatches = lastKnownTimestamp == 0L || currentTimestamp == lastKnownTimestamp
            if (!labelMatches || !textMatches || !timeMatches) return RestoreDecision.LEAVE
        } else {
            // Legacy path without a recorded last clip: require BOTH label and text attribute so a
            // user re-copy of the same text under another label can never be overwritten.
            val labelOurs = !currentLabel.isNullOrBlank() && currentLabel in ourLabels
            val textOurs = currentText != null && currentText in knownContents
            if (!labelOurs || !textOurs) return RestoreDecision.LEAVE
        }
        return if (oldPresent) RestoreDecision.RESTORE_OLD else RestoreDecision.CLEAR_OURS
    }

    /** Boolean helper for callers that only need restore-vs-leave. */
    fun shouldRestore(
        placedLabel: String,
        knownContents: Set<String>,
        currentLabel: String?,
        currentText: String?,
        oldPresent: Boolean = true,
        wroteAny: Boolean = true,
        currentPresent: Boolean = currentLabel != null || currentText != null,
        currentIsText: Boolean = true,
    ): Boolean = decide(
        wroteAny = wroteAny,
        oldPresent = oldPresent,
        currentPresent = currentPresent,
        currentIsText = currentIsText,
        currentLabel = currentLabel,
        currentText = currentText,
        ourLabels = if (placedLabel.isBlank()) emptySet() else setOf(placedLabel),
        knownContents = knownContents,
    ) == RestoreDecision.RESTORE_OLD
}
