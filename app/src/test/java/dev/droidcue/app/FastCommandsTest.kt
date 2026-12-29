package dev.droidcue.app

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastCommandsTest {
    private fun el(
        id: Int,
        text: String,
        desc: String = "",
        clickable: Boolean = false,
        enabled: Boolean = true,
        source: String = "tree",
        checkable: Boolean = false,
        checked: Boolean = false,
        labelHint: String = "",
    ) = ScreenElement(
        id = id, text = text, description = desc, hint = "", viewId = "", className = "android.widget.TextView",
        bounds = null, clickable = clickable, longClickable = false, scrollable = false, editable = false,
        checkable = checkable, checked = checked, enabled = enabled, packageName = "com.example", source = source,
        labelHint = labelHint,
    )

    @Test
    fun homeBackNotificationsAndRecentsMatchExactly() {
        assertEquals("home", FastCommands.match("返回桌面")?.key)
        assertEquals("home", FastCommands.match("返回手机桌面")?.key)
        assertEquals("home", FastCommands.match("请帮我回到手机主屏。")?.key)
        assertEquals("home", FastCommands.match("退回桌面")?.key)
        assertEquals(FastCommandKind.PRESS_KEY, FastCommands.match("回到主屏幕。")?.kind)
        assertEquals("back", FastCommands.match("返回上一页")?.key)
        assertEquals("notifications", FastCommands.match("下拉通知栏")?.key)
        assertEquals("recents", FastCommands.match("打开最近任务")?.key)
    }

    @Test
    fun onePageSwipesMatchAllDirections() {
        val right = FastCommands.match("右滑一页")
        assertEquals(FastCommandKind.SWIPE, right?.kind)
        assertEquals(180.0, right?.x1 ?: 0.0, 0.001)
        assertEquals(840.0, right?.x2 ?: 0.0, 0.001)
        assertEquals(160.0, FastCommands.match("向左滑一页")?.x2 ?: 0.0, 0.001)
        assertEquals(500.0, FastCommands.match("往右翻一页")?.y2 ?: 0.0, 0.001)
        assertEquals(240.0, FastCommands.match("上滑一页")?.y2 ?: 0.0, 0.001)
        assertEquals(760.0, FastCommands.match("下滑一屏")?.y2 ?: 0.0, 0.001)
    }

    @Test
    fun openAppLabelMatchesAndPreservesCase() {
        val cmd = FastCommands.match("打开 OrbDrop。")
        assertEquals(FastCommandKind.OPEN_APP_LABEL, cmd?.kind)
        assertEquals("OrbDrop", cmd?.appLabel)
        assertEquals("打开设置", FastCommands.match("打开设置")?.label)
    }

    @Test
    fun parsesExplicitSwitchCommands() {
        val off = FastCommands.match("关闭颜色反转")
        assertEquals(FastCommandKind.SET_TOGGLE, off?.kind)
        assertEquals("颜色反转", off?.targetText)
        assertEquals(false, off?.desiredChecked)
        assertEquals(false, FastCommands.match("关一下颜色反转")?.desiredChecked)
        assertEquals(true, FastCommands.match("开启蓝牙")?.desiredChecked)
        val openSwitch = FastCommands.match("打开 WLAN 开关")
        assertEquals(FastCommandKind.SET_TOGGLE, openSwitch?.kind)
        assertEquals("WLAN", openSwitch?.targetText)
        assertEquals(true, openSwitch?.desiredChecked)
        assertEquals(true, FastCommands.match("把颜色反转打开")?.desiredChecked)
        assertEquals(false, FastCommands.match("把颜色反转关闭")?.desiredChecked)
        val toggle = FastCommands.match("切换颜色反转")
        assertEquals(FastCommandKind.SET_TOGGLE, toggle?.kind)
        assertNull(toggle?.desiredChecked)
        // Plain "打开 X" parses as open-app; runtime only launches when X is installed, otherwise toggles.
        assertEquals(FastCommandKind.OPEN_APP_LABEL, FastCommands.match("打开颜色反转")?.kind)
        // Positional/appearance targets stay on the visual path.
        assertNull(FastCommands.match("切换第二个标签"))
        assertNull(FastCommands.match("关闭右上角的叉"))
    }

    @Test
    fun weatherQueriesOpenBuiltinWeatherThenHandBackToModel() {
        val weather = FastCommands.match("今天天气怎么样？")
        assertEquals(FastCommandKind.OPEN_APP_LABEL, weather?.kind)
        assertEquals("天气", weather?.appLabel)
        assertTrue(weather?.continueToModel == true)
        assertTrue(FastCommands.match("查一下天气")?.continueToModel == true)
        assertTrue(FastCommands.match("查下明天天气")?.continueToModel == true)
        assertTrue(FastCommands.match("明天会下雨吗")?.continueToModel == true)
        assertTrue(FastCommands.match("现在多少度")?.continueToModel == true)
        // Plain "打开天气" stays a complete launch command.
        assertEquals(false, FastCommands.match("打开天气")?.continueToModel)
        assertNull(FastCommands.match("天气很好"))
    }

    @Test
    fun overlayCollapseAndExpandAreLocalCommands() {
        val collapsePhrases = listOf(
            "把本应用的悬浮窗上滑收起",
            "悬浮窗上滑",
            "把悬浮窗划到屏幕边缘里",
            "把悬浮窗移到屏幕顶部边缘",
            "把悬浮窗缩到顶部",
            "收起悬浮窗",
            "把悬浮窗收起来",
            "把悬浮窗贴到屏幕边缘",
            "把悬浮窗隐藏到边上",
            "把这个项目的悬浮窗靠边",
            "把悬浮窗收起到屏幕上边缘",
            "帮我把 DroidCue 那个悬浮窗贴到屏幕上面去",
        )
        collapsePhrases.forEach { phrase ->
            val cmd = FastCommands.match(phrase)
            assertEquals("expected collapse: $phrase", FastCommandKind.COLLAPSE_OVERLAY, cmd?.kind)
            assertTrue(FastCommands.isOverlayControlInstruction(phrase))
            assertEquals(false, FastCommands.looksVisualTapOnly(phrase))
        }
        val expandPhrases = listOf(
            "展开悬浮窗",
            "把悬浮窗展开",
            "把悬浮窗拉出来",
            "恢复悬浮窗",
            "把悬浮窗从边缘拉下来",
        )
        expandPhrases.forEach { phrase ->
            assertEquals("expected expand: $phrase", FastCommandKind.EXPAND_OVERLAY, FastCommands.match(phrase)?.kind)
            assertTrue(FastCommands.isOverlayControlInstruction(phrase))
        }
        // Other apps' floating windows and unrelated reads are not hijacked as DroidCue's overlay.
        assertNull(FastCommands.match("把微信悬浮窗收起"))
        assertNull(FastCommands.match("把悬浮窗里的文字读出来"))
        assertNull(FastCommands.match("把悬浮窗移到左边"))
        assertNull(FastCommands.match("天气很好"))
    }

    @Test
    fun complexInstructionsFallBackToModel() {
        assertNull(FastCommands.match("打开设置，把屏幕亮度调到最高"))
        assertNull(FastCommands.match("给 D1159 发消息：你好"))
        assertNull(FastCommands.match("右滑一页并截图"))
        assertNull(FastCommands.match(""))
    }

    @Test
    fun compoundPlanSplitsIntoDeterministicSteps() {
        val plan = FastCommands.matchPlan("请帮我打开设置，然后点击「WLAN」按钮，再返回桌面")
        assertEquals(3, plan?.size)
        assertEquals(FastCommandKind.OPEN_APP_LABEL, plan!![0].kind)
        assertEquals("设置", plan[0].appLabel)
        assertEquals(FastCommandKind.TAP_TEXT, plan[1].kind)
        assertEquals("WLAN", plan[1].targetText)
        assertEquals(FastCommandKind.PRESS_KEY, plan[2].kind)
        assertEquals("home", plan[2].key)

        val compact = FastCommands.matchPlan("先打开设置再点击WLAN并返回上一页")
        assertEquals(listOf(FastCommandKind.OPEN_APP_LABEL, FastCommandKind.TAP_TEXT, FastCommandKind.PRESS_KEY), compact?.map { it.kind })
        assertEquals("back", compact?.get(2)?.key)
        assertNull(FastCommands.match("打开设置然后返回桌面"))
        assertNull(FastCommands.matchPlan("打开设置，把屏幕亮度调到最高"))
    }

    @Test
    fun tapAndScrollCommandsMatch() {
        val tap = FastCommands.match("点击发送消息")
        assertEquals(FastCommandKind.TAP_TEXT, tap?.kind)
        assertEquals("发送消息", tap?.targetText)
        assertEquals("WLAN", FastCommands.match("点一下「WLAN」开关")?.targetText)
        assertEquals("down", FastCommands.match("向下滚动一屏")?.direction)
        assertEquals("up", FastCommands.match("往上滚一下")?.direction)
        // Standalone "取消" is a tap target, not a stop command.
        val cancel = FastCommands.match("取消")
        assertEquals(FastCommandKind.TAP_TEXT, cancel?.kind)
        assertEquals("取消", cancel?.targetText)
        assertNull(FastCommands.match("点击"))
        assertNull(FastCommands.match("向下滚动页面"))
    }

    @Test
    fun m2m3QuotedAppCompoundTapAndLiteralTapKeywords() {
        // M2: outer quotes are stripped before app lookup; ambiguity is handled by LaunchAppPolicy.
        assertEquals("测试", FastCommands.match("打开「测试」")?.appLabel)
        assertEquals("设置", FastCommands.match("打开「设置」")?.appLabel)
        // 中文副名与英文品牌名都能被本地语音快捷指令解析为 OPEN_APP_LABEL，再由 LaunchAppPolicy 匹配。
        assertEquals("遨桌", FastCommands.match("打开遨桌")?.appLabel)
        assertEquals(FastCommandKind.OPEN_APP_LABEL, FastCommands.match("打开遨桌")?.kind)
        assertEquals("OrbDrop", FastCommands.match("打开OrbDrop")?.appLabel)
        // M3: click + later fill/input action is compound, never a single literal tap.
        assertNull(FastCommands.match("点击输入框填入‘标准答案是8’"))
        assertNull(FastCommands.matchPlan("点击输入框填入‘标准答案是8’"))
        assertNull(FastCommands.match("点击输入框输入文字"))
        // Bare input-box targets and screen/answer words stay literal single taps.
        assertEquals("输入框", FastCommands.match("点击输入框")?.targetText)
        assertEquals("截图", FastCommands.match("点击截图")?.targetText)
        assertEquals("答案解析", FastCommands.match("点击答案解析")?.targetText)
        assertEquals(FastCommandKind.TAP_TEXT, FastCommands.match("点击截图")?.kind)
        assertEquals(FastCommandKind.TAP_TEXT, FastCommands.match("点击答案解析")?.kind)
    }

    @Test
    fun positionalTargetsMatchLocallyButAreMarkedForAiVisualFallback() {
        // Local fast path still takes the first look; if the tree has no literal match, it hands off to AI.
        val close = FastCommands.match("点击右上角的叉")
        assertEquals(FastCommandKind.TAP_TEXT, close?.kind)
        assertEquals("右上角的叉", close?.targetText)
        assertEquals(1, FastCommands.matchPlan("点击右上角的叉")?.size)
        assertEquals(true, FastCommands.looksVisualTarget(close!!.targetText))
        assertEquals(true, FastCommands.looksVisualTarget(FastCommands.match("点击左上角的返回箭头")!!.targetText))
        assertEquals(true, FastCommands.looksVisualTarget(FastCommands.match("点一下红色的图标")!!.targetText))
        assertEquals(true, FastCommands.looksVisualTarget(FastCommands.match("点击右上角的❌")!!.targetText))
        assertEquals(true, FastCommands.looksVisualTarget(FastCommands.match("点击大叉")!!.targetText))
        assertEquals(true, FastCommands.looksVisualTarget(FastCommands.match("点击右上角X")!!.targetText))
        // Literal text targets stay on the zero-AI path without visual fallback marking.
        val literal = FastCommands.match("点击关闭")
        assertEquals(FastCommandKind.TAP_TEXT, literal?.kind)
        assertEquals(false, FastCommands.looksVisualTarget(literal!!.targetText))
    }

    @Test
    fun singleVisualLookupCommandsSkipTextPlanning() {
        assertEquals(true, FastCommands.looksVisualTapOnly("关闭右上角的叉"))
        assertEquals(true, FastCommands.looksVisualTapOnly("切换第二个标签"))
        assertEquals(true, FastCommands.looksVisualTapOnly("点掉那个红色的图标"))
        // Below-the-fold/multi-step/scroll/typing commands still need planning or other actions.
        assertEquals(false, FastCommands.looksVisualTapOnly("向下滚动到底部"))
        assertEquals(false, FastCommands.looksVisualTapOnly("打开设置然后点击右上角的叉"))
        assertEquals(false, FastCommands.looksVisualTapOnly("打开设置并切换第二个标签"))
        assertEquals(false, FastCommands.looksVisualTapOnly("在右上角输入文字"))
        assertEquals(false, FastCommands.looksVisualTapOnly("给 D1159 发消息：测试"))
    }

    @Test
    fun resolveTargetRequiresUniqueTreeMatchAndPrefersTreeOverOcr() {
        assertEquals(1, FastCommands.resolveTarget(listOf(el(1, "WLAN"), el(2, "蓝牙")), "WLAN")?.id)
        // Duplicate nodes with identical bounds/text describe one logical row and are safe to tap.
        assertEquals(1, FastCommands.resolveTarget(listOf(el(1, "WLAN"), el(2, "WLAN")), "WLAN")?.id)
        // Same text on two distinct controls is ambiguous -> fall back to AI.
        assertNull(FastCommands.resolveTarget(listOf(el(1, "WLAN"), el(2, "WLAN", desc = "WLAN 开关")), "WLAN"))
        assertEquals(1, FastCommands.resolveTarget(listOf(el(1, "WLAN", clickable = true), el(2, "WLAN")), "WLAN")?.id)
        assertEquals(1, FastCommands.resolveTarget(listOf(el(1, "", desc = "发送消息", clickable = true)), "发送消息")?.id)
        assertNull(FastCommands.resolveTarget(listOf(el(1, "WLAN", enabled = false)), "WLAN"))
        assertEquals(1, FastCommands.resolveTarget(listOf(el(1, "WLAN", source = "tree"), el(2, "WLAN", source = "ocr")), "WLAN")?.id)
        assertEquals(1, FastCommands.resolveTarget(listOf(el(1, "WLAN", source = "ocr")), "WLAN")?.id)
    }

    @Test
    fun resolveTargetPrefersReadableSwitchOverRowAndTitle() {
        val title = el(1, "颜色反转")
        val row = el(2, "", clickable = true, labelHint = "颜色反转")
        val switch = el(3, "", clickable = true, checkable = true, checked = true, labelHint = "颜色反转")
        assertEquals(3, FastCommands.resolveTarget(listOf(title, row, switch), "颜色反转")?.id)

        val pageTitle = el(4, "WLAN")
        val outerSwitch = el(5, "WLAN", checkable = true, checked = true)
        val innerSwitch = el(6, "", clickable = true, checkable = true, checked = true, labelHint = "WLAN")
        assertEquals(6, FastCommands.resolveTarget(listOf(pageTitle, outerSwitch, innerSwitch), "WLAN")?.id)
    }
}
