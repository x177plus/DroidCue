package dev.droidcue.app.accessibility

/**
 * Bounded motion/transition handling for snapshots shown to the model.
 *
 * A snapshot is marked [UiSnapshot.unsettled] when the service observed accessibility animation
 * activity, content events, or a window transition while it was being captured. The engine may
 * then do one short, bounded micro-probe after the capture: if the page fingerprint is still the
 * same the snapshot is treated as settled; otherwise it stays unsettled and ordinary actions use
 * live target re-location (elements) or one conditional fresh-capture refinement (coordinates/OCR).
 *
 * Sustained animated pages keep [UiSnapshot.dynamicContent] and are never waited on indefinitely:
 * [needsProbe] is false for them and existing structural dynamic checks apply.
 */
object SnapshotMotionPolicy {
    /** Short bounded probe after an initially observed motion signal. */
    const val PROBE_DELAY_MS: Long = 150L
    /** Minimum remaining task budget required before doing a motion probe. */
    const val MIN_PROBE_REMAINING_MS: Long = 350L

    fun isUnstable(snapshot: UiSnapshot): Boolean = snapshot.unsettled || snapshot.dynamicContent

    /**
     * Only a one-off unsettled snapshot gets a micro-probe. Sustained dynamic pages would never
     * settle, so they keep their existing dynamic-structure dispatch handling.
     */
    fun needsProbe(snapshot: UiSnapshot): Boolean =
        snapshot.unsettled && !snapshot.dynamicContent && !snapshot.sensitiveScanIncomplete

    /**
     * True when a lightweight probe still represents the same visible observation. The tree
     * fingerprint includes every element's text/description/view-id/attributes/bounds, so equal
     * fingerprints prove that animated bounds settled or stayed put; a changed package/window or
     * element count is always treated as unsettled (the caller must not dispatch from the old
     * observation).
     */
    fun sameObservation(expected: UiSnapshot, probe: UiSnapshot): Boolean {
        if (expected.packageName != probe.packageName) return false
        if (expected.windowPackages != probe.windowPackages) return false
        if (expected.windowIdentity.isNotBlank() &&
            expected.windowIdentity != probe.windowIdentity
        ) return false
        if (expected.elements.size != probe.elements.size) return false
        val expectedFp = fingerprintOf(expected.packageName, expected.elements)
        val probeFp = fingerprintOf(probe.packageName, probe.elements)
        return expectedFp == probeFp
    }

    /**
     * True when a fresh capture still shows the same base page as the unstable observation. Used
     * before conditional visual target re-localization: a real page switch must fail stale rather
     * than refine a target on the new page. Canvas/games with no tree elements are allowed through
     * when package/window are unchanged because their visual target is refined on the fresh image.
     */
    fun sameBasePage(unstable: UiSnapshot, fresh: UiSnapshot): Boolean {
        if (unstable.packageName != fresh.packageName) return false
        if (unstable.windowPackages != fresh.windowPackages) return false
        if (unstable.windowIdentity.isNotBlank() &&
            unstable.windowIdentity != fresh.windowIdentity
        ) return false
        val unstableTree = unstable.elements.count { it.source != "ocr" }
        val freshTree = fresh.elements.count { it.source != "ocr" }
        if (unstableTree == 0 || freshTree == 0) return true
        return DynamicScreenPolicy.compatible(unstable.elements, fresh.elements)
    }
}
