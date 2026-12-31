package dev.droidcue.app

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.SingleCloseTaskPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClosePopupVisualPolicyTest {
    private fun el(
        id: Int,
        text: String = "",
        desc: String = "",
        enabled: Boolean = true,
        source: String = "tree",
    ) = ScreenElement(
        id = id, text = text, description = desc, hint = "", viewId = "", className = "android.widget.ImageButton",
        bounds = null, clickable = true, longClickable = false, scrollable = false, editable = false,
        checkable = false, checked = false, enabled = enabled, packageName = "com.example", source = source,
    )

    @Test
    fun closePopupAndCloseIconInstructionsUseTreeOrDirectVisualPath() {
        val popupNouns = listOf(
            "关闭弹窗", "关闭当前弹窗", "关掉这个弹窗", "关闭窗口", "关闭广告",
            "关闭按钮", "关掉", "关闭当前屏幕上的弹窗", "close popup", "close",
        )
        popupNouns.forEach { instruction ->
            val cmd = FastCommands.match(instruction)
            assertNotNull("expected close TAP_TEXT for $instruction", cmd)
            assertEquals("expected TAP_TEXT for $instruction", FastCommandKind.TAP_TEXT, cmd?.kind)
            assertEquals("expected close target for $instruction", "关闭", cmd?.targetText)
            assertTrue("expected close visual path for $instruction", FastCommands.looksLikeCloseIconInstruction(instruction))
            assertTrue("expected close target marker for $instruction", FastCommands.isCloseIconTarget(cmd!!.targetText))
        }
        listOf("点关闭", "点击关闭", "点关闭按钮").forEach { instruction ->
            val cmd = FastCommands.match(instruction)
            assertEquals(FastCommandKind.TAP_TEXT, cmd?.kind)
            assertEquals("关闭", cmd?.targetText)
            assertTrue(FastCommands.looksLikeCloseIconInstruction(instruction))
            assertTrue(FastCommands.isCloseIconTarget(cmd!!.targetText))
        }
        val positional = FastCommands.match("点右上角关闭")
        assertEquals(FastCommandKind.TAP_TEXT, positional?.kind)
        assertEquals("右上角关闭", positional?.targetText)
        assertTrue(FastCommands.looksVisualTarget(positional!!.targetText))
        assertTrue(FastCommands.isCloseIconTarget(positional.targetText))
        assertTrue(FastCommands.looksLikeCloseIconInstruction("点右上角关闭"))

        // Positional close instructions keep the existing looksVisualTapOnly direct-vision path.
        assertNull(FastCommands.match("关闭右上角的叉"))
        assertTrue(FastCommands.looksVisualTapOnly("关闭右上角的叉"))
        assertTrue(FastCommands.looksLikeCloseIconInstruction("关闭右上角的叉"))
        assertTrue(FastCommands.match("点击右上角的叉")?.targetText == "右上角的叉")
        assertTrue(FastCommands.looksLikeCloseIconInstruction("点击右上角的叉"))
    }

    @Test
    fun settingsOffInstructionsStayOnToggleOrTextPath() {
        listOf(
            "关闭蓝牙", "关闭WiFi", "关闭声音", "关闭亮度", "关闭数据", "关闭省电",
            "关闭省电模式", "关闭定位", "关闭通知栏", "关闭飞行模式", "关闭颜色反转",
        ).forEach { instruction ->
            assertFalse("must not be a close-icon visual target: $instruction",
                FastCommands.looksLikeCloseIconInstruction(instruction))
            val cmd = FastCommands.match(instruction)
            assertEquals("expected SET_TOGGLE for $instruction", FastCommandKind.SET_TOGGLE, cmd?.kind)
            assertEquals(false, cmd?.desiredChecked)
            assertFalse("target must not classify as close icon: $instruction",
                FastCommands.isCloseIconTarget(cmd?.targetText.orEmpty()))
        }
        // Multi-close / compound close instructions are never treated as a single close icon.
        listOf("关闭所有弹窗", "关闭全部弹窗", "关闭弹窗和设置", "关闭弹窗然后打开相机").forEach { instruction ->
            assertFalse(instruction, FastCommands.looksLikeCloseIconInstruction(instruction))
        }
    }

    @Test
    fun cancelAndLiteralTapTargetsRemainUnchanged() {
        val cancel = FastCommands.match("取消")
        assertEquals(FastCommandKind.TAP_TEXT, cancel?.kind)
        assertEquals("取消", cancel?.targetText)
        assertFalse(FastCommands.looksLikeCloseIconInstruction("取消"))
        assertFalse(FastCommands.isCloseIconTarget("取消"))

        val confirm = FastCommands.match("点击确定")
        assertEquals(FastCommandKind.TAP_TEXT, confirm?.kind)
        assertEquals("确定", confirm?.targetText)
        assertFalse(FastCommands.looksLikeCloseIconInstruction("点击确定"))
        assertFalse(FastCommands.isCloseIconTarget("确定"))

        val send = FastCommands.match("点击发送")
        assertEquals(FastCommandKind.TAP_TEXT, send?.kind)
        assertEquals("发送", send?.targetText)
        assertFalse(FastCommands.looksLikeCloseIconInstruction("点击发送"))
    }

    @Test
    fun treeLookupFindsReadableCloseLabelsBeforeFallingBackToVision() {
        listOf(
            el(1, text = "关闭"),
            el(2, desc = "close"),
            el(3, text = "×"),
            el(4, text = "X"),
            el(5, desc = "叉"),
            el(6, text = "关闭按钮"),
        ).forEach { closeElement ->
            assertEquals(
                "close tree lookup should find ${closeElement.text.ifBlank { closeElement.description }}",
                closeElement.id,
                FastCommands.resolveTapTarget(listOf(closeElement), "关闭")?.id,
            )
            assertEquals(
                closeElement.id,
                FastCommands.resolveCloseIconTarget(listOf(closeElement), "关闭")?.id,
            )
        }
        // Tree elements win over OCR elements; disabled close controls are ignored.
        val tree = el(10, text = "关闭")
        val ocr = el(11, text = "关闭", source = "ocr")
        assertEquals(10, FastCommands.resolveTapTarget(listOf(ocr, tree), "关闭")?.id)
        assertNull(FastCommands.resolveTapTarget(listOf(el(12, text = "关闭", enabled = false)), "关闭"))
        // Settings target names never use the close-icon alias lookup.
        val closeIcon = el(20, text = "×")
        assertNull(FastCommands.resolveTapTarget(listOf(closeIcon), "蓝牙"))
        assertEquals(
            20,
            FastCommands.resolveTapTarget(listOf(el(21, text = "蓝牙"), closeIcon), "关闭")?.id,
        )
        // A unique settings row containing "关闭" must not be mistaken for a close icon.
        assertNull(
            "关闭蓝牙 must not match close-icon lookup",
            FastCommands.resolveCloseIconTarget(listOf(el(30, text = "关闭蓝牙")), "关闭"),
        )
        assertNull(
            "关闭自动更新 must not match close-icon lookup",
            FastCommands.resolveCloseIconTarget(listOf(el(31, text = "关闭自动更新")), "关闭"),
        )
        assertNull(
            "关闭蓝牙 must not match close target when tree is otherwise empty",
            FastCommands.resolveTapTarget(listOf(el(32, text = "关闭蓝牙")), "关闭"),
        )
        assertEquals(
            33,
            FastCommands.resolveCloseIconTarget(
                listOf(el(33, text = "关闭"), el(34, text = "关闭蓝牙")),
                "关闭",
            )?.id,
        )
    }

    @Test
    fun closeTreeLookupRejectsMultipliersEquationsAndNonCloseChaWords() {
        listOf(
            "×2", "2×", "3×5", "×2 倍速", "交叉", "叉烧", "关闭蓝牙", "关闭自动更新",
        ).forEach { label ->
            assertNull(
                "must not match close icon in tree: $label",
                FastCommands.resolveCloseIconTarget(listOf(el(50, text = label)), "关闭"),
            )
            assertFalse(
                "must not count as close evidence: $label",
                SingleCloseTaskPolicy.isCloseTargetEvidence(elementText = label, targetText = label),
            )
        }
        listOf(
            "关闭", "×", "✕", "❌", "X", "叉", "叉号", "关闭按钮", "关闭图标",
            "关闭弹窗", "关掉", "close", "关闭广告", "右上角的叉",
        ).forEach { label ->
            assertEquals(
                "expected strict close lookup for $label",
                60,
                FastCommands.resolveCloseIconTarget(listOf(el(60, text = label)), "关闭")?.id,
            )
        }
        // A unique fallback still ignores a multiplier when a real close control exists.
        assertEquals(
            61,
            FastCommands.resolveCloseIconTarget(
                listOf(el(62, text = "×2"), el(61, text = "×")),
                "关闭",
            )?.id,
        )
    }

    @Test
    fun closePageFallsBackToVisualLoopAndSymbolInstructionsStayNormalTasks() {
        // "关闭页面" must not become a single close-icon tap or a SET_TOGGLE named 页面.
        assertNull(FastCommands.match("关闭页面"))
        assertNull(FastCommands.matchPlan("关闭页面"))
        assertFalse(FastCommands.looksLikeCloseIconInstruction("关闭页面"))
        assertFalse(FastCommands.isCloseIconTarget("关闭页面"))
        assertEquals(FastCommandKind.TAP_TEXT, FastCommands.match("关闭弹窗")?.kind)

        // Ordinary tasks that merely contain a symbol are not forced through single close vision.
        listOf(
            "把第三题的×改成√",
            "点击等式中的×",
            "把❌改成✅",
        ).forEach { instruction ->
            assertFalse("must not be a single close target: $instruction", FastCommands.isCloseIconTarget(instruction))
            assertFalse("must not be a close-icon instruction: $instruction", FastCommands.looksLikeCloseIconInstruction(instruction))
        }
        assertTrue(FastCommands.isCloseIconTarget("×"))
        assertTrue(FastCommands.isCloseIconTarget("点击右上角的叉"))
        assertTrue(FastCommands.isCloseIconTarget("红叉"))
        assertFalse(FastCommands.isCloseIconTarget("广告"))
        assertFalse(FastCommands.isCloseIconTarget("弹窗"))
    }
}
