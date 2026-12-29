package dev.droidcue.app

import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.RecordedAction
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.record.RecordedElementInfo
import dev.droidcue.app.record.RecordedStepBuilder
import dev.droidcue.app.workflow.WorkflowValidator
import dev.droidcue.app.workflow.boundsCenter
import dev.droidcue.app.workflow.convertSegment
import dev.droidcue.app.workflow.parseBounds
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentToWorkflowTest {
    private fun args(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private fun build(
        tool: String,
        argsJson: String = "{}",
        element: RecordedElementInfo? = null,
        packageName: String = "com.android.settings",
        width: Int = 1080,
        height: Int = 2400,
        summary: String = "动作 $tool",
    ): WorkflowStep? = RecordedStepBuilder.build(
        tool = tool,
        args = args(argsJson),
        packageName = packageName,
        screenWidth = width,
        screenHeight = height,
        element = element,
        actionSummary = summary,
    )

    private fun action(seq: Int, step: WorkflowStep?, instruction: String = "打开设置并调整亮度") = RecordedAction(
        seq = seq,
        at = 1_000L + seq,
        instruction = instruction,
        summary = step?.label?.ifBlank { step.type } ?: "跳过步骤",
        targetSummary = step?.packageName ?: "",
        packageName = step?.packageName,
        tool = step?.type,
        workflowStep = step,
    )

    @Test
    fun builderProducesDeterministicStepsAndSkipsUnsupported() {
        val treeTap = build(
            "tap",
            argsJson = """{"snapshotId":"s","elementId":5}""",
            element = RecordedElementInfo(
                text = "WLAN",
                contentDescription = "WLAN 设置",
                resourceId = "com.android.settings:id/title",
                bounds = "100,200,300,260",
                source = "tree",
            ),
            summary = "点击「WLAN」",
        )
        assertNotNull(treeTap)
        assertEquals("tap", treeTap!!.type)
        assertEquals("点击「WLAN」", treeTap.label)
        assertEquals("com.android.settings", treeTap.packageName)
        assertEquals("WLAN", treeTap.target?.text)
        assertEquals("WLAN 设置", treeTap.target?.contentDescription)
        assertEquals("com.android.settings:id/title", treeTap.target?.resourceId)
        assertEquals("100,200,300,260", treeTap.target?.bounds)
        assertEquals(5000L, treeTap.timeoutMs)

        val ocrTap = build(
            "tap",
            element = RecordedElementInfo(text = "高级", bounds = "10,20,110,60", source = "ocr"),
        )
        assertNotNull(ocrTap)
        assertEquals("高级", ocrTap!!.target?.text)
        assertEquals("10,20,110,60", ocrTap.target?.bounds)
        assertNull(ocrTap.target?.resourceId)
        assertNull(ocrTap.target?.contentDescription)

        val coordTap = build("tap", argsJson = """{"snapshotId":"s","x":500,"y":250}""")
        assertNotNull(coordTap)
        assertEquals("540,600,540,600", coordTap!!.target?.bounds)
        assertNull(coordTap.target?.text)
        assertEquals(540f to 600f, boundsCenter(coordTap.target?.bounds))
        assertTrue(WorkflowValidator.validate(WorkflowDefinition(name = "coord", steps = listOf(coordTap))).isEmpty())

        val longPress = build(
            "long_press",
            element = RecordedElementInfo(text = "图片", bounds = "0,0,50,50"),
        )
        assertEquals("long_press", longPress?.type)
        assertEquals("图片", longPress?.target?.text)

        val typeStep = build(
            "type",
            argsJson = """{"snapshotId":"s","elementId":2,"text":"你好"}""",
            element = RecordedElementInfo(text = "输入框", resourceId = "id/input", bounds = "1,2,3,4"),
        )
        assertEquals("type", typeStep?.type)
        assertEquals("你好", typeStep?.text)
        assertEquals("id/input", typeStep?.target?.resourceId)

        val launch = build("launch_app", argsJson = """{"package":"com.android.settings"}""")
        assertEquals("launch_app", launch?.type)
        assertEquals("com.android.settings", launch?.packageName)

        val scroll = build("scroll", argsJson = """{"snapshotId":"s","direction":"up"}""")
        assertEquals("scroll", scroll?.type)
        assertEquals("up", scroll?.direction)

        val swipeUp = build("swipe", argsJson = """{"x1":500,"y1":700,"x2":500,"y2":300}""")
        assertEquals("swipe", swipeUp?.type)
        assertEquals("down", swipeUp?.direction)
        val swipeDown = build("swipe", argsJson = """{"x1":500,"y1":300,"x2":500,"y2":700}""")
        assertEquals("up", swipeDown?.direction)
        val swipeLeft = build("swipe", argsJson = """{"x1":800,"y1":500,"x2":200,"y2":500}""")
        assertEquals("forward", swipeLeft?.direction)

        val pressKey = build("press_key", argsJson = """{"snapshotId":"s","key":"back"}""")
        assertEquals("press_key", pressKey?.type)
        assertEquals("back", pressKey?.key)

        // Not convertible to deterministic automation.
        assertNull(build("clear_text", element = RecordedElementInfo(text = "输入框")))
        assertNull(build("wait_for", argsJson = """{"text":"完成"}"""))
        assertNull(build("finish", argsJson = """{"summary":"完成"}"""))
        assertNull(build("open_url", argsJson = """{"url":"https://example.com"}"""))
        assertNull(build("unknown_tool"))
        assertNull(build("type", argsJson = """{"text":""}""", element = RecordedElementInfo(text = "输入框")))
        assertNull(build("tap", argsJson = """{"snapshotId":"s"}"""))
        assertNull(build("swipe", argsJson = """{"x1":500,"y1":500,"x2":500,"y2":500}"""))
    }

    @Test
    fun convertsSelectedActionsToDraftWorkflow() {
        val steps = listOf(
            build("launch_app", argsJson = """{"package":"com.android.settings"}""", summary = "打开 设置"),
            build(
                "tap",
                element = RecordedElementInfo(text = "WLAN", resourceId = "id/title", bounds = "100,200,300,260"),
                summary = "点击「WLAN」",
            ),
            build(
                "tap",
                element = RecordedElementInfo(text = "高级", bounds = "10,20,110,60", source = "ocr"),
                summary = "点击「高级」",
            ),
            build("tap", argsJson = """{"x":500,"y":250}""", summary = "点击坐标 (540,600)"),
            build(
                "long_press",
                element = RecordedElementInfo(text = "图片", bounds = "0,0,50,50"),
                summary = "长按「图片」",
            ),
            build(
                "type",
                argsJson = """{"text":"你好"}""",
                element = RecordedElementInfo(text = "输入框", resourceId = "id/input", bounds = "1,2,3,4"),
                summary = "输入文本",
            ),
            build("scroll", argsJson = """{"direction":"down"}""", summary = "滚动页面 down"),
            build("press_key", argsJson = """{"key":"back"}""", summary = "按下按键 back"),
        )
        val actions = steps.mapIndexed { index, step -> action(index + 1, step) } +
            action(steps.size + 1, null, instruction = "忽略的步骤")
        val segment = RecordedSegment(
            id = "seg_1",
            title = "打开设置并调整亮度",
            source = "phone",
            instruction = "打开设置并调整亮度",
            startedAt = 100L,
            endedAt = 200L,
            createdAt = 200L,
            actions = actions,
        )

        val result = convertSegment(segment, actions.map { it.seq }.toSet())
        val workflow = result.workflow
        assertNotNull(result.error, workflow)
        workflow!!
        assertEquals("打开设置并调整亮度", workflow.name)
        assertEquals(1, workflow.version)
        assertEquals("segment", workflow.source)
        assertTrue(workflow.draft)
        assertFalse(workflow.enabled)
        assertEquals("none", workflow.trigger.type)
        assertEquals(8, workflow.steps.size)
        assertEquals(
            listOf("launch_app", "tap", "tap", "tap", "long_press", "type", "scroll", "press_key"),
            workflow.steps.map { it.type },
        )
        // Fresh step ids, preserving order by seq.
        assertEquals(8, workflow.steps.map { it.id }.toSet().size)
        assertTrue(workflow.steps.all { it.id.isNotBlank() })
        assertEquals("540,600,540,600", workflow.steps[3].target?.bounds)
        assertEquals("你好", workflow.steps[5].text)
        assertTrue(WorkflowValidator.validate(workflow).isEmpty())

        // Mirrors WorkflowDraftGenerator's safe defaults.
        val policy = workflow.policy
        assertFalse(policy.allowLockedRun)
        assertTrue(policy.restoreLockState)
        assertFalse(policy.aiFallback)
        assertFalse(policy.sendGranted)
        assertFalse(policy.deleteGranted)
        assertFalse(policy.moneyGranted)
        assertFalse(policy.securityGranted)
        assertFalse(policy.changeGranted)

        // Subset selection keeps seq order and excludes skipped actions.
        val subset = convertSegment(segment, setOf(4, 2, steps.size + 1)).workflow
        assertNotNull(subset)
        assertEquals(listOf("tap", "tap"), subset!!.steps.map { it.type })
        assertEquals("WLAN", subset.steps[0].target?.text)
        assertEquals("540,600,540,600", subset.steps[1].target?.bounds)

        val named = convertSegment(segment, setOf(1), nameHint = "我的自动化").workflow
        assertEquals("我的自动化", named?.name)
        assertEquals(1, named?.steps?.size)
    }

    @Test
    fun emptySelectionReturnsReadableError() {
        val segment = RecordedSegment(
            id = "seg_empty",
            title = "片段",
            instruction = "",
            startedAt = 1L,
            endedAt = 2L,
            createdAt = 2L,
            actions = listOf(action(1, null)),
        )
        val none = convertSegment(segment, emptySet())
        assertNull(none.workflow)
        assertEquals("所选步骤中没有可转为自动化的动作", none.error)
        assertFalse(none.ok)

        val skippedOnly = convertSegment(segment, setOf(1))
        assertNull(skippedOnly.workflow)
        assertEquals("所选步骤中没有可转为自动化的动作", skippedOnly.error)
    }

    @Test
    fun validationAcceptsBoundsOnlyTapAndRejectsInvalidBounds() {
        val valid = WorkflowDefinition(
            name = "bounds",
            steps = listOf(
                WorkflowStep(type = "tap", target = Selector(bounds = "10,20,30,40")),
                WorkflowStep(type = "long_press", target = Selector(bounds = "5,5,5,5")),
            ),
        )
        assertTrue(WorkflowValidator.validate(valid).isEmpty())

        val malformed = WorkflowDefinition(
            name = "bad",
            steps = listOf(WorkflowStep(type = "tap", target = Selector(bounds = "10,20,30"))),
        )
        assertTrue(WorkflowValidator.validate(malformed).any { it.contains("bounds") })

        val reversed = WorkflowDefinition(
            name = "bad",
            steps = listOf(WorkflowStep(type = "long_press", target = Selector(bounds = "30,20,10,40"))),
        )
        assertTrue(WorkflowValidator.validate(reversed).any { it.contains("bounds") })

        val empty = WorkflowDefinition(
            name = "bad",
            steps = listOf(WorkflowStep(type = "tap", target = Selector())),
        )
        assertTrue(WorkflowValidator.validate(empty).any { it.contains("缺少目标选择器") })

        assertEquals(50f to 100f, boundsCenter("0,0,100,200"))
        assertEquals(540f to 600f, boundsCenter("540,600,540,600"))
        assertNull(boundsCenter("a,b,c,d"))
        assertNull(boundsCenter("1,2,3"))
        assertNull(boundsCenter("10,20,5,40"))
        assertNull(boundsCenter(null))
        assertNotNull(parseBounds("-5,-6,10,20"))
    }

    @Test
    fun recordedSegmentJsonRoundTrips() {
        val step = build(
            "tap",
            element = RecordedElementInfo(text = "WLAN", resourceId = "id/title", bounds = "100,200,300,260"),
            summary = "点击「WLAN」",
        )
        val segment = RecordedSegment(
            id = "seg_rt",
            title = "打开设置",
            source = "web",
            instruction = "打开设置",
            startedAt = 100L,
            endedAt = 300L,
            createdAt = 300L,
            actions = listOf(action(1, step, instruction = "打开设置")),
        )
        val encoded = AppJson.encodeToString(segment)
        val decoded = AppJson.decodeFromString<RecordedSegment>(encoded)
        assertEquals(segment, decoded)
        assertEquals("WLAN", decoded.actions[0].workflowStep?.target?.text)
    }
}
