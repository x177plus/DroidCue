package dev.droidcue.app.accessibility

/**
 * Predictable gates shared by the WebView/input flows:
 * - the identity spec used after typing/cutting ignores live text/description/inferred label
 *   (those change as a result of the action) while keeping geometry/resource-id/attributes, so the
 *   SAME approved control is re-resolved after every suspension and never a different focused field;
 * - cutting is allowed only when the dispatch guard is clear, selection succeeded on the same
 *   uniquely resolved editable non-password target;
 * - clearing succeeds only when the same target's readback content is actually empty.
 */
object InputActionPolicy {
    fun inputIdentitySpec(full: ElementTargetSpec): ElementTargetSpec =
        full.copy(text = "", description = "", labelHint = "", initialText = "")

    /**
     * B-02/H-02: complete receiver identity comparison shared by WorkflowRunner,
     * AgentEngine repair dispatch, WorkflowRepairVerifyPolicy readback and service re-resolution.
     * Requires window/form context, bounds, resource id/class/package, hint (untrimmed) and
     * attributes to match; a nullable/ambiguous receiver never matches.
     */
    fun inputReceiverMatches(
        wantedFull: ElementTargetSpec,
        actualFull: ElementTargetSpec,
        compareObservedText: Boolean = false,
    ): Boolean {
        if (actualFull.editable != true) return false
        val wanted = inputIdentitySpec(wantedFull)
        val actual = inputIdentitySpec(actualFull)
        if (wanted.packageName.isNotBlank() && actual.packageName.isNotBlank() &&
            wanted.packageName != actual.packageName
        ) return false
        if (wanted.packageName.isNotBlank() && actual.packageName.isBlank()) return false
        if (wanted.className.isNotBlank() && actual.className.isNotBlank() &&
            wanted.className != actual.className
        ) return false
        if (wanted.className.isNotBlank() && actual.className.isBlank()) return false
        if (wanted.windowIdentity.isNotBlank()) {
            if (actual.windowIdentity.isBlank() || wanted.windowIdentity != actual.windowIdentity) return false
        }
        if (wanted.formContext.isNotBlank() || actual.formContext.isNotBlank()) {
            if (wanted.formContext != actual.formContext) return false
        }
        if (wanted.bounds != null || actual.bounds != null) {
            if (wanted.bounds == null || actual.bounds == null || wanted.bounds != actual.bounds) return false
        }
        if (wanted.viewId.isNotBlank() || actual.viewId.isNotBlank()) {
            if (wanted.viewId.isBlank() || wanted.viewId != actual.viewId) return false
        } else if (wanted.bounds == null) {
            return false
        }
        if (wanted.hint != actual.hint) return false
        if (wanted.checkable != actual.checkable) return false
        if (wanted.clickable != actual.clickable) return false
        if (wanted.enabled != actual.enabled) return false
        if (compareObservedText && wantedFull.initialText != actualFull.initialText) return false
        return true
    }

    /** Exact input value equality (leading/trailing whitespace is meaningful; never trim). */
    fun inputTextEquals(readback: String, expected: String): Boolean = readback == expected

    fun canPerformCut(
        guardAllowed: Boolean,
        selectionSucceeded: Boolean,
        targetUniquelyResolved: Boolean,
        targetEditable: Boolean,
        targetPassword: Boolean,
    ): Boolean = guardAllowed && selectionSucceeded && targetUniquelyResolved && targetEditable && !targetPassword

    /** Clear succeeds only when the readback content is actually empty (whitespace is content). */
    fun clearSucceeded(readbackText: String): Boolean = readbackText.isEmpty()
}
