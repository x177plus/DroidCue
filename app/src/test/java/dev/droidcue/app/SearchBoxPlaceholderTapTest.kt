package dev.droidcue.app

import android.graphics.Rect
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.agent.effectiveTargetForScreenElement
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.realtime.LiveBounds
import dev.droidcue.app.realtime.LiveScreenSnapshot
import dev.droidcue.app.realtime.LiveToolPolicy
import dev.droidcue.app.realtime.RealtimeToolElement
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.SafetyGate
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tapping a search box inside a clickable wrapper used to require confirmation because the
 * inner EditText carried a placeholder hint ("搜索或输入网址") while the wrapper only carried the
 * visible text. Placeholder/hint differences are not semantic conflicts; real semantic conflicts
 * and risk words in hints must still fail closed.
 */
@RunWith(RobolectricTestRunner::class)
class SearchBoxPlaceholderTapTest {
    private fun treeElement(
        id: Int,
        text: String = "",
        description: String = "",
        hint: String = "",
        bounds: Rect = Rect(0, 0, 100, 100),
        clickable: Boolean = true,
        editable: Boolean = true,
        className: String = if (editable) "EditText" else "View",
        labelHint: String = "",
        viewId: String = "",
        packageName: String = "com.huawei.browser",
    ) = ScreenElement(
        id = id,
        text = text,
        description = description,
        hint = hint,
        viewId = viewId,
        className = className,
        bounds = bounds,
        clickable = clickable,
        longClickable = false,
        scrollable = false,
        editable = editable,
        checkable = false,
        checked = false,
        enabled = true,
        packageName = packageName,
        labelHint = labelHint,
    )

    @Test
    fun screenElementSemanticLabelIgnoresPlaceholderHintButRiskLabelKeepsIt() {
        val urlBar = treeElement(
            id = 23,
            text = "示例游戏",
            hint = "搜索或输入网址",
            bounds = Rect(156, 159, 717, 224),
            viewId = "com.huawei.browser:id/url_bar",
        )
        assertEquals("示例游戏", urlBar.semanticLabel)
        assertTrue(urlBar.riskLabel.contains("搜索或输入网址"))

        // Synthetic alias (e.g. fake search entry "搜索") is a stable semantic name.
        val fakeSearch = treeElement(
            id = 4,
            text = "创业板指收涨0.23%",
            clickable = true,
            editable = false,
            labelHint = "搜索",
        )
        assertEquals("搜索", fakeSearch.semanticLabel)
    }

    @Test
    fun browserUrlBarWithPlaceholderHintDoesNotForceConfirmation() {
        val wrapper = treeElement(
            id = 22,
            text = "示例游戏",
            bounds = Rect(156, 132, 717, 252),
        )
        val urlBar = treeElement(
            id = 23,
            text = "示例游戏",
            hint = "搜索或输入网址",
            bounds = Rect(156, 159, 717, 224),
            viewId = "com.huawei.browser:id/url_bar",
        )
        val effective = effectiveTargetForScreenElement(
            elements = listOf(wrapper, urlBar),
            target = urlBar,
            longPress = false,
            toggle = false,
            screenWidth = 1080,
            screenHeight = 2388,
            includeGesture = true,
        )
        assertNotNull(effective)
        assertFalse(effective!!.forceConfirm)
        assertTrue(effective.label.contains("示例游戏"))
        // Full risk text still carries the hint for SafetyGate risk-word scanning.
        assertTrue(effective.label.contains("搜索或输入网址"))
        assertEquals(setOf(22, 23), effective.candidateIds.toSet())
        // Approval identity still binds every field, including the hint.
        assertTrue(effective.identity.contains("搜索或输入网址"))
    }

    @Test
    fun genuineSemanticConflictAcrossChainStillForcesConfirmation() {
        val deleteWrapper = treeElement(
            id = 30,
            text = "确定",
            description = "删除",
            bounds = Rect(0, 0, 400, 200),
        )
        val confirmInner = treeElement(
            id = 31,
            text = "确定",
            bounds = Rect(40, 40, 200, 160),
        )
        val risky = effectiveTargetForScreenElement(
            elements = listOf(deleteWrapper, confirmInner),
            target = confirmInner,
            longPress = false,
            toggle = false,
            screenWidth = 1080,
            screenHeight = 2388,
            includeGesture = true,
        )!!
        assertTrue(risky.forceConfirm)
        assertTrue(risky.forceReason.orEmpty().contains("多个语义不同"))
        assertTrue(risky.label.contains("删除"))

        val cancelWrapper = treeElement(
            id = 40,
            text = "取消",
            bounds = Rect(0, 0, 400, 200),
        )
        val okInner = treeElement(
            id = 41,
            text = "确定",
            bounds = Rect(40, 40, 200, 160),
        )
        val conflict = effectiveTargetForScreenElement(
            elements = listOf(cancelWrapper, okInner),
            target = okInner,
            longPress = false,
            toggle = false,
            screenWidth = 1080,
            screenHeight = 2388,
            includeGesture = true,
        )!!
        assertTrue(conflict.forceConfirm)
    }

    @Test
    fun riskWordInPlaceholderHintStillReachesSafetyGate() {
        val wrapper = treeElement(
            id = 50,
            text = "确认",
            bounds = Rect(0, 0, 400, 200),
        )
        val inner = treeElement(
            id = 51,
            text = "确认",
            hint = "删除后无法恢复",
            bounds = Rect(40, 40, 360, 160),
        )
        val effective = effectiveTargetForScreenElement(
            elements = listOf(wrapper, inner),
            target = inner,
            longPress = false,
            toggle = false,
            screenWidth = 1080,
            screenHeight = 2388,
            includeGesture = true,
        )!!
        assertFalse(effective.forceConfirm)
        assertTrue(effective.label.contains("删除后无法恢复"))
        val riskText = RiskTextPolicy.target(
            false,
            inner.text,
            inner.description,
            inner.hint,
            inner.labelHint,
            effective.label,
        )
        val assessment = SafetyGate().assess(
            actionSummary = "点击「确认」",
            targetText = riskText,
            targetPackage = "com.huawei.browser",
            settings = AppSettings(),
        )
        assertEquals(RiskLevel.DELETE, assessment.level)
        assertTrue(assessment.mustConfirm)
    }

    @Test
    fun livePolicyMatchesAgentAndDoesNotConfirmPlaceholderOnlyDifference() {
        val wrapper = RealtimeToolElement(
            id = 22,
            label = "示例游戏",
            editable = true,
            source = "tree",
            bounds = LiveBounds(156, 132, 717, 252),
            clickable = true,
            className = "EditText",
            text = "示例游戏",
        )
        val urlBar = RealtimeToolElement(
            id = 23,
            label = "示例游戏",
            editable = true,
            source = "tree",
            bounds = LiveBounds(156, 159, 717, 224),
            clickable = true,
            className = "EditText",
            text = "示例游戏",
            hint = "搜索或输入网址",
        )
        val snapshot = LiveScreenSnapshot(
            snapshotId = "A1",
            packageName = "com.huawei.browser",
            fingerprint = "fp1",
            hasSensitiveField = false,
            secureBlocked = false,
            summary = "[界面快照] snapshot_id=A1",
            elements = listOf(wrapper, urlBar),
            width = 1080,
            height = 2388,
            riskElements = listOf(wrapper, urlBar),
            secureProbed = true,
        )
        val desc = LiveToolPolicy.describe(
            "tap",
            buildJsonObject {
                put("snapshotId", "A1")
                put("elementId", 23)
            },
            urlBar,
            snapshot,
            "com.huawei.browser",
        )
        assertFalse(desc.forceConfirm)
        assertTrue(desc.riskText.contains("搜索或输入网址"))
    }

    @Test
    fun equalBoundsOverlappingControlsCompareSemanticNames() {
        val withHint = RiskTarget(
            id = 1, label = "示例游戏 搜索或输入网址", left = 0, top = 0, right = 100, bottom = 100,
            clickable = true, semanticLabel = "示例游戏",
        )
        val withoutHint = RiskTarget(
            id = 2, label = "示例游戏", left = 0, top = 0, right = 100, bottom = 100,
            clickable = true, semanticLabel = "示例游戏",
        )
        val sameSemantic = ActionRiskPolicy.classifyTap(listOf(withHint, withoutHint), 50.0, 50.0, 100, 100)
        assertFalse(sameSemantic.forceConfirm)

        val cancel = RiskTarget(
            id = 3, label = "取消", left = 0, top = 0, right = 100, bottom = 100,
            clickable = true, semanticLabel = "取消",
        )
        val different = ActionRiskPolicy.classifyTap(listOf(withHint, cancel), 50.0, 50.0, 100, 100)
        assertTrue(different.forceConfirm)
    }
}
