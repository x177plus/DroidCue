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
    fun normalizesVerbAndPageSuffixesInTargets() {
        assertEquals("WLAN", PlannedTargetResolver.normalizeTarget("进入 WLAN 页面"))
        assertEquals("发送", PlannedTargetResolver.normalizeTarget("点击「发送按钮」"))
        assertEquals("输入框", PlannedTargetResolver.normalizeTarget("输入框"))
        assertEquals("WLAN", PlannedTargetResolver.normalizeTarget("WLAN 开关"))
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
