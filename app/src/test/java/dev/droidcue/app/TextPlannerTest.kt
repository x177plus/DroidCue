package dev.droidcue.app

import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.PlanAction
import dev.droidcue.app.agent.TextPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPlannerTest {
    @Test
    fun parsesCompoundPlanFromCodeFence() {
        val raw = """
            好的，计划如下：
            ```json
            {"needs_vision":false,"reason":"","steps":[
              {"action":"launch_app","app":"OrbDrop"},
              {"action":"tap","target":"D1159","role":"text"},
              {"action":"type","text":"测试你好","target":"输入框","role":"input"},
              {"action":"tap","target":"发送消息","role":"button"}
            ]}
            ```
        """.trimIndent()
        val plan = TextPlanner.parse(raw)
        assertNotNull(plan)
        assertEquals(4, plan!!.steps.size)
        assertEquals(PlanAction.LAUNCH_APP, plan.steps[0].action)
        assertEquals("OrbDrop", plan.steps[0].app)
        assertEquals(PlanAction.TAP, plan.steps[1].action)
        assertEquals("D1159", plan.steps[1].target)
        assertEquals(PlanAction.TYPE, plan.steps[2].action)
        assertEquals("测试你好", plan.steps[2].text)
        assertEquals(PlanAction.TAP, plan.steps[3].action)
        assertEquals("发送消息", plan.steps[3].target)
        assertEquals("button", plan.steps[3].role)
    }

    @Test
    fun parsesNeedsVisionWithoutSteps() {
        val plan = TextPlanner.parse("""{"needs_vision":true,"reason":"需要看屏幕上的图标","steps":[]}""")
        assertNotNull(plan)
        assertTrue(plan!!.needsVision)
        assertTrue(plan.steps.isEmpty())
        assertEquals("需要看屏幕上的图标", plan.reason)
    }

    @Test
    fun rejectsInvalidOrEmptyPlans() {
        assertNull(TextPlanner.parse("not json"))
        assertNull(TextPlanner.parse("""{"steps":[]}"""))
        assertNull(TextPlanner.parse("""{"steps":[{"action":"tap"}]}"""))
        assertNull(TextPlanner.parse("""{"steps":[{"action":"type","text":""}]}"""))
        assertNull(TextPlanner.parse("""{"steps":[{"action":"launch_app"}]}"""))
        assertNull(TextPlanner.parse("""{"steps":[{"action":"press_key","key":"power"}]}"""))
        assertNull(TextPlanner.parse("""{"steps":[{"action":"scroll","direction":"left"}]}"""))
    }

    @Test
    fun normalizesKeysAndDirections() {
        val plan = TextPlanner.parse(
            """{"steps":[
              {"action":"scroll","direction":"下"},
              {"action":"swipe","direction":"左"},
              {"action":"press_key","key":"返回"}
            ]}"""
        )
        assertNotNull(plan)
        assertEquals("down", plan!!.steps[0].direction)
        assertEquals("left", plan.steps[1].direction)
        assertEquals("back", plan.steps[2].key)
        assertFalse(plan.needsVision)
    }

    @Test
    fun limitsPlanLengthAndTextSize() {
        val steps = (1..(TextPlanner.MAX_STEPS + 1)).joinToString(",") { """{"action":"tap","target":"项目$it"}""" }
        assertNull(TextPlanner.parse("""{"steps":[$steps]}"""))

        val longText = "你".repeat(3000)
        val plan = TextPlanner.parse("""{"steps":[{"action":"type","text":"$longText"}]}""")
        assertNotNull(plan)
        assertTrue(plan!!.steps[0].text.length <= 2000)
    }

    @Test
    fun parsesSetToggleStepsWithExplicitOrImplicitState() {
        val plan = TextPlanner.parse(
            """{"steps":[
              {"action":"set_toggle","target":"颜色反转开关","value":false},
              {"action":"set_toggle","target":"WLAN","value":"true"},
              {"action":"set_toggle","target":"蓝牙"}
            ]}"""
        )
        assertNotNull(plan)
        assertEquals(3, plan!!.steps.size)
        assertEquals(PlanAction.SET_TOGGLE, plan.steps[0].action)
        assertEquals("颜色反转", plan.steps[0].target)
        assertEquals(false, plan.steps[0].value)
        assertEquals("WLAN", plan.steps[1].target)
        assertEquals(true, plan.steps[1].value)
        assertEquals("蓝牙", plan.steps[2].target)
        assertNull(plan.steps[2].value)
        assertTrue(plan.steps[0].label.contains("关闭"))
        assertTrue(plan.steps[1].label.contains("打开"))
        assertTrue(plan.steps[2].label.contains("切换"))
    }

    @Test
    fun normalizesPlannerTargets() {
        val plan = TextPlanner.parse(
            """{"steps":[{"action":"tap","target":"进入 WLAN 页面","role":"button"}]}"""
        )
        assertNotNull(plan)
        assertEquals("WLAN", plan!!.steps[0].target)
    }

    @Test
    fun actionableHeuristicSkipsScreenReadingTasks() {
        assertTrue(TextPlanner.looksActionable("打开设置，点击 WLAN"))
        assertTrue(TextPlanner.looksActionable("给 D1159 发消息：测试"))
        assertTrue(TextPlanner.looksActionable("把亮度调到最高"))
        assertTrue(TextPlanner.looksActionable("进入 WLAN 页面"))
        assertFalse(TextPlanner.looksActionable("总结当前页面内容"))
        assertFalse(TextPlanner.looksActionable("屏幕上写了什么"))
        assertFalse(TextPlanner.looksActionable("这是什么界面"))
    }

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
        assertTrue(TextPlanner.looksActionable("在输入框中输入答案"))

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
            assertFalse("should stay on text planner: $instruction", TextPlanner.requiresScreenContent(instruction))
        }
        assertFalse(TextPlanner.looksActionable("帮我完成签到任务"))

        // L2: possessive screen references with 的 must still skip the screenshot-free planner.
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
    fun placeholderTypeTextFallsBackToVisionWhileLiteralTextStillParses() {
        listOf("答案", "结果", "题目", "内容", "文本", "图中的答案", "屏幕上的答案", "请输入图片中的内容").forEach { placeholder ->
            val plan = TextPlanner.parse("""{"steps":[{"action":"type","text":"$placeholder"}]}""")
            assertNotNull("placeholder=$placeholder", plan)
            assertTrue("placeholder=$placeholder", plan!!.needsVision)
            assertTrue("placeholder=$placeholder", plan.steps.isEmpty())
            assertTrue("placeholder=$placeholder", plan.reason.isNotBlank())
        }

        listOf("测试你好", "8", "hello").forEach { literal ->
            val plan = TextPlanner.parse("""{"steps":[{"action":"type","text":"$literal"}]}""")
            assertNotNull("literal=$literal", plan)
            assertFalse("literal=$literal", plan!!.needsVision)
            assertEquals(1, plan.steps.size)
            assertEquals(literal, plan.steps[0].text)
        }

        val mixed = TextPlanner.parse(
            """{"steps":[{"action":"tap","target":"输入框","role":"input"},{"action":"type","text":"图中的答案"}]}""",
        )
        assertNotNull(mixed)
        assertTrue(mixed!!.needsVision)
        assertTrue(mixed.steps.isEmpty())
    }

    @Test
    fun m3CompoundQuotedInputRoutesToTextPlannerWhileLiteralClickKeywordsStayFast() {
        assertFalse(TextPlanner.requiresFullVisualLoop("点击输入框填入‘标准答案是8’"))
        assertTrue(TextPlanner.requiresFullVisualLoop("点击输入框填入图中的答案"))
        listOf("点击设置", "点击WLAN", "点击截图", "点击答案解析").forEach { instruction ->
            assertFalse("literal tap must stay fast: $instruction", TextPlanner.requiresScreenContent(instruction))
            assertEquals(FastCommandKind.TAP_TEXT, FastCommands.match(instruction)?.kind)
        }
        assertTrue(TextPlanner.requiresScreenContent("在输入框输入答案"))
        assertTrue(TextPlanner.requiresScreenContent("把当前画面的文字填入输入框"))
        assertTrue(TextPlanner.requiresScreenContent("点击屏幕上的答案"))

        val plan = TextPlanner.parse(
            """{"steps":[{"action":"tap","target":"输入框","role":"input"},{"action":"type","text":"标准答案是8"}]}""",
            instruction = "点击输入框填入‘标准答案是8’",
        )
        assertNotNull(plan)
        assertFalse(plan!!.needsVision)
        assertEquals(listOf(PlanAction.TAP, PlanAction.TYPE), plan.steps.map { it.action })
        assertEquals("标准答案是8", plan.steps[1].text)
    }

    @Test
    fun m4QuotedControlNamesAreNotAuthorizedInputLiteralsAndQuotedPlaceholdersRejected() {
        val controlName = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "在‘内容’输入框输入结果",
        )
        assertNotNull(controlName)
        assertTrue(controlName!!.needsVision)
        assertTrue(controlName.steps.isEmpty())

        val quotedPlaceholder = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"“内容”"}]}""",
            instruction = "在‘内容’输入框输入结果",
        )
        assertNotNull(quotedPlaceholder)
        assertTrue(quotedPlaceholder!!.needsVision)

        val answer = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"答案"}]}""",
            instruction = "在输入框输入答案",
        )
        assertNotNull(answer)
        assertTrue(answer!!.needsVision)

        val quotedAnswer = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"“答案”"}]}""",
            instruction = "在输入框输入答案",
        )
        assertNotNull(quotedAnswer)
        assertTrue(quotedAnswer!!.needsVision)

        // Authorized literal attached to an input verb remains accepted, including model-returned quotes.
        val authorized = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"“内容”"}]}""",
            instruction = "输入‘内容’",
        )
        assertNotNull(authorized)
        assertFalse(authorized!!.needsVision)
        assertEquals(setOf("内容"), TextPlanner.authorizedInputLiterals("输入‘内容’"))
        assertEquals(emptySet<String>(), TextPlanner.authorizedInputLiterals("在‘内容’输入框输入结果"))
        assertEquals(setOf("标准答案是8"), TextPlanner.authorizedInputLiterals("把‘标准答案是8’填入输入框"))
    }

    @Test
    fun quotedLiteralInputIsNotRejectedAsScreenPlaceholder() {
        val contentPlan = TextPlanner.parse(
            """{"steps":[{"action":"tap","target":"输入框","role":"input"},{"action":"type","text":"内容"}]}""",
            instruction = "输入‘内容’",
        )
        assertNotNull(contentPlan)
        assertFalse(contentPlan!!.needsVision)
        assertEquals(listOf(PlanAction.TAP, PlanAction.TYPE), contentPlan.steps.map { it.action })
        assertEquals("内容", contentPlan.steps[1].text)

        val resultPlan = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"结果"}]}""",
            instruction = "输入\"结果\"",
        )
        assertNotNull(resultPlan)
        assertFalse(resultPlan!!.needsVision)
        assertEquals("结果", resultPlan.steps.single().text)

        val answerPlan = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"标准答案是8"}]}""",
            instruction = "输入‘标准答案是8’",
        )
        assertNotNull(answerPlan)
        assertFalse(answerPlan!!.needsVision)
        assertEquals("标准答案是8", answerPlan.steps.single().text)

        // Without explicit literal quoting the placeholder heuristic still fails closed.
        val unquoted = TextPlanner.parse(
            """{"steps":[{"action":"type","text":"内容"}]}""",
            instruction = "输入内容",
        )
        assertNotNull(unquoted)
        assertTrue(unquoted!!.needsVision)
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
