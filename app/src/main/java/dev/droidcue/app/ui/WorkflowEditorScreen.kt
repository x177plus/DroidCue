package dev.droidcue.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.RepeatSpec
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.data.newId
import dev.droidcue.app.workflow.AutomationCommandResolver
import dev.droidcue.app.workflow.WorkflowValidator
import kotlinx.coroutines.launch

private data class StepTarget(val topIndex: Int, val childIndex: Int? = null)

private data class RepeatEdit(
    val topIndex: Int?,
    val range: IntRange?,
    val existing: RepeatSpec?,
)

@Composable
fun WorkflowEditorScreen(
    vm: AppViewModel,
    workflow: WorkflowDefinition,
    /** H14-03: source snapshot epoch paired with [workflow]; never re-read at save time. */
    workflowEpoch: Long,
    /** H14-03 residual: live data generation observed by the app root. */
    currentDataEpoch: Long,
    onBack: () -> Unit,
    onSaved: (WorkflowDefinition) -> Unit,
) {
    if (workflowEpoch != currentDataEpoch) {
        // H14-03 residual: a cleared generation dismisses the editor and drops every local draft /
        // sheet state instead of leaving old workflow content visible or actionable.
        LaunchedEffect(workflowEpoch, currentDataEpoch) { onBack() }
        return
    }
    val container = vm.container
    val scope = rememberCoroutineScope()
    var steps by remember(workflow.id, workflow.version, workflowEpoch) { mutableStateOf(workflow.steps) }
    var selectMode by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<Int>() }
    var editing by remember { mutableStateOf<StepTarget?>(null) }
    var creatingNew by remember { mutableStateOf(false) }
    var repeatEditing by remember { mutableStateOf<RepeatEdit?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var name by remember(workflow.id, workflow.version, workflowEpoch) { mutableStateOf(workflow.name) }

    fun replaceTop(index: Int, updated: WorkflowStep) {
        steps = steps.mapIndexed { i, s -> if (i == index) updated else s }
    }

    fun replaceChild(top: Int, child: Int, updated: WorkflowStep) {
        steps = steps.mapIndexed { i, s ->
            if (i == top) s.copy(steps = s.steps.mapIndexed { j, c -> if (j == child) updated else c }) else s
        }
    }

    fun deleteStepTarget(target: StepTarget) {
        steps = if (target.childIndex == null) {
            val block = steps.getOrNull(target.topIndex)
            if (block?.isRepeat == true && block.steps.size <= 1) {
                vm.showToast("重复块至少保留 1 个子步骤；如需移除请先解散重复块")
                steps
            } else {
                steps.filterIndexed { i, _ -> i != target.topIndex }
            }
        } else {
            steps.mapIndexed { i, s ->
                if (i == target.topIndex) s.copy(steps = s.steps.filterIndexed { j, _ -> j != target.childIndex })
                else s
            }
        }
    }

    fun duplicateStepTarget(target: StepTarget) {
        steps = if (target.childIndex == null) {
            val list = steps.toMutableList()
            val source = list[target.topIndex]
            list.add(target.topIndex + 1, source.copy(id = newId("s")))
            list.toList()
        } else {
            steps.mapIndexed { i, s ->
                if (i == target.topIndex) {
                    val children = s.steps.toMutableList()
                    children.add(target.childIndex + 1, children[target.childIndex].copy(id = newId("s")))
                    s.copy(steps = children)
                } else s
            }
        }
    }

    fun moveStepTarget(target: StepTarget, delta: Int) {
        if (target.childIndex == null) {
            val newIndex = target.topIndex + delta
            if (newIndex !in steps.indices) return
            val list = steps.toMutableList()
            val item = list.removeAt(target.topIndex)
            list.add(newIndex, item)
            steps = list
        } else {
            steps = steps.mapIndexed { i, s ->
                if (i == target.topIndex) {
                    val children = s.steps.toMutableList()
                    val newIndex = target.childIndex + delta
                    if (newIndex !in children.indices) return@mapIndexed s
                    val item = children.removeAt(target.childIndex)
                    children.add(newIndex, item)
                    s.copy(steps = children)
                } else s
            }
        }
    }

    fun saveDraft() {
        saveError = null
        // H14-03: validate the exact editor-snapshot epoch BEFORE reading/validating/writing;
        // never re-acquire the current generation inside the editor.
        if (container.taskEngine.currentDataEpoch() != workflowEpoch) {
            saveError = "数据已清除或快照已过期，本次保存未生效"
            return
        }
        // H19-09: list read failures/corrupt rows converge to saveError instead of escaping
        // through the UI callback or silently dropping corrupted definitions.
        val existingRead = runCatching {
            container.taskEngine.withDataEpoch(workflowEpoch) {
                container.db.readWorkflowList()
            }
        }
        val existingFailure = existingRead.exceptionOrNull()
        if (existingFailure != null) {
            saveError = "读取流程失败：${existingFailure.message ?: existingFailure.javaClass.simpleName}"
            return
        }
        val listResult = existingRead.getOrNull() ?: run {
            saveError = "数据已清除或快照已过期，本次保存未生效"
            return
        }
        if (listResult.error != null) {
            saveError = "读取流程失败：${listResult.error.message ?: listResult.error.javaClass.simpleName}"
            return
        }
        if (listResult.corruptedIds.isNotEmpty()) {
            saveError = "流程存储包含损坏数据，请先修复或重试加载"
            return
        }
        val existingWorkflows = listResult.workflows
        val nameError = AutomationCommandResolver.validateName(
            name = name,
            existing = existingWorkflows,
            editingId = workflow.id,
        )
        if (nameError != null) {
            saveError = nameError
            return
        }
        val draft = workflow.copy(
            name = name.trim(),
            version = workflow.version + 1,
            draft = true,
            enabled = false,
            updatedAt = System.currentTimeMillis(),
            steps = steps,
        )
        val errors = WorkflowValidator.validate(draft)
        if (errors.isNotEmpty()) {
            saveError = errors.joinToString("；")
            return
        }
        scope.launch {
            val outcome = WorkflowUiActions.saveWorkflow(
                barrier = container.taskEngine,
                db = container.db,
                scheduler = container.scheduler,
                workflow = draft,
                epoch = workflowEpoch,
                schedule = true,
            )
            if (!outcome.saved) {
                saveError = outcome.error ?: "数据已清除或快照已过期，本次保存未生效"
                return@launch
            }
            if (outcome.schedulePending) {
                vm.showToast(outcome.error ?: "流程已保存，但旧定时计划清理尚未完成，请稍后重试")
                onSaved(draft)
                return@launch
            }
            vm.showToast("已保存为草稿；试运行通过后请在详情中保存流程")
            onSaved(draft)
        }
    }

    fun navigateBack() {
        when {
            creatingNew || editing != null -> {
                creatingNew = false
                editing = null
            }
            repeatEditing != null -> repeatEditing = null
            selectMode -> {
                selectMode = false
                selected.clear()
            }
            else -> onBack()
        }
    }

    BackHandler { navigateBack() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { navigateBack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回上一步", tint = DroidCueColors.ink)
            }
            Column(Modifier.weight(1f)) {
                Text("编辑流程", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                Text(
                    "${workflow.name} · 草稿 · 保存后需试运行确认",
                    fontSize = 11.sp,
                    color = DroidCueColors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextAction("保存", onClick = { saveDraft() })
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(6.dp))
            NoticeCard(
                text = "任何修改都会先生成新草稿，不改写历史记录；可选中连续步骤设为重复块（固定次数或直到特征出现），不支持嵌套重复块。",
                tone = PillTone.NEUTRAL,
            )
            Spacer(Modifier.height(12.dp))
            DcTextField(
                value = name,
                onValueChange = {
                    if (it.length <= AutomationCommandResolver.MAX_NAME_LENGTH) {
                        name = it
                        saveError = null
                    }
                },
                label = "流程名称（语音/文字调用用）",
                placeholder = "例如：早晨打卡",
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "直接说或输入「执行 ${name.trim().ifBlank { "流程名" }}」即可调用；名称不能与其他流程重复。",
                fontSize = 11.sp,
                color = DroidCueColors.muted,
            )
            if (saveError != null) {
                Spacer(Modifier.height(10.dp))
                NoticeCard(text = "未保存：${saveError!!}", tone = PillTone.DANGER)
            }
            Spacer(Modifier.height(14.dp))
            if (steps.isEmpty()) {
                EmptyState("流程还是空的", "点击下方「添加步骤」创建第一个动作。")
            } else {
                steps.forEachIndexed { index, step ->
                    if (step.isRepeat) {
                        RepeatBlockEditor(
                            index = index,
                            step = step,
                            selectMode = selectMode,
                            selected = index in selected,
                            onSelectToggle = {
                                if (!selectMode) return@RepeatBlockEditor
                                if (index in selected) selected.remove(index) else {
                                    vm.showToast("重复块不能包含在另一个重复块中；如需调整请先解散")
                                }
                            },
                            onEditRepeat = { repeatEditing = RepeatEdit(topIndex = index, range = null, existing = step.repeat) },
                            onEditChild = { childIndex -> editing = StepTarget(index, childIndex) },
                            onMoveChild = { childIndex, delta -> moveStepTarget(StepTarget(index, childIndex), delta) },
                            onDeleteChild = { childIndex -> deleteStepTarget(StepTarget(index, childIndex)) },
                        )
                    } else {
                        StepRowEditor(
                            indexLabel = "${index + 1}",
                            step = step,
                            selectMode = selectMode,
                            selected = index in selected,
                            onToggleSelect = {
                                if (index in selected) {
                                    selected.remove(index)
                                } else {
                                    val newSelected = selected + index
                                    if (newSelected.max() - newSelected.min() + 1 != newSelected.size) {
                                        vm.showToast("请选择连续的步骤")
                                    } else {
                                        selected.add(index)
                                    }
                                }
                            },
                            onEdit = { editing = StepTarget(index, null) },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }
            Spacer(Modifier.height(100.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .background(DroidCueColors.card)
                .border(1.dp, DroidCueColors.line, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            if (selectMode) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("已选 ${selected.size} 步", modifier = Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
                    SecondaryButton(
                        text = "取消",
                        onClick = { selectMode = false; selected.clear() },
                        height = 42.dp,
                    )
                    PrimaryButton(
                        text = "设为重复块",
                        enabled = selected.size >= 2,
                        onClick = {
                            val range = selected.min()..selected.max()
                            repeatEditing = RepeatEdit(topIndex = null, range = range, existing = null)
                            selectMode = false
                            selected.clear()
                        },
                        height = 42.dp,
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    SecondaryButton(
                        text = "＋ 添加步骤",
                        onClick = { creatingNew = true },
                        modifier = Modifier.weight(1f),
                        height = 42.dp,
                    )
                    SecondaryButton(
                        text = "整理重复块",
                        onClick = {
                            if (steps.size < 2) vm.showToast("至少需要 2 个连续步骤")
                            else {
                                selectMode = true
                                selected.clear()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        height = 42.dp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                PrimaryButton("保存草稿", onClick = { saveDraft() }, modifier = Modifier.fillMaxWidth(), height = 46.dp)
            }
        }
    }

    // Step settings
    val editTarget = editing
    val editStep = editTarget?.let { target ->
        if (target.childIndex == null) steps.getOrNull(target.topIndex)
        else steps.getOrNull(target.topIndex)?.steps?.getOrNull(target.childIndex)
    }
    if (creatingNew || (editTarget != null && editStep != null)) {
        StepSettingsSheet(
            visible = true,
            initial = editStep ?: WorkflowStep(),
            isNew = creatingNew || editStep == null,
            packageHint = workflow.name,
            onDismiss = { creatingNew = false; editing = null },
            onSave = { updated ->
                if (creatingNew) {
                    steps = steps + updated
                } else if (editTarget != null) {
                    if (editTarget.childIndex == null) replaceTop(editTarget.topIndex, updated)
                    else replaceChild(editTarget.topIndex, editTarget.childIndex, updated)
                }
                creatingNew = false
                editing = null
            },
            onMoveUp = editTarget?.let { { moveStepTarget(it, -1); editing = null } },
            onMoveDown = editTarget?.let { { moveStepTarget(it, +1); editing = null } },
            onDuplicate = editTarget?.let { { duplicateStepTarget(it); editing = null } },
            onDelete = editTarget?.let { { deleteStepTarget(it); editing = null } },
        )
    }

    // Repeat settings
    val repeatEdit = repeatEditing
    if (repeatEdit != null) {
        RepeatSettingsSheet(
            visible = true,
            initial = repeatEdit.existing ?: RepeatSpec(mode = "count", count = 2),
            isNew = repeatEdit.existing == null,
            onDismiss = { repeatEditing = null },
            onSave = { spec ->
                if (repeatEdit.existing == null && repeatEdit.range != null) {
                    val range = repeatEdit.range
                    val first = range.first
                    val last = range.last
                    if (first !in steps.indices || last !in steps.indices) {
                        repeatEditing = null
                        return@RepeatSettingsSheet
                    }
                    val wrapped = steps.subList(first, last + 1).map { it.copy(id = if (it.id.isBlank()) newId("s") else it.id) }
                    if (wrapped.any { it.isRepeat }) {
                        vm.showToast("重复块不能嵌套；请先解散所选步骤中的重复块")
                        repeatEditing = null
                        return@RepeatSettingsSheet
                    }
                    val block = WorkflowStep(
                        id = newId("s"),
                        type = "repeat",
                        label = spec.label.ifBlank { "重复块" },
                        repeat = spec,
                        steps = wrapped,
                    )
                    val before = steps.subList(0, first)
                    val after = steps.subList(last + 1, steps.size)
                    steps = before + block + after
                } else if (repeatEdit.topIndex != null) {
                    val block = steps.getOrNull(repeatEdit.topIndex)
                    if (block != null) replaceTop(repeatEdit.topIndex, block.copy(repeat = spec))
                }
                repeatEditing = null
            },
            onDissolve = repeatEdit.topIndex?.let { idx ->
                {
                    val block = steps.getOrNull(idx)
                    if (block != null && block.isRepeat) {
                        val before = steps.subList(0, idx)
                        val after = steps.subList(idx + 1, steps.size)
                        steps = before + block.steps + after
                    }
                    repeatEditing = null
                }
            },
        )
    }
}

@Composable
private fun StepRowEditor(
    indexLabel: String,
    step: WorkflowStep,
    selectMode: Boolean,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DroidCueColors.card)
            .border(1.dp, if (selected) DroidCueColors.ink else DroidCueColors.line, shape)
            .clickable(enabled = !selectMode, onClick = onEdit)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selectMode) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(if (selected) DroidCueColors.ink else Color.Transparent)
                    .border(1.5.dp, if (selected) DroidCueColors.ink else DroidCueColors.lineStrong, CircleShape)
                    .clickable(role = Role.Checkbox, onClick = onToggleSelect),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Icon(Icons.Default.Check, contentDescription = "已选择", tint = DroidCueColors.white, modifier = Modifier.size(15.dp))
            }
        } else {
            Text(indexLabel, fontFamily = MonoFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.muted, modifier = Modifier.width(22.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(step.displayTitle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Text(stepSummary(step), fontSize = 11.sp, lineHeight = 16.sp, color = DroidCueColors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!selectMode) {
            Icon(Icons.Default.Edit, contentDescription = "编辑步骤", tint = DroidCueColors.muted, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun RepeatBlockEditor(
    index: Int,
    step: WorkflowStep,
    selectMode: Boolean,
    selected: Boolean,
    onSelectToggle: () -> Unit,
    onEditRepeat: () -> Unit,
    onEditChild: (Int) -> Unit,
    onMoveChild: (Int, Int) -> Unit,
    onDeleteChild: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(true) }
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DroidCueColors.paper.copy(alpha = 0.7f))
            .border(1.dp, if (selected) DroidCueColors.ink else DroidCueColors.line, shape)
            .padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (selectMode) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(if (selected) DroidCueColors.ink else Color.Transparent)
                        .border(1.5.dp, if (selected) DroidCueColors.ink else DroidCueColors.lineStrong, CircleShape)
                        .clickable(role = Role.Checkbox, onClick = onSelectToggle),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) Icon(Icons.Default.Check, contentDescription = "已选择", tint = DroidCueColors.white, modifier = Modifier.size(15.dp))
                }
            } else {
                Text("${index + 1}", fontFamily = MonoFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.muted, modifier = Modifier.width(22.dp))
            }
            Box(Modifier.width(3.dp).height(28.dp).clip(RoundedCornerShape(999.dp)).background(DroidCueColors.ink))
            Column(Modifier.weight(1f)) {
                Text("重复块 · ${step.repeat?.summary ?: "未设置"}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink, maxLines = 2)
                Text("${step.steps.size} 个子步骤 · ${step.label.ifBlank { "重复块" }}", fontSize = 11.sp, color = DroidCueColors.muted)
            }
            IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(34.dp)) {
                Icon(
                    if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起重复块" else "展开重复块",
                    tint = DroidCueColors.inkSoft,
                )
            }
            if (!selectMode) {
                TextAction("编辑", onClick = onEditRepeat)
            }
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                step.steps.forEachIndexed { childIndex, child ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .width(2.dp)
                                .height(54.dp)
                                .background(DroidCueColors.lineStrong)
                        )
                        Spacer(Modifier.width(8.dp))
                        StepRowEditor(
                            indexLabel = "${index + 1}.${childIndex + 1}",
                            step = child,
                            selectMode = false,
                            selected = false,
                            onToggleSelect = { },
                            onEdit = { onEditChild(childIndex) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

private fun stepSummary(step: WorkflowStep): String = buildList {
    if (step.type == "launch_app") step.packageName?.let { add(it) }
    step.target?.let { add(it.display) }
    if (step.type == "type" && !step.text.isNullOrBlank()) add("文本=${step.text.take(20)}")
    if (step.type == "press_key") add("按键=${step.key ?: "back"}")
    step.precondition?.let { add("前置 ${it.display}") }
    step.expect?.let { add("校验 ${it.display}") }
    add("超时 ${step.timeoutMs / 1000}s")
    add("重试 ${step.retry} 次")
}.joinToString(" · ")

@Composable
private fun StepSettingsSheet(
    visible: Boolean,
    initial: WorkflowStep,
    isNew: Boolean,
    packageHint: String,
    onDismiss: () -> Unit,
    onSave: (WorkflowStep) -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onDuplicate: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val typeOptions = listOf(
        "launch_app" to "打开应用",
        "tap" to "点击",
        "long_press" to "长按",
        "type" to "输入",
        "set_toggle" to "开关",
        "scroll" to "滚动",
        "swipe" to "滑动",
        "press_key" to "按键",
        "wait_for" to "等待",
    )
    var type by remember(initial.id) { mutableStateOf(initial.type) }
    var label by remember(initial.id) { mutableStateOf(initial.label) }
    var packageName by remember(initial.id) { mutableStateOf(initial.packageName.orEmpty()) }
    var targetMode by remember(initial.id) {
        mutableIntStateOf(dev.droidcue.app.workflow.WorkflowStepEditPolicy.targetModeOf(initial.target))
    }
    var targetValue by remember(initial.id) {
        mutableStateOf(dev.droidcue.app.workflow.WorkflowStepEditPolicy.targetValueOf(initial.target))
    }
    var inputText by remember(initial.id) { mutableStateOf(initial.text.orEmpty()) }
    var toggleValue by remember(initial.id) { mutableStateOf(initial.value ?: true) }
    var direction by remember(initial.id) { mutableStateOf(initial.direction ?: "down") }
    var key by remember(initial.id) { mutableStateOf(initial.key ?: "back") }
    var precondText by remember(initial.id) {
        mutableStateOf(dev.droidcue.app.workflow.WorkflowStepEditPolicy.featureTextOf(initial.precondition))
    }
    var expectText by remember(initial.id) {
        mutableStateOf(dev.droidcue.app.workflow.WorkflowStepEditPolicy.featureTextOf(initial.expect))
    }
    var timeoutSec by remember(initial.id) {
        mutableIntStateOf(dev.droidcue.app.workflow.WorkflowStepEditPolicy.timeoutSecOf(initial))
    }
    var retry by remember(initial.id) { mutableIntStateOf(initial.retry.coerceIn(0, 5)) }
    var waitBefore by remember(initial.id) { mutableStateOf(initial.waitBeforeMs.toString()) }
    var waitAfter by remember(initial.id) { mutableStateOf(initial.waitAfterMs.toString()) }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }

    DcBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
        kicker = if (isNew) "新建步骤" else "编辑步骤",
        title = "步骤设置",
    ) {
        FieldLabel("动作类型")
        Spacer(Modifier.height(6.dp))
        HorizontalChipRow {
            typeOptions.forEach { (value, text) ->
                ChipButton(text = text, selected = type == value, onClick = { type = value; error = null })
            }
        }
        Spacer(Modifier.height(12.dp))
        DcTextField(value = label, onValueChange = { label = it }, label = "步骤说明（可选）", placeholder = "例如：点击「勿扰模式」")
        Spacer(Modifier.height(10.dp))

        when (type) {
            "launch_app" -> {
                DcTextField(value = packageName, onValueChange = { packageName = it }, label = "目标 App 包名", placeholder = "com.android.settings")
                Spacer(Modifier.height(4.dp))
                Text("常见包名：设置 com.android.settings、时钟 com.android.deskclock、短信 com.android.mms。微信 com.tencent.mm 会保存失败。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
            }
            "press_key" -> {
                FieldLabel("系统按键")
                Spacer(Modifier.height(6.dp))
                HorizontalChipRow {
                    listOf("back" to "返回", "home" to "桌面", "recents" to "最近任务", "notifications" to "通知栏").forEach { (value, text) ->
                        ChipButton(text, selected = key == value, onClick = { key = value })
                    }
                }
            }
            "scroll", "swipe" -> {
                FieldLabel("方向")
                Spacer(Modifier.height(6.dp))
                HorizontalChipRow {
                    listOf("down" to "向下", "up" to "向上").forEach { (value, text) ->
                        ChipButton(text, selected = direction == value, onClick = { direction = value })
                    }
                }
                if (type == "scroll") {
                    Spacer(Modifier.height(10.dp))
                    // H-08: keep/show the scroll container selector; clearing it is an explicit choice.
                    DcTextField(value = packageName, onValueChange = { packageName = it }, label = "所属 App 包名（可选）", placeholder = "录制步骤会自动填写")
                    Spacer(Modifier.height(10.dp))
                    FieldLabel("滚动容器选择方式（可选，留空为无目标滚动）")
                    Spacer(Modifier.height(6.dp))
                    SegmentedControl(
                        options = listOf("文本", "资源 ID", "描述", "坐标兜底"),
                        selectedIndex = targetMode,
                        onSelect = { targetMode = it },
                    )
                    Spacer(Modifier.height(8.dp))
                    DcTextField(
                        value = targetValue,
                        onValueChange = { targetValue = it },
                        label = "滚动容器目标",
                        placeholder = "留空表示无指定容器",
                    )
                }
            }
            else -> {
                if (type != "wait_for") {
                    DcTextField(value = packageName, onValueChange = { packageName = it }, label = "所属 App 包名（可选，用于执行前校验）", placeholder = "录制步骤会自动填写")
                    Spacer(Modifier.height(10.dp))
                    FieldLabel("目标选择方式")
                    Spacer(Modifier.height(6.dp))
                    SegmentedControl(
                        options = listOf("文本", "资源 ID", "描述", "坐标兜底"),
                        selectedIndex = targetMode,
                        onSelect = { targetMode = it },
                    )
                    Spacer(Modifier.height(8.dp))
                    DcTextField(
                        value = targetValue,
                        onValueChange = { targetValue = it },
                        label = when (targetMode) {
                            0 -> "目标文本"
                            1 -> "资源 ID"
                            2 -> "contentDescription"
                            else -> "坐标兜底（left,top,right,bottom）"
                        },
                        placeholder = if (targetMode == 3) "120,480,960,560" else "例如：勿扰模式",
                    )
                    Spacer(Modifier.height(10.dp))
                }
                when (type) {
                    "type" -> {
                        DcTextField(value = inputText, onValueChange = { inputText = it }, label = "要输入的文本", singleLine = false, maxLines = 3)
                        Spacer(Modifier.height(10.dp))
                    }
                    "set_toggle" -> {
                        ToggleRow(
                            title = "目标开关状态",
                            subtitle = if (toggleValue) "开启（checked）" else "关闭（unchecked）",
                            checked = toggleValue,
                            onCheckedChange = { toggleValue = it },
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
        }

        FieldLabel("前置等待特征（可见文本，可选）")
        Spacer(Modifier.height(6.dp))
        DcTextField(value = precondText, onValueChange = { precondText = it }, placeholder = "例如：设置")
        Spacer(Modifier.height(10.dp))
        FieldLabel(if (type == "wait_for") "等待出现的特征文本（必填）" else "后置校验（可见文本，可选）")
        Spacer(Modifier.height(6.dp))
        DcTextField(value = expectText, onValueChange = { expectText = it }, placeholder = "例如：已开启", label = null)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                FieldLabel("超时")
                Spacer(Modifier.height(6.dp))
                Stepper(value = timeoutSec, onValueChange = { timeoutSec = it }, min = 1, max = 60, suffix = " 秒")
            }
            Column(Modifier.weight(1f)) {
                FieldLabel("失败重试")
                Spacer(Modifier.height(6.dp))
                Stepper(value = retry, onValueChange = { retry = it }, min = 0, max = 5, suffix = " 次")
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            DcTextField(
                value = waitBefore,
                onValueChange = { waitBefore = it.filter { ch -> ch.isDigit() }.take(5) },
                label = "执行前等待 ms",
                modifier = Modifier.weight(1f),
                keyboardType = KeyboardType.Number,
            )
            DcTextField(
                value = waitAfter,
                onValueChange = { waitAfter = it.filter { ch -> ch.isDigit() }.take(5) },
                label = "执行后等待 ms",
                modifier = Modifier.weight(1f),
                keyboardType = KeyboardType.Number,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text("选择器优先级：资源 ID > 文本 > 描述 > 坐标兜底；坐标兜底是弱选择器，建议补充前置/后置校验。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
        if (error != null) {
            Spacer(Modifier.height(10.dp))
            NoticeCard(text = error!!, tone = PillTone.DANGER)
        }
        if (!isNew) {
            Spacer(Modifier.height(12.dp))
            HorizontalChipRow {
                if (onMoveUp != null) TextAction("上移", onClick = onMoveUp)
                if (onMoveDown != null) TextAction("下移", onClick = onMoveDown)
                if (onDuplicate != null) TextAction("复制", onClick = onDuplicate)
                if (onDelete != null) TextAction("删除步骤", onClick = onDelete, color = DroidCueColors.danger)
            }
        }
        Spacer(Modifier.height(12.dp))
        SheetButtonsRow(
            left = { mod -> SecondaryButton("取消", onClick = onDismiss, modifier = mod) },
            right = { mod ->
                PrimaryButton(
                    text = "保存步骤",
                    onClick = {
                        if (type in setOf("tap", "long_press", "type", "set_toggle") && targetValue.trim().isBlank()) {
                            error = "请填写目标选择器"
                            return@PrimaryButton
                        }
                        if (type == "launch_app" && packageName.isBlank()) {
                            error = "「打开应用」必须填写包名"
                            return@PrimaryButton
                        }
                        if (type == "type" && inputText.isEmpty()) {
                            error = "「输入」步骤必须填写文本"
                            return@PrimaryButton
                        }
                        if (type == "wait_for" && expectText.isBlank() && precondText.isBlank()) {
                            error = "「等待」步骤必须填写要等待的特征文本"
                            return@PrimaryButton
                        }
                        val before = waitBefore.toLongOrNull() ?: 0L
                        val after = waitAfter.toLongOrNull() ?: 500L
                        val updated = dev.droidcue.app.workflow.WorkflowStepEditPolicy.buildEditedStep(
                            initial = initial,
                            type = type,
                            label = label,
                            packageName = packageName,
                            targetMode = targetMode,
                            targetValue = targetValue,
                            inputText = inputText,
                            toggleValue = toggleValue,
                            direction = direction,
                            key = key,
                            precondText = precondText,
                            expectText = expectText,
                            timeoutSec = timeoutSec,
                            retry = retry,
                            waitBeforeMs = before,
                            waitAfterMs = after,
                        )
                        val errors = WorkflowValidator.validateSteps(listOf(updated), topLevel = false)
                        if (errors.isNotEmpty()) {
                            error = errors.joinToString("；")
                        } else {
                            onSave(updated)
                        }
                    },
                    modifier = mod,
                )
            },
        )
    }
}

@Composable
private fun RepeatSettingsSheet(
    visible: Boolean,
    initial: RepeatSpec,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (RepeatSpec) -> Unit,
    onDissolve: (() -> Unit)?,
) {
    var modeIndex by remember { mutableIntStateOf(if (initial.mode == "until") 1 else 0) }
    var count by remember { mutableIntStateOf(initial.count.coerceIn(1, 50)) }
    var featureType by remember {
        mutableIntStateOf(
            when (initial.until?.type) {
                "element_exists" -> 1
                "checked" -> 2
                else -> 0
            }
        )
    }
    var featureText by remember { mutableStateOf(initial.until?.text.orEmpty()) }
    var maxIterations by remember { mutableIntStateOf(initial.maxIterations.coerceIn(1, 50)) }
    var timeoutSec by remember { mutableIntStateOf((initial.timeoutMs / 1000).toInt().coerceIn(1, 300)) }
    var intervalMs by remember { mutableIntStateOf(initial.intervalMs.toInt().coerceIn(100, 10_000)) }
    var error by remember { mutableStateOf<String?>(null) }
    var dissolveArmed by remember { mutableStateOf(false) }

    DcBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
        kicker = "重复块",
        title = if (isNew) "重复设置" else "编辑重复块",
    ) {
        SegmentedControl(
            options = listOf("固定次数", "直到特征出现"),
            selectedIndex = modeIndex,
            onSelect = { modeIndex = it; error = null },
        )
        Spacer(Modifier.height(14.dp))
        if (modeIndex == 0) {
            FieldLabel("重复次数")
            Spacer(Modifier.height(6.dp))
            Stepper(value = count, onValueChange = { count = it }, min = 1, max = 50, suffix = " 次")
            Spacer(Modifier.height(8.dp))
            Text("按顺序执行这些步骤共 $count 轮，全部完成后继续下一步。", fontSize = 12.sp, lineHeight = 19.sp, color = DroidCueColors.muted)
        } else {
            FieldLabel("特征类型")
            Spacer(Modifier.height(6.dp))
            SegmentedControl(
                options = listOf("可见文本", "元素存在", "元素已选中"),
                selectedIndex = featureType,
                onSelect = { featureType = it },
            )
            Spacer(Modifier.height(10.dp))
            DcTextField(value = featureText, onValueChange = { featureText = it; error = null }, label = "特征文本 / 选择器文本", placeholder = "例如：已开启")
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    FieldLabel("最多尝试")
                    Spacer(Modifier.height(6.dp))
                    Stepper(value = maxIterations, onValueChange = { maxIterations = it }, min = 1, max = 50, suffix = " 次")
                }
                Column(Modifier.weight(1f)) {
                    FieldLabel("检查间隔")
                    Spacer(Modifier.height(6.dp))
                    Stepper(value = intervalMs, onValueChange = { intervalMs = it }, min = 100, max = 10_000, suffix = " ms")
                }
            }
            Spacer(Modifier.height(12.dp))
            FieldLabel("超时")
            Spacer(Modifier.height(6.dp))
            Stepper(value = timeoutSec, onValueChange = { timeoutSec = it }, min = 1, max = 300, suffix = " 秒")
            Spacer(Modifier.height(8.dp))
            Text("先检查特征是否已出现；未出现才执行每轮步骤；每轮结束再检查，出现即结束循环并继续下一步；超时或达到最大次数按失败处理。", fontSize = 12.sp, lineHeight = 19.sp, color = DroidCueColors.muted)
        }
        if (error != null) {
            Spacer(Modifier.height(10.dp))
            NoticeCard(text = error!!, tone = PillTone.DANGER)
        }
        if (!isNew && onDissolve != null) {
            Spacer(Modifier.height(10.dp))
            TextAction(
                text = if (dissolveArmed) "再次点击确认解散重复块" else "取消重复块（解散）",
                onClick = {
                    if (!dissolveArmed) dissolveArmed = true else onDissolve()
                },
                color = DroidCueColors.danger,
            )
            if (dissolveArmed) {
                Spacer(Modifier.height(4.dp))
                Text("解散后子步骤回到原位置，重复设置会被移除。", fontSize = 11.sp, color = DroidCueColors.muted)
            }
        }
        Spacer(Modifier.height(12.dp))
        SheetButtonsRow(
            left = { mod -> SecondaryButton("取消", onClick = onDismiss, modifier = mod) },
            right = { mod ->
                PrimaryButton(
                    text = "保存设置",
                    onClick = {
                        if (modeIndex == 1 && featureText.trim().isBlank()) {
                            error = "「直到特征出现」必须填写特征文本"
                            return@PrimaryButton
                        }
                        val spec = initial.copy(
                            mode = if (modeIndex == 0) "count" else "until",
                            count = count,
                            until = if (modeIndex == 1) {
                                Feature(
                                    type = when (featureType) {
                                        0 -> "visible_text"
                                        1 -> "element_exists"
                                        else -> "checked"
                                    },
                                    text = featureText.trim(),
                                )
                            } else null,
                            maxIterations = maxIterations,
                            timeoutMs = timeoutSec * 1000L,
                            intervalMs = intervalMs.toLong(),
                        )
                        val errors = WorkflowValidator.validateSteps(
                            listOf(WorkflowStep(type = "repeat", repeat = spec, steps = listOf(WorkflowStep()))),
                            topLevel = false,
                        ).filter { !it.contains("子步骤") }
                        if (errors.isNotEmpty()) {
                            error = errors.joinToString("；")
                        } else {
                            onSave(spec)
                        }
                    },
                    modifier = mod,
                )
            },
        )
    }
}
