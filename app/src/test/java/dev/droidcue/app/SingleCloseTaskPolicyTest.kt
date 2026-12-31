package dev.droidcue.app

import dev.droidcue.app.agent.CanvasVisualChange
import dev.droidcue.app.agent.SingleCloseTaskPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleCloseTaskPolicyTest {
    @Test
    fun recognizesClickStyleSingleCloseInstructions() {
        listOf(
            "点击关闭",
            "点关闭",
            "点关闭按钮",
            "点击关闭按钮",
            "点击关闭一下",
            "点一下关闭",
            "点击一下关闭",
            "点掉关闭",
            "按下关闭",
            "按一下关闭",
            "点击关闭当前弹窗",
            "点击关掉这个弹窗",
            "点击右上角的叉",
            "点右上角",
            "点击右上角X",
            "点击X",
            "点击叉号",
            "点击弹窗右上角的叉",
            "点弹窗右上角的叉",
            "点击弹窗右上角",
            "点X按钮",
            "点击X图标",
            "请点击关闭",
            "点击关闭按钮。",
        ).forEach { instruction ->
            assertTrue(
                "expected click-style single close: $instruction",
                SingleCloseTaskPolicy.isSingleCloseInstruction(instruction),
            )
        }
    }

    @Test
    fun recognizesGenericSingleCloseInstructions() {
        listOf(
            "关闭",
            "关掉",
            "关闭弹窗",
            "关掉弹窗",
            "关闭当前弹窗",
            "关闭这个弹窗",
            "关闭屏幕上的弹窗",
            "关闭当前屏幕上的弹窗吧",
            "关一下广告弹窗",
            "退出",
            "close",
            "close the popup",
            "dismiss current dialog",
        ).forEach { instruction ->
            assertTrue("expected single close: $instruction", SingleCloseTaskPolicy.isSingleCloseInstruction(instruction))
        }
    }

    @Test
    fun completionRequiresVerifiedCloseTargetAndConfirmedChange() {
        assertTrue(
            "sparse/HUD canvas completes on confirmed visual CHANGED even when the tree is unchanged",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                canvasPage = true,
                canvasVisualChange = CanvasVisualChange.CHANGED,
                closeTargetVerified = true,
            ),
        )
        assertFalse(
            "unchanged canvas must not complete",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                canvasPage = true,
                canvasVisualChange = CanvasVisualChange.NOT_CHANGED,
                closeTargetVerified = true,
            ),
        )
        assertFalse(
            "animated canvas must not complete as a successful close",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                canvasPage = true,
                canvasVisualChange = CanvasVisualChange.ANIMATED_AMBIGUOUS,
                closeTargetVerified = true,
            ),
        )
        assertFalse(
            "coordinate tap without close-target evidence must not claim 已关闭",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                canvasPage = true,
                canvasVisualChange = CanvasVisualChange.CHANGED,
                closeTargetVerified = false,
            ),
        )
        assertFalse(
            "back key must not auto-complete as verified close",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = true,
                canvasPage = false,
                closeTargetVerified = true,
                backKey = true,
            ),
        )
        assertFalse(
            "semantic page without tree change must not complete",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                canvasPage = false,
                closeTargetVerified = true,
            ),
        )
        assertTrue(
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = true,
                canvasPage = false,
                closeTargetVerified = true,
            ),
        )
        assertFalse(
            "semantic page must not use a visual change as its close signal",
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = false,
                screenChanged = false,
                canvasPage = false,
                canvasVisualChange = CanvasVisualChange.CHANGED,
                closeTargetVerified = true,
            ),
        )
        assertFalse(
            SingleCloseTaskPolicy.shouldCompleteAfterCloseAction(
                actionSucceeded = true,
                readbackMissing = true,
                screenChanged = true,
                canvasPage = false,
                closeTargetVerified = true,
            ),
        )
    }

    @Test
    fun samePageContextRejectsAppWindowOrStructureJumps() {
        assertTrue(
            SingleCloseTaskPolicy.samePageContext(
                beforePackage = "com.example.game",
                afterPackage = "com.example.game",
                beforeWindowIdentity = "id=1|title=Game|class=MainActivity",
                afterWindowIdentity = "id=1|title=Game|class=MainActivity",
                sameBasePage = true,
            ),
        )
        assertFalse(
            "app/package jump is not a popup close",
            SingleCloseTaskPolicy.samePageContext(
                "com.example.game", "com.example.ad", "win-1", "win-1", true,
            ),
        )
        assertFalse(
            "window switch is a page jump",
            SingleCloseTaskPolicy.samePageContext(
                "com.example.game", "com.example.game", "win-1", "win-2", true,
            ),
        )
        assertFalse(
            "different base page structure is a page jump",
            SingleCloseTaskPolicy.samePageContext(
                "com.example.game", "com.example.game", "win-1", "win-1", false,
            ),
        )
    }

    @Test
    fun closeTargetEvidenceRejectsAdsSettingsAndPlainCoordinates() {
        listOf(
            "关闭",
            "关掉",
            "×",
            "✕",
            "❌",
            "X",
            "叉",
            "叉号",
            "关闭按钮",
            "关闭图标",
            "关闭弹窗",
            "关闭广告",
            "点击「关闭」",
            "点击坐标 (800,100)「关闭」",
            "关闭右上角的叉",
            "右上角的叉",
        ).forEach { evidence ->
            assertTrue("expected close evidence: $evidence", SingleCloseTaskPolicy.isCloseTargetEvidence(actionSummary = evidence))
        }
        listOf(
            "广告",
            "跳过",
            "立即下载",
            "关闭蓝牙",
            "关闭自动更新",
            "点击坐标 (800,100)",
            "点击「广告」",
            "点击「跳过」",
            "点击「设置」",
            "×2",
            "2×",
            "3×5",
            "×2 倍速",
            "交叉",
            "叉烧",
            "",
        ).forEach { evidence ->
            assertFalse("must not count as close evidence: $evidence", SingleCloseTaskPolicy.isCloseTargetEvidence(actionSummary = evidence))
        }
        listOf("×2", "2×", "3×5", "交叉", "叉烧", "关闭蓝牙", "关闭自动更新").forEach { text ->
            assertFalse(
                "element text must not count as close evidence: $text",
                SingleCloseTaskPolicy.isCloseTargetEvidence(elementText = text, targetText = text),
            )
        }
        assertTrue(
            SingleCloseTaskPolicy.isCloseTargetEvidence(elementText = "×"),
        )
        assertTrue(
            SingleCloseTaskPolicy.isCloseTargetEvidence(elementText = "close"),
        )
        assertFalse(
            SingleCloseTaskPolicy.isCloseTargetEvidence(elementText = "关闭蓝牙"),
        )
    }

    @Test
    fun rejectsSpecificTargetsAndMultiCloseInstructions() {
        listOf(
            "关闭所有弹窗",
            "关闭全部弹窗",
            "把所有弹窗都关闭",
            "关闭弹窗和设置",
            "关闭弹窗然后打开相机",
            "关闭蓝牙",
            "关闭设置",
            "关闭微信",
            "关闭悬浮窗",
            "关闭右上角的叉",
            "关闭弹窗并截图",
            "close all popups",
            "close popup then open settings",
            "关闭2个弹窗",
            "点击关闭蓝牙",
            "点击关闭声音",
            "点关闭设置",
            "点击关闭弹窗和设置",
            "点击关闭所有弹窗",
            "先关闭弹窗再打开设置",
            "点击关闭然后返回",
        ).forEach { instruction ->
            assertFalse("must not auto-complete as single close: $instruction", SingleCloseTaskPolicy.isSingleCloseInstruction(instruction))
        }
    }
}
