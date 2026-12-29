package dev.droidcue.app.accessibility

import java.security.MessageDigest

/**
 * Dynamic-page tolerance policy for continuously animated but structurally stable foreground pages.
 *
 * A service snapshot is marked [UiSnapshot.dynamicContent] only while a sustained animation event
 * burst is active for the foreground package. Under that explicit flag, continuity/dispatch checks
 * compare the page's structural skeleton (visible on-screen element identities: class, view-id,
 * package, actionable flags) instead of mutable text/description/placeholder/bounds that animated
 * banners and rotating hints keep changing. Static snapshots (the default) keep the strict full
 * content/context fingerprint checks unchanged.
 *
 * Safety is preserved separately: package/window-list/window-identity equality, sensitive-field
 * scan (CLEAN and complete), lock/protected/self/system-dialog checks, window/content version
 * guards for significant events, and exact target-node identity checks at dispatch all remain.
 * Real page switches on dynamic pages are still rejected because their visible structural token
 * sets diverge beyond the overlap threshold or the bound target disappears.
 */
object DynamicScreenPolicy {
    /**
     * Minimum share of the expected snapshot's structural tokens that must still exist live, and
     * minimum share of live tokens explained by the expected snapshot. Expected coverage tolerates
     * lazy-loaded/ad/prefetch elements appearing during an animation burst; current coverage
     * rejects wholesale page replacements that merely share generic widget classes.
     */
    const val MIN_EXPECTED_TOKEN_COVERAGE: Double = 0.80
    const val MIN_CURRENT_TOKEN_COVERAGE: Double = 0.30

    /** Structural token for one on-screen element; excludes mutable text/description/bounds. */
    fun tokenOf(element: ScreenElement): String = buildString {
        append(element.packageName).append('|')
        append(element.className).append('|')
        append(element.viewId).append('|')
        append(element.editable).append('|')
        append(element.clickable).append('|')
        append(element.longClickable).append('|')
        append(element.scrollable).append('|')
        append(element.checkable).append('|')
        append(element.enabled)
    }

    fun structureTokens(elements: List<ScreenElement>): Set<String> =
        elements.asSequence()
            .filter { it.source != "ocr" && it.bounds != null }
            .map { tokenOf(it) }
            .toSet()

    fun compatibleTokens(expected: Set<String>, current: Set<String>): Boolean {
        if (expected.isEmpty() || current.isEmpty()) return false
        val intersection = expected.count { it in current }
        if (intersection <= 0) return false
        val expectedCoverage = intersection.toDouble() / expected.size.toDouble()
        val currentCoverage = intersection.toDouble() / current.size.toDouble()
        return expectedCoverage >= MIN_EXPECTED_TOKEN_COVERAGE &&
            currentCoverage >= MIN_CURRENT_TOKEN_COVERAGE
    }

    fun compatible(expectedElements: List<ScreenElement>, currentElements: List<ScreenElement>): Boolean =
        compatibleTokens(structureTokens(expectedElements), structureTokens(currentElements))

    /**
     * True when the bound target element still exists structurally in [currentElements]: same
     * package/class/view-id/flags/bounds, ignoring only mutable text/description/hint/labelHint.
     * Used to keep a dynamic-page dispatch pinned to the approved control.
     */
    fun targetStructurallyPresent(currentElements: List<ScreenElement>, target: ElementTargetSpec): Boolean =
        currentElements.any { element ->
            if (element.source == "ocr") return@any false
            if (element.bounds == null) return@any false
            structuralMatch(
                target = target,
                packageName = element.packageName,
                className = element.className,
                viewId = element.viewId,
                editable = element.editable,
                clickable = element.clickable,
                longClickable = element.longClickable,
                scrollable = element.scrollable,
                checkable = element.checkable,
                bounds = element.bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) },
            ) && observedLabelMatch(target, element.text, element.description, element.hint)
        }

    /**
     * Non-volatile targets must keep their observed label fields; volatile dynamic targets (e.g.
     * rotating search-bar placeholders) compare only structural identity.
     */
    fun observedLabelMatch(
        target: ElementTargetSpec,
        text: String,
        description: String,
        hint: String,
    ): Boolean {
        if (target.volatileObservedText) return true
        if (target.text.isNotEmpty() && text.trim() != target.text.trim()) return false
        if (target.description.isNotEmpty() && description.trim() != target.description.trim()) return false
        if (hint.trim() != target.hint.trim()) return false
        return true
    }

    fun structuralMatch(
        target: ElementTargetSpec,
        packageName: String,
        className: String,
        viewId: String,
        editable: Boolean,
        clickable: Boolean,
        longClickable: Boolean,
        scrollable: Boolean,
        checkable: Boolean,
        bounds: ElementBounds?,
    ): Boolean {
        if (target.packageName.isNotBlank() && packageName != target.packageName) return false
        if (target.className.isNotBlank() && className != target.className) return false
        if (target.viewId.isNotBlank() && viewId != target.viewId) return false
        target.editable?.let { if (editable != it) return false }
        target.clickable?.let { if (clickable != it) return false }
        target.longClickable?.let { if (longClickable != it) return false }
        target.scrollable?.let { if (scrollable != it) return false }
        target.checkable?.let { if (checkable != it) return false }
        if (target.bounds != null && bounds != target.bounds) return false
        return true
    }

    /**
     * Combined dynamic continuity check shared by pre-dispatch verification and batch freshness:
     * same package/window list/window identity (checked by callers) plus structural compatibility
     * of the visible tree. Returns a short digest of the token sets for diagnostics.
     */
    fun structureDigest(tokens: Set<String>): String {
        val raw = tokens.sorted().joinToString("\u0001")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
