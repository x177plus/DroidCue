package dev.droidcue.app

import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.workflow.AutomationCommandResolver
import dev.droidcue.app.workflow.AutomationResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationCommandResolverTest {
    private fun workflow(name: String, id: String = "wf-$name", draft: Boolean = false) =
        WorkflowDefinition(id = id, name = name, draft = draft)

    private fun runName(instruction: String, workflows: List<WorkflowDefinition>): String? =
        (AutomationCommandResolver.resolve(instruction, workflows) as? AutomationResolution.Run)?.workflow?.name

    @Test
    fun namedAutomationRunsOnlyWithExplicitExecutionPhrasing() {
        val a = workflow("A")
        listOf(
            "执行A",
            "帮我执行A",
            "请帮我执行 A 吧",
            "运行自动化中的A任务",
            "运行自动化里的 A 任务",
            "帮我运行自动化中的A任务",
            "执行一下自动化A",
            "把A执行一下",
            "A 运行一下",
            "启动A自动化流程",
            "触发A",
            "开始A",
            "跑一下A",
            "执行一下名为 A 的流程",
            "运行我的A",
            "执行 A 工作流",
        ).forEach { instruction ->
            assertEquals("instruction=$instruction", "A", runName(instruction, listOf(a)))
        }
    }

    @Test
    fun viewingOrClickingAutomationDoesNotRunIt() {
        val a = workflow("A")
        listOf(
            "A",
            "点击A",
            "打开A",
            "帮我打开A看看",
            "看看A的详细操作",
            "查看A",
            "点开A查看详情",
            "编辑A",
            "删除A",
            "点击运行A",
            "执行A并返回桌面",
            "执行A然后打开设置",
            "打开A并运行",
        ).forEach { instruction ->
            assertEquals(
                "instruction=$instruction",
                AutomationResolution.None,
                AutomationCommandResolver.resolve(instruction, listOf(a)),
            )
        }
    }

    @Test
    fun longestMatchingNameWinsAndLatinNamesAreCaseInsensitive() {
        val a = workflow("A")
        val aTask = workflow("A任务")
        assertEquals("A任务", runName("执行A任务", listOf(a, aTask)))

        val english = workflow("Morning Check")
        assertEquals("Morning Check", runName("帮我运行 morning check", listOf(english)))
        assertEquals("Morning Check", runName("run Morning Check", listOf(english)))

        val shortLatin = workflow("A")
        assertEquals(null, runName("运行 open A", listOf(shortLatin)))
    }

    @Test
    fun duplicateAndDraftNamesReportClearErrors() {
        val duplicate = AutomationCommandResolver.resolve(
            "执行A",
            listOf(workflow("A", id = "wf-1"), workflow("A", id = "wf-2")),
        ) as AutomationResolution.Error
        assertTrue(duplicate.message.contains("同名"))

        val draft = AutomationCommandResolver.resolve("执行A", listOf(workflow("A", draft = true))) as AutomationResolution.Error
        assertTrue(draft.message.contains("草案"))
    }

    @Test
    fun validateNameRejectsBlankLongAndDuplicateNames() {
        val existing = listOf(workflow("Morning Check", id = "wf-1"))
        assertTrue(AutomationCommandResolver.validateName("  ", existing)!!.contains("不能为空"))
        assertTrue(AutomationCommandResolver.validateName("x".repeat(41), existing)!!.contains("40"))
        assertTrue(AutomationCommandResolver.validateName(" morning check ", existing)!!.contains("同名"))
        assertEquals(null, AutomationCommandResolver.validateName("Morning Check", existing, editingId = "wf-1"))
        assertEquals(null, AutomationCommandResolver.validateName("New Flow", existing))
    }
}
