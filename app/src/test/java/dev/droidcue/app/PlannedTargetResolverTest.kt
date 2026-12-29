package dev.droidcue.app

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.agent.PlannedTargetResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannedTargetResolverTest {
    private fun element(
        id: Int,
        label: String,
        clickable: Boolean = true,
        editable: Boolean = false,
        source: String = "tree",
        viewId: String = "",
        checkable: Boolean = false,
        checked: Boolean = false,
        labelHint: String = "",
        className: String = if (editable) "EditText" else "Button",
    ): ScreenElement = ScreenElement(
        id = id,
        text = label,
        description = "",
        hint = "",
        viewId = viewId,
        className = className,
        bounds = null,
        clickable = clickable,
        longClickable = false,
        scrollable = false,
        editable = editable,
        checkable = checkable,
        checked = checked,
        enabled = true,
        packageName = "com.example",
        source = source,
        labelHint = labelHint,
    )

    @Test
    fun resolvesUniqueTextAndDeduplicatesIdenticalRows() {
        val parent = element(1, "WLAN")
        val child = element(2, "WLAN", clickable = false)
        val other = element(3, "蓝牙")
        assertEquals(1, PlannedTargetResolver.resolveTap(listOf(parent, child, other), "WLAN", "")?.id)
    }

    @Test
    fun returnsNullForAmbiguousText() {
        val first = element(1, "D1159", viewId = "row_a")
        val second = element(2, "D1159", viewId = "row_b")
        assertNull(PlannedTargetResolver.resolveTap(listOf(first, second), "D1159", "text"))
    }

    @Test
    fun resolvesUniqueEditableForInputRole() {
        val input = element(1, "输入消息…", clickable = false, editable = true)
        val send = element(2, "发送消息")
        val resolved = PlannedTargetResolver.resolveTap(listOf(input, send), "输入框", "input")
        assertEquals(1, resolved?.id)
        assertEquals(1, PlannedTargetResolver.resolveEditable(listOf(input, send), "输入框", "input")?.id)
    }

    @Test
    fun multipleEditablesRequireExplicitTarget() {
        val search = element(1, "搜索", editable = true, viewId = "search_input")
        val name = element(2, "昵称", editable = true, viewId = "name_input")
        assertNull(PlannedTargetResolver.resolveEditable(listOf(search, name), "输入框", "input"))
        assertEquals(1, PlannedTargetResolver.resolveEditable(listOf(search, name), "搜索框", "input")?.id)
    }

    @Test
    fun sendTargetMatchesClickableSendButtonNotMessageText() {
        val bubble = element(1, "发送消息", clickable = false, viewId = "bubble")
        val send = element(2, "发送", clickable = true, viewId = "send_btn")
        assertEquals(2, PlannedTargetResolver.resolveTap(listOf(bubble, send), "发送消息", "button")?.id)
    }

    @Test
    fun sendTargetPrefersSendMessageOverSendModeOption() {
        val mode = element(1, "发送方式", clickable = true, viewId = "send_mode")
        val send = element(2, "发送消息", clickable = true, viewId = "send_msg")
        assertEquals(2, PlannedTargetResolver.resolveTap(listOf(mode, send), "发送", "button")?.id)
        assertNull(PlannedTargetResolver.resolveTap(listOf(mode), "发送", "button"))
    }

    @Test
    fun normalizesVerbAndPageSuffixesInTargets() {
        assertEquals("WLAN", PlannedTargetResolver.normalizeTarget("进入 WLAN 页面"))
        assertEquals("发送", PlannedTargetResolver.normalizeTarget("点击「发送按钮」"))
        assertEquals("输入框", PlannedTargetResolver.normalizeTarget("输入框"))
        val wlan = element(1, "WLAN", clickable = false)
        assertEquals(1, PlannedTargetResolver.resolveTap(listOf(wlan), "进入 WLAN 页面", "button")?.id)
    }

    @Test
    fun ocrElementCanBeResolvedAsTapTarget() {
        val ocr = element(1, "发送", source = "ocr")
        assertEquals(1, PlannedTargetResolver.resolveTap(listOf(ocr), "发送", "button")?.id)
        assertNull(PlannedTargetResolver.resolveEditable(listOf(ocr), "输入框", "input"))
    }

    @Test
    fun resolveToggleMatchesReadableSwitchNotRowOrTitle() {
        val title = element(1, "颜色反转", clickable = false)
        val row = element(2, "", labelHint = "颜色反转")
        val switch = element(
            3, "", clickable = true, checkable = true, checked = true,
            labelHint = "颜色反转", className = "Switch",
        )
        assertEquals(3, PlannedTargetResolver.resolveToggle(listOf(title, row, switch), "颜色反转")?.id)
        assertEquals(3, PlannedTargetResolver.resolveTap(listOf(title, row, switch), "颜色反转", "button")?.id)
        // A non-checkable row without a labeled switch cannot be resolved as a toggle.
        assertNull(PlannedTargetResolver.resolveToggle(listOf(title, row), "颜色反转"))
    }

    @Test
    fun resolveTogglePrefersClickableSwitchWhenOuterSwitchAlsoMatches() {
        val outer = element(1, "WLAN", clickable = false, checkable = true, checked = true, className = "Switch")
        val inner = element(
            2, "", clickable = true, checkable = true, checked = true,
            labelHint = "WLAN", className = "Switch",
        )
        assertEquals(2, PlannedTargetResolver.resolveToggle(listOf(outer, inner), "WLAN")?.id)
        assertEquals("WLAN", PlannedTargetResolver.normalizeTarget("WLAN 开关"))
    }

    @Test
    fun promptLineShowsSwitchNameAndCheckedState() {
        val switch = element(
            7, "", clickable = true, checkable = true, checked = true,
            labelHint = "颜色反转", className = "Switch",
        )
        val line = switch.promptLine()
        assertTrue(line.contains("Switch \"颜色反转\""))
        assertTrue(line.contains("checked=true"))
    }
}
