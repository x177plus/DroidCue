package dev.droidcue.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import dev.droidcue.app.accessibility.ApprovedTargetPolicy
import dev.droidcue.app.accessibility.ContentEventNoisePolicy
import dev.droidcue.app.accessibility.DynamicScreenPolicy
import dev.droidcue.app.accessibility.ElementResolveResult
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.fingerprintOf
import dev.droidcue.app.agent.AgentBatchFreshnessPolicy
import dev.droidcue.app.agent.DirectNodeTapPolicy
import dev.droidcue.app.agent.PlannedTargetResolver
import dev.droidcue.app.agent.ScreenContinuityPolicy
import dev.droidcue.app.agent.ScreenContinuityResult
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.safety.FieldScanState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v0.15.28 regression coverage for dynamic/animated foreground pages (Huawei Browser home) plus
 * fail-closed boundaries: animation noise bursts must not churn snapshot versions, dynamically
 * animated pages compare structural skeletons instead of mutable text/bounds, and real page
 * switches / foreground changes / sensitive fields / system dialogs / content changes still stale
 * or block actions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DynamicPageStabilityTest {
    companion object {
        private var securityProviderNames: Set<String> = emptySet()

        @org.junit.BeforeClass
        @JvmStatic
        fun captureSecurityProviders() {
            securityProviderNames = java.security.Security.getProviders().map { it.name }.toSet()
        }

        @org.junit.AfterClass
        @JvmStatic
        fun restoreSecurityProviders() {
            java.security.Security.getProviders()
                .map { it.name }
                .filter { it !in securityProviderNames }
                .forEach { java.security.Security.removeProvider(it) }
        }
    }

    private fun element(
        id: Int,
        text: String = "",
        description: String = "",
        hint: String = "",
        viewId: String = "",
        className: String = "TextView",
        bounds: Rect? = Rect(0, 0, 100, 100),
        clickable: Boolean = false,
        longClickable: Boolean = false,
        scrollable: Boolean = false,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        enabled: Boolean = true,
        packageName: String = "com.android.settings",
        labelHint: String = "",
        volatile: Boolean = false,
    ): ScreenElement = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = hint,
        viewId = viewId,
        className = className,
        bounds = bounds,
        clickable = clickable,
        longClickable = longClickable,
        scrollable = scrollable,
        editable = editable,
        checkable = checkable,
        checked = checked,
        enabled = enabled,
        packageName = packageName,
        labelHint = labelHint,
        volatileObservedText = volatile,
    )

    private fun snapshot(
        id: String,
        elements: List<ScreenElement>,
        packageName: String = "com.android.settings",
        dynamic: Boolean = false,
        windowIdentity: String = "id=1|title=Main|class=MainActivity",
        windowPackages: List<String> = listOf(packageName),
        hasSensitiveField: Boolean = false,
        sensitiveScanIncomplete: Boolean = false,
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = packageName,
        windowPackages = windowPackages,
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = elements.joinToString("\n") { it.label },
        fingerprint = fingerprintOf(packageName, elements),
        busy = false,
        hasSensitiveField = hasSensitiveField,
        windowVersion = 1L,
        contentVersion = 1L,
        secureProbed = true,
        windowIdentity = windowIdentity,
        windowsReadOk = true,
        sensitiveScanIncomplete = sensitiveScanIncomplete,
        dynamicContent = dynamic,
    )

    // ------------------------------------------------------------------
    // Animation event noise policy
    // ------------------------------------------------------------------

    @Test
    fun contentNoiseBurstSuppressesContinuousAnimationButNeverSignificantEvents() {
        val policy = ContentEventNoisePolicy()
        val t0 = 10_000L
        // Sparse noise events still bump the content version normally.
        assertTrue(policy.onEvent("com.app", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 1, t0).bumpContentVersion)
        assertTrue(policy.onEvent("com.app", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 1, t0 + 50).bumpContentVersion)
        // Third high-frequency subtree event enters the animation burst and is suppressed.
        val burst = policy.onEvent("com.app", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 1, t0 + 100)
        assertFalse(burst.bumpContentVersion)
        assertTrue(burst.inBurst)
        assertFalse(policy.onEvent("com.app", AccessibilityEvent.TYPE_VIEW_SCROLLED, 0, t0 + 150).bumpContentVersion)
        assertTrue(policy.isBurstActive("com.app", t0 + 200))
        // Another package does not inherit the burst.
        assertTrue(policy.onEvent("com.other", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 1, t0 + 300).bumpContentVersion)
        // Meaningful text/title content changes always bump and reset the burst.
        assertTrue(
            policy.onEvent("com.app", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 2, t0 + 500)
                .bumpContentVersion,
        )
        assertFalse(policy.isBurstActive("com.app", t0 + 600))
        assertTrue(
            policy.onEvent("com.app", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 2, t0 + 700)
                .bumpContentVersion,
        )
        assertTrue(policy.onEvent("com.app", AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, 0, t0 + 800).bumpContentVersion)
        // Window state changes always bump and reset any burst.
        assertTrue(policy.onEvent("com.app", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 0, t0 + 900).bumpContentVersion)
        // Burst expires after its hold window; the next noise event bumps normally again.
        val p2 = ContentEventNoisePolicy()
        assertTrue(p2.onEvent("a", AccessibilityEvent.TYPE_VIEW_SCROLLED, 0, 0).bumpContentVersion)
        assertTrue(p2.onEvent("a", AccessibilityEvent.TYPE_VIEW_SCROLLED, 0, 100).bumpContentVersion)
        assertFalse(p2.onEvent("a", AccessibilityEvent.TYPE_VIEW_SCROLLED, 0, 200).bumpContentVersion)
        assertTrue(p2.isBurstActive("a", 1_000))
        assertFalse(p2.isBurstActive("a", 10_000))
        assertTrue(p2.onEvent("a", AccessibilityEvent.TYPE_VIEW_SCROLLED, 0, 10_000).bumpContentVersion)
    }

    // ------------------------------------------------------------------
    // Dynamic structural comparison
    // ------------------------------------------------------------------

    private fun homeElements(hotWord: String, extraAd: Boolean = false): List<ScreenElement> {
        val base = mutableListOf(
            element(
                0, className = "EditText", description = hotWord,
                bounds = Rect(48, 243, 792, 363), clickable = true,
                labelHint = "搜索", volatile = true, packageName = "com.huawei.browser",
            ),
            element(
                1, text = "推荐", bounds = Rect(24, 387, 168, 489),
                packageName = "com.huawei.browser",
            ),
            element(
                2, className = "HwViewPager", viewId = "com.huawei.browser:id/viewPager",
                bounds = Rect(48, 924, 1032, 1662), scrollable = true,
                packageName = "com.huawei.browser",
            ),
            element(
                3, className = "FrameLayout", viewId = "com.huawei.browser:id/carousel_item_layout",
                bounds = if (hotWord.length > 9) Rect(48, 924, 990, 1662) else Rect(48, 924, 961, 1662),
                clickable = true, packageName = "com.huawei.browser",
            ),
            element(
                4, className = "LinearLayout", viewId = "com.huawei.browser:id/news_item_like",
                bounds = Rect(810, 1963, 984, 2048), clickable = true, packageName = "com.huawei.browser",
            ),
        )
        if (extraAd) {
            base += element(
                5, className = "RelativeLayout", viewId = "com.huawei.browser:id/hiad_id_video",
                bounds = Rect(48, 2168, 1032, 2220), clickable = true, packageName = "com.huawei.browser",
            )
        }
        return base
    }

    private fun switchedPageElements(): List<ScreenElement> = listOf(
        element(
            0, className = "EditText", viewId = "com.huawei.browser:id/search_input",
            bounds = Rect(100, 100, 600, 160), editable = true, clickable = true,
            packageName = "com.huawei.browser",
        ),
        element(
            1, className = "RecyclerView", viewId = "com.huawei.browser:id/results_list",
            bounds = Rect(0, 200, 1000, 900), scrollable = true, packageName = "com.huawei.browser",
        ),
        element(
            2, className = "TextView", viewId = "com.huawei.browser:id/result_title", text = "搜索结果",
            bounds = Rect(20, 220, 900, 280), packageName = "com.huawei.browser",
        ),
    )

    @Test
    fun dynamicPolicyToleratesAnimatedTextAndLazyNodesButRejectsPageSwitch() {
        val expected = homeElements("热门一", extraAd = false)
        val animated = homeElements("热门二更长一些", extraAd = true)
        // Animated text/bounds collapse into the same structural tokens; the extra lazy ad node
        // leaves the expected coverage at 100% and current coverage above the minimum.
        assertTrue(DynamicScreenPolicy.compatible(expected, animated))
        assertTrue(
            DynamicScreenPolicy.compatibleTokens(
                DynamicScreenPolicy.structureTokens(expected),
                DynamicScreenPolicy.structureTokens(animated),
            ),
        )
        // A real page replacement shares almost no page-specific structural tokens.
        assertFalse(DynamicScreenPolicy.compatible(expected, switchedPageElements()))
        assertFalse(DynamicScreenPolicy.compatible(expected, emptyList()))
        assertFalse(DynamicScreenPolicy.compatible(emptyList(), animated))
        // A massive unrelated token set fails even if a few generic tokens overlap.
        val hugeUnrelated = (0..30).map { i ->
            element(
                i, className = "CustomView$i", viewId = "com.huawei.browser:id/other_$i",
                bounds = Rect(0, i * 20, 100, i * 20 + 15), packageName = "com.huawei.browser",
            )
        } + homeElements("热门一").take(1)
        assertFalse(DynamicScreenPolicy.compatible(expected, hugeUnrelated))

        // Bound target presence ignores volatile observed labels but keeps structural identity.
        val volatileTarget = ElementTargetResolver.specOf(expected[0])
        assertTrue(volatileTarget.volatileObservedText)
        assertTrue(DynamicScreenPolicy.targetStructurallyPresent(animated, volatileTarget))
        val moved = animated.map { if (it.id == 0) it.copy(bounds = Rect(48, 300, 792, 420)) else it }
        assertFalse(DynamicScreenPolicy.targetStructurallyPresent(moved, volatileTarget))

        val nonVolatile = ElementTargetResolver.specOf(
            element(9, description = "发送", viewId = "btn_send", bounds = Rect(10, 10, 90, 90), clickable = true),
        ).copy(volatileObservedText = false)
        val changedLabel = listOf(
            element(
                9, description = "删除", viewId = "btn_send", bounds = Rect(10, 10, 90, 90), clickable = true,
            ),
        )
        assertFalse(DynamicScreenPolicy.targetStructurallyPresent(changedLabel, nonVolatile))
    }

    @Test
    fun dynamicScreenContinuityAndBatchFreshnessKeepFailClosedBoundaries() {
        val expectedElements = homeElements("热门一")
        val animatedElements = homeElements("热门二更长一些", extraAd = true)
        val expected = snapshot("D1", expectedElements, dynamic = true)
        val current = snapshot("D2", animatedElements, dynamic = true)
        val target = ElementTargetResolver.specOf(expectedElements[0])
        assertTrue(
            ScreenContinuityPolicy.evaluate(expected, current, contextTarget = target) is ScreenContinuityResult.Same,
        )
        // Same window required.
        assertTrue(
            ScreenContinuityPolicy.evaluate(
                expected, current.copy(windowIdentity = "id=2|title=Other|class=MainActivity"),
                contextTarget = target,
            ) is ScreenContinuityResult.Stale,
        )
        assertTrue(
            ScreenContinuityPolicy.evaluate(
                expected, current.copy(packageName = "com.other"), contextTarget = target,
            ) is ScreenContinuityResult.Stale,
        )
        // Real page switch rejected even on dynamically animated pages.
        val switched = snapshot("D3", switchedPageElements(), dynamic = true)
        assertTrue(
            ScreenContinuityPolicy.evaluate(expected, switched, contextTarget = target) is ScreenContinuityResult.Stale,
        )
        // Bound target moved/disappeared rejected.
        val moved = snapshot(
            "D4",
            animatedElements.map { if (it.id == 0) it.copy(bounds = Rect(48, 300, 792, 420)) else it },
            dynamic = true,
        )
        assertTrue(
            ScreenContinuityPolicy.evaluate(expected, moved, contextTarget = target) is ScreenContinuityResult.Stale,
        )
        // Sensitive field / incomplete scan fail closed.
        assertTrue(
            ScreenContinuityPolicy.evaluate(expected, current.copy(hasSensitiveField = true))
                is ScreenContinuityResult.Blocked,
        )
        val incomplete = ScreenContinuityPolicy.evaluate(
            expected, current.copy(sensitiveScanIncomplete = true),
        ) as ScreenContinuityResult.Blocked
        assertEquals("sensitive_scan_incomplete", incomplete.code)

        // Static pages keep exact content/context fingerprint checks (real content change stale).
        val staticPrev = snapshot("S1", listOf(element(0, text = "列表页")))
        val staticChanged = snapshot("S2", listOf(element(0, text = "隐私设置")))
        assertTrue(ScreenContinuityPolicy.evaluate(staticPrev, staticChanged) is ScreenContinuityResult.Stale)
        assertTrue(
            ScreenContinuityPolicy.evaluate(staticPrev, staticPrev.copy(id = "S3"))
                is ScreenContinuityResult.Same,
        )

        assertTrue(AgentBatchFreshnessPolicy.isContinuous(expected, current, allowCheckedOnlyChange = true))
        assertFalse(AgentBatchFreshnessPolicy.isContinuous(expected, switched, allowCheckedOnlyChange = true))
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(
                expected, current.copy(hasSensitiveField = true), allowCheckedOnlyChange = true,
            ),
        )
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(
                expected, current.copy(sensitiveScanIncomplete = true), allowCheckedOnlyChange = true,
            ),
        )
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(
                expected, current.copy(windowIdentity = "win-B"), allowCheckedOnlyChange = true,
            ),
        )
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(
                expected,
                current.copy(windowPackages = listOf("com.android.settings", "com.android.permissioncontroller")),
                allowCheckedOnlyChange = true,
            ),
        )
        assertFalse(
            AgentBatchFreshnessPolicy.isContinuous(
                staticPrev, staticChanged, allowCheckedOnlyChange = true,
            ),
        )
    }

    @Test
    fun dynamicDispatchGuardStillRejectsStructureChangesSensitiveFieldsDialogsAndVersionDrift() {
        val base = DispatchCheckState(
            deviceLocked = false,
            activePackage = "com.android.settings",
            windowPackages = listOf("com.android.settings"),
            expectedPackage = "com.android.settings",
            sensitiveState = FieldScanState.CLEAN,
            contentVersion = 5L,
            expectedContentVersion = 5L,
            windowIdentity = "win-A",
            expectedWindowIdentity = "win-A",
            phase = DispatchPhase.PRE_DISPATCH,
            requireDynamicStructure = true,
            dynamicStructureOk = true,
        )
        assertTrue(ActionDispatchPolicy.evaluate(base) is DispatchDecision.Allow)
        fun denyKind(state: DispatchCheckState): DispatchDenyKind =
            (ActionDispatchPolicy.evaluate(state) as DispatchDecision.Deny).kind

        assertEquals(DispatchDenyKind.SCREEN_CHANGED, denyKind(base.copy(dynamicStructureOk = false)))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, denyKind(base.copy(activePackage = "com.other")))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, denyKind(base.copy(contentVersion = 6L)))
        assertEquals(DispatchDenyKind.SCREEN_CHANGED, denyKind(base.copy(windowIdentity = "win-B")))
        assertEquals(
            DispatchDenyKind.SENSITIVE_SCREEN,
            denyKind(base.copy(sensitiveState = FieldScanState.SENSITIVE)),
        )
        assertEquals(
            DispatchDenyKind.UNKNOWN_SCREEN,
            denyKind(base.copy(sensitiveState = FieldScanState.UNKNOWN)),
        )
        assertEquals(
            DispatchDenyKind.SYSTEM_DIALOG,
            denyKind(
                base.copy(
                    windowPackages = listOf("com.android.settings", "com.android.permissioncontroller"),
                ),
            ),
        )
        assertTrue(
            ActionDispatchPolicy.evaluate(base.copy(phase = DispatchPhase.POST_DISPATCH)) is DispatchDecision.Allow,
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            denyKind(base.copy(phase = DispatchPhase.POST_DISPATCH, dynamicStructureOk = false)),
        )
        assertEquals(
            DispatchDenyKind.SCREEN_CHANGED,
            denyKind(base.copy(phase = DispatchPhase.POST_DISPATCH, windowIdentity = "win-B")),
        )
    }

    // ------------------------------------------------------------------
    // Direct labeled node tap + volatile target identity
    // ------------------------------------------------------------------

    @Test
    fun directNodeTapPolicyAllowsOnlyExplicitLabeledClickableTaps() {
        fun allow(
            action: String = "tap",
            label: String = "搜索",
            clickable: Boolean = true,
            checkable: Boolean = false,
            editable: Boolean = false,
            bounds: Boolean = true,
            repair: Boolean = false,
            external: Boolean = false,
        ): Boolean = DirectNodeTapPolicy.allowsDirectNodeTap(
            actionName = action, label = label, clickable = clickable, checkable = checkable,
            editable = editable, boundsPresent = bounds, repairRequested = repair, externalMode = external,
        )
        assertTrue(allow())
        assertFalse(allow(label = " "))
        assertFalse(allow(clickable = false))
        assertFalse(allow(checkable = true))
        assertFalse(allow(editable = true))
        assertFalse(allow(bounds = false))
        assertFalse(allow(action = "long_press"))
        assertFalse(allow(action = "set_toggle"))
        assertFalse(allow(repair = true))
        assertFalse(allow(external = true))
    }

    @Test
    fun volatileTargetSpecIgnoresObservedLabelsButKeepsStructure() {
        val targetElement = element(
            1, className = "EditText", description = "热门一", bounds = Rect(10, 10, 300, 100),
            clickable = true, labelHint = "搜索", volatile = true,
        )
        val targetSpec = ElementTargetResolver.specOf(targetElement)
        val candidate = ElementTargetResolver.specOf(
            targetElement.copy(description = "热门二", volatileObservedText = false),
        )
        assertEquals(ElementResolveResult.Unique(0), ElementTargetResolver.resolve(targetSpec, listOf(candidate)))
        assertTrue(
            ElementTargetResolver.resolve(
                targetSpec.copy(volatileObservedText = false), listOf(candidate),
            ) is ElementResolveResult.NotFound,
        )
        assertTrue(ApprovedTargetPolicy.allows(candidate, listOf(targetSpec)))
        assertFalse(ApprovedTargetPolicy.allows(candidate, listOf(targetSpec.copy(volatileObservedText = false))))
    }

    @Test
    fun browserSearchEntryAndPairedSearchFieldResolveDeterministically() {
        val fakeSearch = element(
            0, className = "EditText", description = "热门词", bounds = Rect(48, 243, 792, 363),
            clickable = true, editable = false, labelHint = "搜索", packageName = "com.huawei.browser",
        )
        val searchContainer = element(
            1, className = "LinearLayout", viewId = "com.huawei.browser:id/homepage_search_bar",
            bounds = Rect(48, 219, 804, 387), clickable = true, packageName = "com.huawei.browser",
        )
        assertEquals(
            fakeSearch,
            PlannedTargetResolver.resolveTap(listOf(fakeSearch, searchContainer), "搜索", "input"),
        )

        val urlBar = element(
            2, className = "EditText", viewId = "com.huawei.browser:id/url_bar",
            text = "热门词", hint = "热门词", bounds = Rect(204, 159, 717, 224),
            clickable = true, editable = true, packageName = "com.huawei.browser",
        )
        val searchButton = element(
            3, className = "Button", description = "搜索", labelHint = "搜索",
            bounds = Rect(852, 144, 1020, 240), clickable = true, packageName = "com.huawei.browser",
        )
        assertEquals(
            urlBar,
            PlannedTargetResolver.resolveEditable(listOf(urlBar, searchButton), "搜索", "input"),
        )
        assertNull(PlannedTargetResolver.resolveEditable(listOf(urlBar), "搜索", "input"))
        val secondEditable = element(
            4, className = "EditText", viewId = "com.huawei.browser:id/other_input",
            bounds = Rect(0, 0, 100, 60), editable = true, packageName = "com.huawei.browser",
        )
        assertNull(
            PlannedTargetResolver.resolveEditable(
                listOf(urlBar, secondEditable, searchButton), "搜索", "input",
            ),
        )
        // After typing, the submit button (not the URL bar) is the unique clickable "搜索" target.
        val typedUrlBar = urlBar.copy(text = "示例游戏")
        assertEquals(
            searchButton,
            PlannedTargetResolver.resolveTap(listOf(typedUrlBar, searchButton), "搜索", "button"),
        )
        assertNotNull(PlannedTargetResolver.resolveTap(listOf(fakeSearch), "搜索", "button"))
    }
}
