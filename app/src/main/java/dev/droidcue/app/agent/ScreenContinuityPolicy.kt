package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.DynamicScreenPolicy
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextEvidence
import dev.droidcue.app.safety.ScreenAccessPolicy

internal sealed interface ScreenContinuityResult {
    data class Same(
        val snapshot: UiSnapshot,
        /** True when structural tolerance was used for a live-changing but skeleton-stable page. */
        val structuralDynamic: Boolean = false,
    ) : ScreenContinuityResult
    data class Stale(val packageName: String = "", val fingerprint: String = "") : ScreenContinuityResult
    data class Blocked(val packageName: String, val code: String, val message: String) : ScreenContinuityResult
}

/**
 * H1 pre-dispatch/confirmation readback check shared by executeTool and pure tests:
 * - package, visible window packages and the ORIGINAL window identity must all match (a new
 *   same-package/same-layout window is a different page);
 * - the tree-only continuity fingerprint must match (OCR-derived elements ignored, M1);
 * - non-target page context evidence (all non-target controls incl. clickable/editable labels)
 *   must match, catching same-Activity page switches even if the target itself is unchanged.
 */
internal object ScreenContinuityPolicy {
    fun evaluate(
        expected: UiSnapshot,
        current: UiSnapshot,
        ignoreChecked: Boolean = false,
        contextTarget: ElementTargetSpec? = null,
    ): ScreenContinuityResult {
        if (current.hasSensitiveField) {
            return ScreenContinuityResult.Blocked(
                current.packageName,
                "sensitive_field_page",
                "当前页面包含密码或验证码输入框，已暂停执行。",
            )
        }
        if (current.sensitiveScanIncomplete) {
            return ScreenContinuityResult.Blocked(
                current.packageName,
                ScreenAccessPolicy.CODE_SCAN_INCOMPLETE,
                ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE,
            )
        }
        val sameWindow = expected.packageName == current.packageName &&
            expected.windowPackages == current.windowPackages &&
            expected.windowIdentity == current.windowIdentity
        // Continuously animated foreground pages (dynamicContent) compare the visible structural
        // skeleton + bound target instead of mutable animated text/bounds. Static snapshots keep
        // the strict full-content and page-context fingerprints unchanged.
        val dynamicMode = sameWindow && (expected.dynamicContent || current.dynamicContent)
        val sameContent = if (dynamicMode) {
            DynamicScreenPolicy.compatible(expected.elements, current.elements)
        } else if (ignoreChecked) {
            expected.continuityFingerprint(includeChecked = false) ==
                current.continuityFingerprint(includeChecked = false)
        } else {
            expected.continuityFingerprint(includeChecked = true) ==
                current.continuityFingerprint(includeChecked = true)
        }
        val sameContext = if (dynamicMode) {
            sameContent &&
                (contextTarget == null ||
                    DynamicScreenPolicy.targetStructurallyPresent(current.elements, contextTarget))
        } else {
            contextFingerprint(expected, contextTarget) ==
                contextFingerprint(current, contextTarget)
        }
        if (sameWindow && sameContent && sameContext) {
            return ScreenContinuityResult.Same(
                current,
                structuralDynamic = dynamicMode && !current.dynamicContent,
            )
        }
        return ScreenContinuityResult.Stale(current.packageName, current.fingerprint)
    }

    private fun contextFingerprint(snapshot: UiSnapshot, target: ElementTargetSpec?): String =
        pageContextEvidence(snapshot.packageName, snapshot.elements, target).fingerprint
}
