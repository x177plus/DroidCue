package dev.droidcue.app

import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.TextPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPlannerTest {
    @Test
    fun requiresScreenContentMatchesScreenReadingAndSkipsPlainCommands() {
        listOf(
            "在输入框中输入答案",
            "把答案填到输入框",
            "看看屏幕上的题",
            "算一下图中的答案",
            "画面中有一个数学题，在输入框中输入答案",
            "读一下图片里的内容",
            "这道题选什么",
            "看图填空",
        ).forEach { instruction ->
            assertTrue("should require screen content: $instruction", TextPlanner.requiresScreenContent(instruction))
        }

        listOf(
            "打开设置并开启WLAN",
            "点击WLAN",
            "返回桌面",
            "帮我完成签到任务",
            "把亮度调到最高",
            "给 D1159 发消息：测试",
            "进入 WLAN 页面",
            // L2: quoted literal input and ordinary literal text are not screen references.
            "输入‘标准答案是8’",
            "输入‘内容’",
            "输入\"结果\"",
            "点击设置",
            "测试你好",
            "8",
            "hello",
        ).forEach { instruction ->
            assertFalse("should not require screen content: $instruction", TextPlanner.requiresScreenContent(instruction))
        }

        // L2: possessive screen references with 的 must still skip FastCommands/direct-vision shortcuts.
        listOf(
            "把当前画面的文字填入输入框",
            "把当前屏幕的文字填入输入框",
            "读取屏幕的内容",
            "读取图片的文字",
            "点击输入框填入图中的答案",
        ).forEach { instruction ->
            assertTrue("should require screen content: $instruction", TextPlanner.requiresScreenContent(instruction))
        }
        // M1: screen-reading compound command must route to the full visual loop, while explicit
        // literal taps keep their fast/direct-vision shortcuts.
        assertTrue(TextPlanner.requiresFullVisualLoop("点击输入框填入图中的答案"))
        assertTrue(TextPlanner.requiresFullVisualLoop("把当前画面的文字填入输入框"))
        assertFalse(TextPlanner.requiresFullVisualLoop("点击设置"))
        assertFalse(TextPlanner.requiresFullVisualLoop("点击WLAN"))
        assertFalse(TextPlanner.requiresFullVisualLoop("输入‘标准答案是8’"))
    }

    @Test
    fun m3CompoundQuotedInputRequiresFullVisualLoopWhileLiteralClickKeywordsStayFast() {
        assertFalse(TextPlanner.requiresFullVisualLoop("点击输入框填入‘标准答案是8’"))
        assertTrue(TextPlanner.requiresFullVisualLoop("点击输入框填入图中的答案"))
        listOf("点击设置", "点击WLAN", "点击截图", "点击答案解析").forEach { instruction ->
            assertFalse("literal tap must stay fast: $instruction", TextPlanner.requiresScreenContent(instruction))
            assertEquals(FastCommandKind.TAP_TEXT, FastCommands.match(instruction)?.kind)
        }
        assertTrue(TextPlanner.requiresScreenContent("在输入框输入答案"))
        assertTrue(TextPlanner.requiresScreenContent("把当前画面的文字填入输入框"))
        assertTrue(TextPlanner.requiresScreenContent("点击屏幕上的答案"))
    }

    @Test
    fun browserAliasResolvesUniqueLauncherLabelAndExactLabelsWin() {
        val entries = listOf(
            LaunchAppPolicy.Entry("com.huawei.browser", "浏览器"),
            LaunchAppPolicy.Entry("com.android.settings", "设置"),
        )
        assertEquals(
            LaunchAppPolicy.Match.Unique("com.huawei.browser"),
            LaunchAppPolicy.matchEntries("华为浏览器", entries),
        )
        assertEquals(
            LaunchAppPolicy.Match.Unique("com.huawei.browser"),
            LaunchAppPolicy.matchEntries("系统浏览器", entries),
        )
        assertEquals(
            LaunchAppPolicy.Match.Unique("com.huawei.browser"),
            LaunchAppPolicy.matchEntries("浏览器", entries),
        )
        // A real app named exactly「华为浏览器」always beats the alias.
        val exact = listOf(
            LaunchAppPolicy.Entry("com.huawei.browser", "浏览器"),
            LaunchAppPolicy.Entry("com.vendor.browser", "华为浏览器"),
        )
        assertEquals(
            LaunchAppPolicy.Match.Unique("com.vendor.browser"),
            LaunchAppPolicy.matchEntries("华为浏览器", exact),
        )
        // Aliases never turn an unrelated missing app into a launch target.
        assertEquals(
            LaunchAppPolicy.Match.NotFound,
            LaunchAppPolicy.matchEntries("华为浏览器", listOf(LaunchAppPolicy.Entry("com.android.settings", "设置"))),
        )
    }
}
