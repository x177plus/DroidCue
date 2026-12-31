package dev.droidcue.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.data.RecordKind
import dev.droidcue.app.data.RecordedSegment
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.TaskStepData
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowReadResult
import dev.droidcue.app.data.resolveHistoryRecordId
import dev.droidcue.app.task.TaskEngine
import dev.droidcue.app.workflow.AiRepairDraftBuilder
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowVersionPolicy
import dev.droidcue.app.workflow.convertSegment

@Composable
fun HistoryScreen(
    vm: AppViewModel,
    highlightRecordId: String?,
    onClearHighlight: () -> Unit,
    onEditWorkflow: (WorkflowDefinition, Long) -> Unit = { _, _ -> },
) {
    val container = vm.container
    // M16-03: unified state + strict snapshot epoch check; old lists can never enter new pages.
    val uiState = vm.uiState.collectAsStateWithLifecycle().value
    val activeEpoch = uiState.epoch
    val historySnapshot = uiState.history.takeIf { it.epoch == activeEpoch }
        ?: HistorySnapshot(activeEpoch, emptyList())
    val history = historySnapshot.items
    val historyEpoch = activeEpoch
    val readFailure = uiState.readFailure?.takeIf { it.epoch == activeEpoch }
    val historyAvailability = historyListAvailability(historySnapshot, readFailure)
    // H14-03 residual: filter/detail/convert/immediate-run state is recreated with the snapshot
    // epoch so cleared generation content is never left visible or actionable.
    val ui = remember(historyEpoch) { HistoryScreenState(historyEpoch) }
    fun saveRepairDraft(workflowId: String?, workflowVersion: Int?, steps: List<TaskStepData>): Boolean {
        // H14-03: carry the displayed history snapshot epoch; never re-acquire the current
        // generation at save time and never restore rows into a cleared generation.
        val frozenEpoch = historyEpoch
        if (container.taskEngine.currentDataEpoch() != frozenEpoch) {
            vm.showToast("数据已清除或快照已过期，修复草稿未保存")
            return false
        }
        // H19-09: workflow/version storage failures converge to an explicit error instead of
        // throwing through the Compose callback or silently dropping corrupt rows.
        val originalRead = runCatching {
            container.taskEngine.withDataEpoch(frozenEpoch) {
                WorkflowVersionPolicy.resolveBoundVersion(workflowId, workflowVersion) { id, version ->
                    when (val read = container.db.readWorkflowVersion(id, version)) {
                        is WorkflowReadResult.Found -> read.workflow
                        else -> null
                    }
                }
            }
        }
        val originalFailure = originalRead.exceptionOrNull()
        if (originalFailure != null) {
            vm.showToast("读取流程失败：${originalFailure.message ?: originalFailure.javaClass.simpleName}")
            return false
        }
        val original = originalRead.getOrNull()
        if (original == null) {
            vm.showToast("缺少流程快照，无法另存修复草稿")
            return false
        }
        val resultRead = runCatching {
            container.taskEngine.withDataEpoch(frozenEpoch) {
                val list = container.db.readWorkflowList()
                if (list.error != null) throw list.error
                if (list.corruptedIds.isNotEmpty()) throw IllegalStateException("流程存储包含损坏数据")
                AiRepairDraftBuilder.build(
                    original = original,
                    steps = steps,
                    existing = list.workflows,
                )
            }
        }
        val resultFailure = resultRead.exceptionOrNull()
        if (resultFailure != null) {
            vm.showToast("读取流程数据失败：${resultFailure.message ?: resultFailure.javaClass.simpleName}")
            return false
        }
        val result = resultRead.getOrNull() ?: run {
            vm.showToast("数据已清除或快照已过期，修复草稿未保存")
            return false
        }
        if (!result.ok) {
            vm.showToast(result.error ?: "无法从记录重建 AI 修复步骤")
            return false
        }
        val draft = result.workflow!!
        val outcome = WorkflowUiActions.saveWorkflow(
            barrier = container.taskEngine,
            db = container.db,
            scheduler = container.scheduler,
            workflow = draft,
            epoch = frozenEpoch,
            schedule = false,
        )
        vm.refreshLists()
        if (!outcome.saved) {
            vm.showToast(outcome.error ?: "数据已清除或快照已过期，修复草稿未保存")
            return false
        }
        onEditWorkflow(draft, frozenEpoch)
        vm.showToast("已生成 AI 修复草稿，请审阅后保存")
        return true
    }

    LaunchedEffect(highlightRecordId, history, historyEpoch) {
        if (highlightRecordId != null) {
            val resolved = resolveHistoryRecordId(history, highlightRecordId)
            if (resolved != null) {
                ui.selectedId = resolved
                onClearHighlight()
            }
        }
    }

    val filtered = remember(history, ui.filterIndex) {
        when (ui.filterIndex) {
            1 -> history.filter {
                it.kind != RecordKind.SEGMENT && (it.status == TaskStatus.SUCCEEDED || it.status == TaskStatus.DONE_UNVERIFIED)
            }
            2 -> history.filter { it.kind != RecordKind.SEGMENT && it.status == TaskStatus.CANCELLED }
            3 -> history.filter { it.kind != RecordKind.SEGMENT && it.status == TaskStatus.NEEDS_USER }
            4 -> history.filter { it.kind != RecordKind.SEGMENT && it.status == TaskStatus.FAILED }
            5 -> history.filter {
                it.kind == RecordKind.SEGMENT || (it.kind == RecordKind.LIVE && it.recordings.isNotEmpty())
            }
            else -> history
        }
    }
    val grouped = remember(filtered) {
        filtered.groupBy { dateGroupLabel(it.createdAt) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(12.dp))
            Text("记录", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Spacer(Modifier.height(4.dp))
            Text("每次操作的实际执行流程；仅保存步骤与文字，不保存截图与原始音频。", fontSize = 12.sp, lineHeight = 18.sp, color = DroidCueColors.muted)
            Spacer(Modifier.height(12.dp))
            HorizontalChipRow {
                listOf("全部", "已完成", "已终止", "需确认", "失败", "片段").forEachIndexed { index, label ->
                    ChipButton(text = label, selected = ui.filterIndex == index, onClick = { ui.filterIndex = index })
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            if (historyAvailability == UiListAvailability.STALE_CACHE) {
                NoticeCard(
                    text = "记录列表刷新失败，显示上次缓存（同一数据代次）：${readFailure?.historyError ?: "未知错误"}",
                    tone = PillTone.WARN,
                )
                Spacer(Modifier.height(6.dp))
                SecondaryButton("重试加载", onClick = { vm.refreshLists() }, height = 38.dp)
                Spacer(Modifier.height(8.dp))
            }
            if (historyAvailability == UiListAvailability.UNAVAILABLE) {
                val errorText = readFailure?.historyError ?: "未知错误"
                NoticeCard(
                    text = "记录列表加载失败，当前数据代次不可用：$errorText。请重试加载。",
                    tone = PillTone.DANGER,
                )
                Spacer(Modifier.height(8.dp))
                PrimaryButton("重试加载", onClick = { vm.refreshLists() }, height = 40.dp)
            } else if (filtered.isEmpty()) {
                EmptyState(
                    title = if (history.isEmpty()) "还没有操作记录" else "没有符合筛选的记录",
                    body = if (history.isEmpty()) "在首页下达任务、运行流程或录制片段后，实际发生的每一步都会出现在这里。" else "换一个筛选条件查看其他记录。",
                )
            } else {
                grouped.forEach { (label, items) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.muted)
                        Spacer(Modifier.width(8.dp))
                        Text("${items.size} 条", fontFamily = MonoFamily, fontSize = 10.sp, color = DroidCueColors.muted)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items.forEach { item ->
                            HistoryRow(item = item, onClick = { ui.selectedId = item.id })
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    val selected = ui.selectedItem(history, historyEpoch)
    DcBottomSheet(
        visible = selected != null,
        onDismiss = { ui.selectedId = null },
        kicker = selected?.let { "${it.sourceLabel} · ${formatDateTime(it.createdAt)}" },
        title = selected?.title,
    ) {
        if (selected != null) {
            val segment = selected.segment
            if (selected.kind == RecordKind.LIVE && selected.session != null) {
                LiveSessionDetailContent(
                    item = selected,
                    onConvert = { draft ->
                        onEditWorkflow(draft, historyEpoch)
                        ui.selectedId = null
                    },
                    onSaveTaskRepairDraft = { task ->
                        if (saveRepairDraft(task.workflowId, task.workflowVersion, task.steps)) ui.selectedId = null
                    },
                    onDelete = {
                        if (historyAvailability != UiListAvailability.OK) {
                            vm.showToast("记录列表来自缓存或暂时不可用，请先重试加载后再删除")
                            return@LiveSessionDetailContent
                        }
                        val deleted = WorkflowUiActions.deleteHistoryRecord(
                            container.taskEngine, container.db, RecordKind.LIVE, selected.id, historyEpoch,
                        )
                        ui.selectedId = null
                        vm.refreshLists()
                        vm.showToast(if (deleted) "已删除实时记录及对应步骤、录制片段" else "记录未删除：数据已清除或本地存储暂不可用")
                    },
                    onToast = { vm.showToast(it) },
                )
            } else if (selected.kind == RecordKind.SEGMENT && segment != null) {
                SegmentDetailContent(
                    segment = segment,
                    onConvert = { draft ->
                        onEditWorkflow(draft, historyEpoch)
                        ui.selectedId = null
                    },
                    onDelete = {
                        if (historyAvailability != UiListAvailability.OK) {
                            vm.showToast("记录列表来自缓存或暂时不可用，请先重试加载后再删除")
                            return@SegmentDetailContent
                        }
                        val deleted = WorkflowUiActions.deleteHistoryRecord(
                            container.taskEngine, container.db, RecordKind.SEGMENT, selected.id, historyEpoch,
                        )
                        ui.selectedId = null
                        vm.refreshLists()
                        vm.showToast(if (deleted) "已删除片段" else "片段未删除：数据已清除或本地存储暂不可用")
                    },
                    onToast = { vm.showToast(it) },
                )
            } else {
                RecordDetailContent(
                    item = selected,
                    onSaveRepairDraft = if (
                        (selected.kind == RecordKind.RUN || selected.kind == RecordKind.TASK) &&
                        WorkflowVersionPolicy.canOfferRepairDraft(
                            selected.workflowId, selected.workflowVersion, selected.steps,
                        )
                    ) {
                        saveRepairDraft@{
                            if (saveRepairDraft(selected.workflowId, selected.workflowVersion, selected.steps)) {
                                ui.selectedId = null
                            }
                        }
                    } else {
                        null
                    },
                    onRepeat = {
                        val wfId = selected.workflowId
                        val version = selected.workflowVersion
                        if (wfId.isNullOrBlank() || version == null) {
                            vm.showToast("缺少流程快照，无法重放")
                            return@RecordDetailContent
                        }
                        // H14-03: carry the displayed history snapshot epoch; old-generation
                        // records can never borrow the current epoch and re-run.
                        val frozenEpoch = historyEpoch
                        if (container.taskEngine.currentDataEpoch() != frozenEpoch) {
                            vm.showToast("数据已清除或快照已过期，无法重放")
                            return@RecordDetailContent
                        }
                        val snapshotRead = runCatching {
                            container.taskEngine.withDataEpoch(frozenEpoch) {
                                container.db.readWorkflowVersion(wfId, version)
                            }
                        }
                        val snapshotFailure = snapshotRead.exceptionOrNull()
                        if (snapshotFailure != null) {
                            vm.showToast("读取流程失败：${snapshotFailure.message ?: snapshotFailure.javaClass.simpleName}")
                            return@RecordDetailContent
                        }
                        val snapshot = when (val read = snapshotRead.getOrNull()) {
                            is WorkflowReadResult.Found -> read.workflow
                            is WorkflowReadResult.Unavailable -> {
                                vm.showToast("读取流程失败：${read.error.message ?: "本地存储暂不可用"}")
                                return@RecordDetailContent
                            }
                            else -> null
                        }
                        if (snapshot == null) {
                            vm.showToast("缺少流程快照，无法重放")
                            return@RecordDetailContent
                        }
                        ui.manualSourceNote = "来源：记录 ${formatDateTime(selected.createdAt)}。立即执行，不创建或启用定时自动化，也不修改流程模板；每轮仍经过安全校验与确认。"
                        ui.manualWorkflowEpoch = frozenEpoch
                        ui.manualWorkflow = snapshot
                        ui.selectedId = null
                    },
                    onDelete = {
                        if (historyAvailability != UiListAvailability.OK) {
                            vm.showToast("记录列表来自缓存或暂时不可用，请先重试加载后再删除")
                            return@RecordDetailContent
                        }
                        val deleted = WorkflowUiActions.deleteHistoryRecord(
                            container.taskEngine, container.db, selected.kind, selected.id, historyEpoch,
                        )
                        ui.selectedId = null
                        vm.refreshLists()
                        vm.showToast(if (deleted) "已删除记录及对应步骤" else "记录未删除：数据已清除或本地存储暂不可用")
                    },
                )
            }
        }
    }

    val visibleManualWorkflow = ui.visibleManualWorkflow(historyEpoch)
    ManualRunSheet(
        visible = visibleManualWorkflow != null,
        workflow = visibleManualWorkflow,
        defaultMode = "count",
        defaultCount = 3,
        sourceNote = ui.manualSourceNote,
        onDismiss = { ui.manualWorkflow = null },
        onStart = start@{ spec ->
            val wf = ui.visibleManualWorkflow(historyEpoch)
            if (wf != null) {
                val manualEpoch = ui.manualWorkflowEpoch ?: historyEpoch
                // H19-09: recheck version snapshot readability at execution time; a corrupt/
                // unavailable store can never launch a stale open snapshot.
                val readResult = runCatching {
                    container.taskEngine.withDataEpoch(manualEpoch) {
                        container.db.readWorkflowVersion(wf.id, wf.version)
                    }
                }.getOrNull()
                when (readResult) {
                    is WorkflowReadResult.Found -> Unit
                    null -> {
                        ui.manualWorkflow = null
                        vm.showToast("数据已清除或本地存储暂时不可用，无法执行")
                        return@start
                    }
                    WorkflowReadResult.Missing, WorkflowReadResult.Corrupt -> {
                        ui.manualWorkflow = null
                        vm.showToast("流程快照已丢失或损坏，无法执行")
                        return@start
                    }
                    is WorkflowReadResult.Unavailable -> {
                        ui.manualWorkflow = null
                        vm.showToast("读取流程数据失败：${readResult.error.message ?: "本地存储暂不可用"}")
                        return@start
                    }
                }
                when (val result = container.workflowRunner.run(
                    wf, spec, triggerType = "manual", dataEpoch = manualEpoch,
                )) {
                    is RunStart.Started -> {
                        ui.manualWorkflow = null
                        vm.openRun()
                    }
                    is RunStart.Error -> vm.showToast(result.message)
                    is RunStart.Busy -> vm.showToast("当前有任务正在执行（${result.owner}），请稍后再试")
                }
            }
        },
    )
}

@Composable
private fun HistoryRow(item: RecordItem, onClick: () -> Unit) {
    val (label, tone) = if (item.kind == RecordKind.SEGMENT) {
        "片段" to PillTone.CUE
    } else {
        statusDisplay(item.status)
    }
    val (handlingLabel, handlingTone) = handlingDisplay(item.handling)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DroidCueColors.card)
            .border(1.dp, DroidCueColors.line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            formatClock(item.createdAt),
            fontFamily = MonoFamily,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = DroidCueColors.ink,
            modifier = Modifier.width(42.dp).padding(top = 1.dp),
        )
        Column(Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    item.title,
                    modifier = Modifier.weight(1f),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.kind == RecordKind.LIVE && item.recordings.isNotEmpty()) {
                    Pill("含录制 ${item.recordings.size}", PillTone.CUE)
                }
                Pill(label, tone)
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.width(56.dp)) {
                    Pill(handlingLabel, handlingTone)
                }
                Text(
                    "耗时 ${formatDuration(item.elapsedMs)}",
                    fontFamily = MonoFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink,
                    maxLines = 1,
                )
                Text(
                    buildString {
                        if (item.kind == RecordKind.LIVE) {
                            append("· ")
                            if (item.childTasks.isEmpty()) append("仅录制")
                            else append("${item.childTasks.size} 次指令")
                            append(" · ${item.steps.size} 步 · ${item.sourceLabel}")
                        } else {
                            append("· ${item.steps.size} 步 · ${item.sourceLabel}")
                            if (item.triggerLabel.isNotBlank()) append(" · ${item.triggerLabel}")
                        }
                    },
                    fontSize = 11.sp,
                    color = DroidCueColors.muted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun handlingDisplay(handling: String): Pair<String, PillTone> = when (handling) {
    "fast" -> "快速" to PillTone.NEUTRAL
    "ai" -> "AI" to PillTone.CUE
    "workflow" -> "流程" to PillTone.NEUTRAL
    "record" -> "录制" to PillTone.NEUTRAL
    "mixed" -> "混合" to PillTone.NEUTRAL
    else -> handling.ifBlank { "未知" } to PillTone.NEUTRAL
}

@Composable
private fun SegmentDetailContent(
    segment: RecordedSegment,
    onConvert: (WorkflowDefinition) -> Unit,
    onDelete: () -> Unit,
    onToast: (String) -> Unit,
) {
    var selectedSeqs by remember(segment.id) {
        mutableStateOf(segment.actions.filter { it.workflowStep != null }.map { it.seq }.toSet())
    }
    val selectedCount = segment.actions.count { it.workflowStep != null && it.seq in selectedSeqs }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Pill("片段", PillTone.CUE)
        Text(
            "${formatDateTime(segment.createdAt)} · ${segment.actions.size} 步 · 录制 ${formatDuration((segment.endedAt - segment.startedAt).coerceAtLeast(0))}",
            fontFamily = MonoFamily,
            fontSize = 11.sp,
            color = DroidCueColors.muted,
        )
    }
    Spacer(Modifier.height(12.dp))

    val instructions = segment.actions.map { it.instruction.trim() }.filter { it.isNotEmpty() }.distinct()
    if (instructions.isNotEmpty()) {
        SectionCard {
            Text("所属指令", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Spacer(Modifier.height(6.dp))
            instructions.forEachIndexed { index, text ->
                if (index > 0) Spacer(Modifier.height(6.dp))
                Text(text, fontSize = 13.sp, lineHeight = 20.sp, color = DroidCueColors.ink)
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    SegmentStepPicker(
        segment = segment,
        selectedSeqs = selectedSeqs,
        onToggle = { seq, checked ->
            selectedSeqs = if (checked) selectedSeqs + seq else selectedSeqs - seq
        },
    )
    Spacer(Modifier.height(12.dp))

    SectionCard(padding = PaddingValues(13.dp)) {
        SegmentConvertSection(
            selectedCount = selectedCount,
            onConvert = {
                val result = convertSegment(segment, selectedSeqs)
                val workflow = result.workflow
                if (workflow != null) {
                    onConvert(workflow)
                } else {
                    onToast(result.error ?: "所选步骤无法转换")
                }
            },
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextAction("删除片段", onClick = onDelete, color = DroidCueColors.danger)
        Text("仅保存步骤与文字，不保存截图与原始音频", fontSize = 10.sp, color = DroidCueColors.muted)
    }
}

@Composable
private fun SegmentStepPicker(
    segment: RecordedSegment,
    selectedSeqs: Set<Int>,
    onToggle: (seq: Int, checked: Boolean) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("选择要转为自动化的步骤", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
        Text("默认全选", fontSize = 11.sp, color = DroidCueColors.muted)
    }
    Spacer(Modifier.height(8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segment.actions.forEach { action ->
            val convertible = action.workflowStep != null
            val checked = action.seq in selectedSeqs
            val shape = RoundedCornerShape(14.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(DroidCueColors.paper.copy(alpha = 0.55f))
                    .border(1.dp, DroidCueColors.line, shape)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { next -> if (convertible) onToggle(action.seq, next) },
                    enabled = convertible,
                )
                Text("${action.seq}.", fontFamily = MonoFamily, fontSize = 12.sp, color = DroidCueColors.muted)
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        action.summary.ifBlank { action.workflowStep?.displayTitle ?: "步骤" },
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.Medium,
                        color = DroidCueColors.ink,
                    )
                    Text(
                        if (convertible) "动作类型：${action.workflowStep?.type}" else "该步骤不可转为自动化",
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        color = DroidCueColors.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun SegmentConvertSection(
    selectedCount: Int,
    onConvert: () -> Unit,
) {
    PrimaryButton(
        text = "转为自动化（$selectedCount 步）",
        onClick = onConvert,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(6.dp))
    Text(
        "确定性转换，不调用 AI；将打开流程编辑器，确认保存后才入库。草案默认不启用、不授予风险权限。",
        fontSize = 11.sp,
        lineHeight = 17.sp,
        color = DroidCueColors.muted,
    )
}

@Composable
private fun LiveSessionDetailContent(
    item: RecordItem,
    onConvert: (WorkflowDefinition) -> Unit,
    onDelete: () -> Unit,
    onToast: (String) -> Unit,
    onSaveTaskRepairDraft: (TaskRecord) -> Unit = {},
) {
    val (label, tone) = statusDisplay(item.status)
    val (handlingLabel, _) = handlingDisplay(item.handling)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.width(66.dp)) {
            Pill(label, tone)
        }
        Text(
            "${formatDateTime(item.createdAt)} · ${handlingLabel} · 耗时 ${formatDuration(item.elapsedMs)}",
            fontFamily = MonoFamily,
            fontSize = 11.sp,
            color = DroidCueColors.muted,
        )
    }
    Spacer(Modifier.height(6.dp))
    Text(
        buildString {
            append("${item.childTasks.size} 次指令 · ${item.steps.size} 步")
            if (item.recordings.isNotEmpty()) append(" · 含录制 ${item.recordings.size} 段")
            append(" · ${item.sourceLabel}")
        },
        fontFamily = MonoFamily,
        fontSize = 11.sp,
        color = DroidCueColors.muted,
    )
    Spacer(Modifier.height(12.dp))

    if (item.recordings.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("录制片段", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Text("${item.recordings.size} 段 · 可转为自动化", fontSize = 11.sp, color = DroidCueColors.muted)
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item.recordings.forEachIndexed { index, segment ->
                LiveRecordingCard(
                    index = index + 1,
                    segment = segment,
                    onConvert = onConvert,
                    onToast = onToast,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (item.status == TaskStatus.CANCELLED) {
        NoticeCard(
            title = "已终止",
            text = (item.summary?.takeIf { it.isNotBlank() }
                ?: ((item.cancelReason?.let { TaskEngine.cancelReasonLabel(it) } ?: "已结束") +
                    "。会话内已发出的单次操作可能已完成，后续步骤不再执行。")),
            tone = PillTone.NEUTRAL,
        )
        Spacer(Modifier.height(12.dp))
    }
    if (item.status == TaskStatus.FAILED) {
        val lastError = item.childTasks.lastOrNull { it.status == TaskStatus.FAILED }?.error
            ?: item.childTasks.lastOrNull { it.status == TaskStatus.FAILED }?.resultSummary
            ?: "会话内指令均未成功，展开以下记录查看失败原因"
        NoticeCard(title = "失败原因", text = lastError, tone = PillTone.DANGER)
        Spacer(Modifier.height(12.dp))
    }

    if (item.childTasks.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("指令记录", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Text("${item.childTasks.size} 次", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.muted)
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item.childTasks.forEachIndexed { index, task ->
                LiveTaskBlock(
                    index = index + 1,
                    task = task,
                    onSaveRepairDraft = if (
                        WorkflowVersionPolicy.canOfferRepairDraft(task.workflowId, task.workflowVersion, task.steps)
                    ) {
                        { onSaveTaskRepairDraft(task) }
                    } else {
                        null
                    },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    } else {
        NoticeCard(text = "本次实时会话没有执行动作步骤。", tone = PillTone.NEUTRAL)
        Spacer(Modifier.height(12.dp))
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextAction("删除记录", onClick = onDelete, color = DroidCueColors.danger)
        Text("仅保存步骤与文字，不保存截图与原始音频", fontSize = 10.sp, color = DroidCueColors.muted)
    }
}

@Composable
private fun LiveRecordingCard(
    index: Int,
    segment: RecordedSegment,
    onConvert: (WorkflowDefinition) -> Unit,
    onToast: (String) -> Unit,
) {
    var expanded by remember(segment.id) { mutableStateOf(true) }
    var selectedSeqs by remember(segment.id) {
        mutableStateOf(segment.actions.filter { it.workflowStep != null }.map { it.seq }.toSet())
    }
    val selectedCount = segment.actions.count { it.workflowStep != null && it.seq in selectedSeqs }
    SectionCard(padding = PaddingValues(13.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Pill("录制 $index", PillTone.CUE)
            Column(Modifier.weight(1f)) {
                Text(
                    segment.title.ifBlank { "实时录制" },
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${formatClock(segment.createdAt)} · ${segment.actions.size} 步 · 时长 ${formatDuration((segment.endedAt - segment.startedAt).coerceAtLeast(0))}",
                    fontFamily = MonoFamily,
                    fontSize = 10.sp,
                    color = DroidCueColors.muted,
                )
            }
            TextAction(if (expanded) "收起" else "展开", onClick = { expanded = !expanded })
        }
        if (segment.instruction.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                segment.instruction,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = DroidCueColors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(10.dp))
            SegmentStepPicker(
                segment = segment,
                selectedSeqs = selectedSeqs,
                onToggle = { seq, checked ->
                    selectedSeqs = if (checked) selectedSeqs + seq else selectedSeqs - seq
                },
            )
            Spacer(Modifier.height(10.dp))
            SegmentConvertSection(
                selectedCount = selectedCount,
                onConvert = {
                    val result = convertSegment(segment, selectedSeqs)
                    val workflow = result.workflow
                    if (workflow != null) {
                        onConvert(workflow)
                    } else {
                        onToast(result.error ?: "所选步骤无法转换")
                    }
                },
            )
        }
    }
}

@Composable
private fun LiveTaskBlock(
    index: Int,
    task: TaskRecord,
    onSaveRepairDraft: (() -> Unit)? = null,
) {
    val (label, tone) = statusDisplay(task.status)
    val (handlingLabel, handlingTone) = handlingDisplay(task.handling)
    val elapsedMs = ((task.finishedAt ?: task.startedAt ?: task.createdAt) - (task.startedAt ?: task.createdAt)).coerceAtLeast(0)
    val transcriptLines = task.voiceTranscripts.filter { line ->
        line.kind != "instruction" || line.text.trim() != task.instruction.trim()
    }
    SectionCard(padding = PaddingValues(13.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "#$index",
                fontFamily = MonoFamily,
                fontSize = 11.sp,
                color = DroidCueColors.muted,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    task.instruction,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.ink,
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill(handlingLabel, handlingTone)
                    Text(
                        "耗时 ${formatDuration(elapsedMs)} · ${task.steps.size} 步",
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        color = DroidCueColors.muted,
                    )
                }
            }
            Pill(label, tone)
        }
        if (transcriptLines.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                transcriptLines.forEach { line ->
                    val (kindLabel, kindTone) = when (line.kind) {
                        "append" -> "追加指令" to PillTone.INK
                        "stop" -> "终止指令" to PillTone.DANGER
                        "pause" -> "暂停指令" to PillTone.WARN
                        "resume" -> "继续指令" to PillTone.CUE
                        "confirm" -> "确认" to PillTone.CUE
                        else -> "指令" to PillTone.NEUTRAL
                    }
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.width(64.dp)) {
                            Pill(kindLabel, kindTone)
                        }
                        Text(
                            line.text,
                            modifier = Modifier.weight(1f),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = DroidCueColors.ink,
                        )
                    }
                }
            }
        }
        if (task.steps.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                task.steps.forEach { step -> TraceStepCard(step) }
            }
        } else {
            Spacer(Modifier.height(6.dp))
            Text("本次没有执行步骤", fontSize = 11.sp, color = DroidCueColors.muted)
        }
        if (task.status == TaskStatus.FAILED || task.status == TaskStatus.NEEDS_USER) {
            val message = task.error ?: task.resultSummary
            if (!message.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    message,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = if (task.status == TaskStatus.FAILED) DroidCueColors.danger else DroidCueColors.amber,
                )
            }
        }
        if (task.status == TaskStatus.CANCELLED) {
            Spacer(Modifier.height(4.dp))
            Text(
                task.resultSummary?.takeIf { it.isNotBlank() }
                    ?: task.cancelReason?.let { TaskEngine.cancelReasonLabel(it) }
                    ?: "已终止",
                fontSize = 11.sp,
                color = DroidCueColors.muted,
            )
        }
        if (onSaveRepairDraft != null) {
            Spacer(Modifier.height(8.dp))
            PrimaryButton("将修复另存为草稿", onClick = onSaveRepairDraft, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun RecordDetailContent(
    item: RecordItem,
    onRepeat: () -> Unit,
    onDelete: () -> Unit,
    onSaveRepairDraft: (() -> Unit)? = null,
) {
    val (label, tone) = statusDisplay(item.status)
    val (handlingLabel, _) = handlingDisplay(item.handling)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.width(66.dp)) {
            Pill(label, tone)
        }
        Text(
            "${formatDateTime(item.createdAt)} · ${handlingLabel} · 耗时 ${formatDuration(item.elapsedMs)}",
            fontFamily = MonoFamily,
            fontSize = 11.sp,
            color = DroidCueColors.muted,
        )
    }
    Spacer(Modifier.height(12.dp))

    if (item.steps.isEmpty()) {
        NoticeCard(text = "本次操作没有记录到动作步骤。", tone = PillTone.NEUTRAL)
        Spacer(Modifier.height(12.dp))
    }

    if (item.voiceTranscripts.isNotEmpty()) {
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("语音指令", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                Text("原始音频不保存", fontSize = 11.sp, color = DroidCueColors.muted)
            }
            Spacer(Modifier.height(8.dp))
            item.voiceTranscripts.forEach { line ->
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val (kindLabel, kindTone) = when (line.kind) {
                        "stop" -> "终止指令" to PillTone.DANGER
                        "append" -> "追加指令" to PillTone.INK
                        "pause" -> "暂停指令" to PillTone.WARN
                        "resume" -> "继续指令" to PillTone.CUE
                        else -> "指令" to PillTone.NEUTRAL
                    }
                    Box(Modifier.width(78.dp)) {
                        Pill(kindLabel, kindTone)
                    }
                    Text(line.text, modifier = Modifier.weight(1f), fontSize = 13.sp, lineHeight = 20.sp, color = DroidCueColors.ink)
                }
                Spacer(Modifier.height(6.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    if (item.status == TaskStatus.CANCELLED) {
        NoticeCard(
            title = "已终止",
            text = item.summary?.takeIf { it.isNotBlank() }
                ?: ((item.cancelReason?.let { dev.droidcue.app.task.TaskEngine.cancelReasonLabel(it) } ?: "已终止") +
                    "。已发出的单次手势可能已完成，后续步骤不再执行。"),
            tone = PillTone.NEUTRAL,
        )
        Spacer(Modifier.height(12.dp))
    }
    if (item.status == TaskStatus.FAILED || item.status == TaskStatus.NEEDS_USER) {
        NoticeCard(
            title = if (item.status == TaskStatus.NEEDS_USER) "需要你处理" else "失败原因",
            text = buildString {
                append(item.error ?: "执行未完成")
                if (!item.errorCode.isNullOrBlank()) append("\n错误码：${item.errorCode}")
            },
            tone = if (item.status == TaskStatus.NEEDS_USER) PillTone.WARN else PillTone.DANGER,
        )
        Spacer(Modifier.height(12.dp))
    }
    if (item.status == TaskStatus.SUCCEEDED || item.status == TaskStatus.DONE_UNVERIFIED) {
        NoticeCard(
            title = if (item.status == TaskStatus.SUCCEEDED) "已完成并回读验证" else "已执行",
            text = item.error
                ?: item.steps.lastOrNull()?.postcheck?.ifBlank { null }
                ?: item.steps.lastOrNull()?.actionSummary?.let { "已执行：$it" }
                ?: "操作已执行",
            tone = PillTone.SUCCESS,
        )
        Spacer(Modifier.height(12.dp))
    }

    if (item.kind == RecordKind.RUN) {
        SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(13.dp)) {
            Text(item.triggerLabel.ifBlank { "自动化" }, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink)
            Spacer(Modifier.height(3.dp))
            Text("正常执行按保存步骤确定性重放，不调用 AI；步骤来源与重复迭代见下方实际步骤。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
        }
        Spacer(Modifier.height(12.dp))
    }

    if ((item.kind == RecordKind.RUN || item.kind == RecordKind.TASK) && onSaveRepairDraft != null) {
        SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(13.dp)) {
            PrimaryButton("将修复另存为草稿", onClick = onSaveRepairDraft, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Text(
                "基于原流程的确定性步骤，把失败步骤替换为本次 AI 修复动作生成新草案（严格读取该记录保存时的流程内容；不覆盖原流程、不自动启用、不授予风险权限）。",
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.muted,
            )
        }
        Spacer(Modifier.height(12.dp))
    }


    if (!item.exploreTree.isNullOrBlank()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("探索路径", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Text("已访问界面与尝试分支", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.muted)
        }
        Spacer(Modifier.height(8.dp))
        SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(13.dp)) {
            Text(
                item.exploreTree,
                fontFamily = MonoFamily,
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.inkSoft,
            )
        }
        Spacer(Modifier.height(12.dp))
    }

    if (item.steps.isNotEmpty()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("实际步骤流", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Text("${item.steps.size} 步", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.muted)
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item.steps.forEach { step -> TraceStepCard(step) }
        }
        Spacer(Modifier.height(12.dp))
    }

    if (item.workflowId != null && item.workflowVersion != null && item.kind == RecordKind.RUN) {
        SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(13.dp)) {
            PrimaryButton("重复执行…", onClick = onRepeat, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Text(
                "按已保存的流程立即重放，不创建或启用定时自动化、不改模板；每轮仍需手动确认高风险动作。",
                fontSize = 11.sp,
                lineHeight = 17.sp,
                color = DroidCueColors.muted,
            )
        }
        Spacer(Modifier.height(12.dp))
    } else if (item.kind != RecordKind.RUN && item.workflowId != null && item.workflowVersion != null) {
        Text(
            "按名运行的流程任务记录绑定运行时的流程内容；不提供确定性重复执行，修复完成后可另存为草稿。",
            fontSize = 11.sp,
            lineHeight = 17.sp,
            color = DroidCueColors.muted,
        )
        Spacer(Modifier.height(12.dp))
    } else {
        Text(
            "普通 AI / 语音 / MCP 任务记录没有绑定流程，不提供确定性重复执行；可重新下达任务，后续版本支持固化为自动化。",
            fontSize = 11.sp,
            lineHeight = 17.sp,
            color = DroidCueColors.muted,
        )
        Spacer(Modifier.height(12.dp))
    }

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextAction("删除记录", onClick = onDelete, color = DroidCueColors.danger)
        Text("仅保存步骤与文字，不保存截图与原始音频", fontSize = 10.sp, color = DroidCueColors.muted)
    }
}
