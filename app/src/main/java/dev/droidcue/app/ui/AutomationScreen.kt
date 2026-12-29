package dev.droidcue.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.data.WorkflowReadResult
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.i18n.UiText
import dev.droidcue.app.provider.ModelException
import dev.droidcue.app.workflow.RunStart
import dev.droidcue.app.workflow.WorkflowConstraintPolicy
import dev.droidcue.app.workflow.WorkflowFallbackPolicy
import dev.droidcue.app.workflow.WorkflowScheduler
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

@Composable
fun AutomationScreen(
    vm: AppViewModel,
    openWorkflowId: String?,
    onWorkflowOpened: () -> Unit,
    onEditWorkflow: (WorkflowDefinition, Long) -> Unit,
) {
    val context = LocalContext.current
    val container = vm.container
    val scope = rememberCoroutineScope()
    // M16-03: consume the unified epoch+list+failure state and reject any snapshot whose epoch
    // is not the active generation (never display or operate on old-generation workflows).
    val uiState = vm.uiState.collectAsStateWithLifecycle().value
    val activeEpoch = uiState.epoch
    val workflowsSnapshot = uiState.workflows.takeIf { it.epoch == activeEpoch }
        ?: WorkflowsSnapshot(activeEpoch, emptyList())
    val workflows = workflowsSnapshot.workflows
    val workflowsEpoch = activeEpoch
    val readFailure = uiState.readFailure?.takeIf { it.epoch == activeEpoch }
    val workflowAvailability = workflowListAvailability(workflowsSnapshot, readFailure)
    val recorderState = container.workflowRecorder.state.collectAsStateWithLifecycle().value

    // H14-03 residual: every local sheet/draft/selection belongs to the snapshot epoch and is
    // recreated when a clear-all-data advances the generation.
    val ui = remember(workflowsEpoch) { AutomationScreenState(workflowsEpoch) }
    // H19-09: storage failure/cache change revokes any already-open storage-dependent action
    // (manual-run sheet/trigger sheet/delete confirm/lock verification).
    LaunchedEffect(workflowAvailability, workflowsEpoch) {
        if (workflowAvailability != UiListAvailability.OK) {
            ui.manualWorkflow = null
            ui.triggerEditingFor = null
            ui.confirmDeleteFor = null
            ui.showLockSheet = false
            ui.pendingLockEnableFor = null
            ui.pendingLockEnableEpoch = 0L
        }
    }

    LaunchedEffect(openWorkflowId, workflows, workflowsEpoch) {
        if (openWorkflowId != null && workflows.any { it.id == openWorkflowId }) {
            ui.selectedWorkflowId = openWorkflowId
            onWorkflowOpened()
        }
    }

    val selected = ui.selectedWorkflow(workflows, workflowsEpoch)
    var detailNotice by remember(workflowsEpoch) { mutableStateOf<String?>(null) }
    LaunchedEffect(ui.selectedWorkflowId) { detailNotice = null }
    val enabledCount = workflows.count { it.enabled }
    val nextRun = workflows.filter { it.enabled && it.trigger.type == "schedule" }
        .mapNotNull { wf -> WorkflowScheduler.nextTriggerMillis(wf.trigger, System.currentTimeMillis()) }
        .minOrNull()

    // H14-03/M14-07: every update carries the source snapshot epoch; DB save and scheduler
    // results stay separate so the toast never contradicts what was persisted.
    fun updateWorkflow(
        updated: WorkflowDefinition,
        epoch: Long = workflowsEpoch,
        schedule: Boolean = true,
    ): WorkflowSaveOutcome {
        // M18-06: stale-cache/unavailable workflow storage must not accept mutations.
        if (workflowAvailability != UiListAvailability.OK) {
            val message = "流程列表来自缓存或暂时不可用，请先重试加载后再修改"
            vm.showToast(message)
            return WorkflowSaveOutcome(saved = false, scheduled = null, error = message)
        }
        val outcome = WorkflowUiActions.saveWorkflow(
            barrier = container.taskEngine,
            db = container.db,
            scheduler = container.scheduler,
            workflow = updated,
            epoch = epoch,
            schedule = schedule,
        )
        if (!outcome.saved) {
            vm.showToast(outcome.error ?: "数据已清除或快照已过期，本次操作未保存")
            vm.refreshLists()
            return outcome
        }
        if (outcome.schedulePending) {
            vm.showToast(outcome.error ?: "流程已保存，但定时排程尚未生效，请稍后重试")
        }
        vm.refreshLists()
        return outcome
    }

    fun toggleWorkflow(
        wf: WorkflowDefinition,
        checked: Boolean,
        epoch: Long,
        inlineFeedback: ((String) -> Unit)? = null,
    ) {
        fun notify(message: String) {
            if (inlineFeedback != null) inlineFeedback(message) else vm.showToast(message)
        }
        if (workflowAvailability != UiListAvailability.OK) {
            notify("流程列表来自缓存或暂时不可用，请先重试加载后再修改")
            return
        }
        when {
            checked && wf.draft -> {
                notify("这是草案，请先审阅并点「保存流程」")
                ui.selectedWorkflowId = wf.id
            }
            checked && wf.steps.isEmpty() -> notify("流程还没有步骤，无法启用")
            checked && wf.trigger.type != "schedule" -> {
                notify("请先设置触发时间，再启用自动化")
                ui.selectedWorkflowId = wf.id
            }
            else -> {
                val updated = wf.copy(enabled = checked, updatedAt = System.currentTimeMillis())
                if (checked && wf.draft) return
                val outcome = updateWorkflow(updated, epoch)
                if (!outcome.fullyApplied) {
                    // updateWorkflow already toasted the persistence error; mirror it inline when
                    // the detail sheet's own dialog window hides the app-level toast.
                    if (inlineFeedback != null) {
                        inlineFeedback(outcome.error ?: "数据已清除或快照已过期，本次操作未保存")
                    }
                    return
                }
                if (checked) {
                    val nextText = container.scheduler.nextRunText(updated)
                    notify("已启用「${wf.name}」" + (nextText?.let { "，下次触发 $it" } ?: ""))
                } else {
                    notify("已停用「${wf.name}」")
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DroidCueColors.surface)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("自动化", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                SecondaryButton("＋ 新建", onClick = { ui.showNewSheet = true }, height = 40.dp)
            }
            Spacer(Modifier.height(4.dp))
            Text("固化成流程后按步骤确定性重放；也可手动立即执行或重复执行。", fontSize = 12.sp, color = DroidCueColors.muted)
            Spacer(Modifier.height(14.dp))

            // Ledger summary
            SectionCard(background = DroidCueColors.paper.copy(alpha = 0.7f), border = DroidCueColors.line) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("已启用流程", fontSize = 12.sp, color = DroidCueColors.muted)
                        Spacer(Modifier.height(2.dp))
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("$enabledCount", fontFamily = MonoFamily, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                            Text("/ ${workflows.size} 个流程", fontSize = 12.sp, color = DroidCueColors.muted, modifier = Modifier.padding(bottom = 6.dp))
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("下次触发", fontSize = 12.sp, color = DroidCueColors.muted)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            nextRun?.let { formatDateTime(it) } ?: "—",
                            fontFamily = MonoFamily,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.ink,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    if (enabledCount == 0) "还没有启用定时流程；任何流程都可从详情手动立即执行，不需要先设置触发器。" else "到点触发；锁屏时仅开启了「锁屏时自动解锁」的本地定时流程会尝试解锁一次。",
                    fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
                )
            }
            Spacer(Modifier.height(16.dp))

            // M14-06/H14-03: subscribe to read failure; unavailable new-generation reads never
            // expose old clickable workflow snapshots, and users can retry or see stale cache.
            if (workflowAvailability == UiListAvailability.STALE_CACHE) {
                Spacer(Modifier.height(10.dp))
                NoticeCard(
                    text = "流程列表刷新失败，显示上次缓存（同一数据代次）：${readFailure?.workflowsError ?: "未知错误"}",
                    tone = PillTone.WARN,
                )
                Spacer(Modifier.height(6.dp))
                SecondaryButton("重试加载", onClick = { vm.refreshLists() }, height = 38.dp)
                Spacer(Modifier.height(6.dp))
            }
            if (workflowAvailability == UiListAvailability.UNAVAILABLE) {
                val errorText = readFailure?.workflowsError ?: "未知错误"
                NoticeCard(
                    text = "流程列表加载失败，当前数据代次不可用：$errorText。请重试加载。",
                    tone = PillTone.DANGER,
                )
                Spacer(Modifier.height(8.dp))
                PrimaryButton("重试加载", onClick = { vm.refreshLists() }, height = 40.dp)
            } else if (workflows.isEmpty()) {
                EmptyState(
                    title = "还没有自动化流程",
                    body = "从「＋ 新建」开始：输入一句自动化语句让模型生成草案，或手动操作一遍并录制成流程。\n草案不会自动启用。",
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    workflows.forEach { wf ->
                        WorkflowLedgerCard(
                            wf = wf,
                            enabled = workflowAvailability == UiListAvailability.OK,
                            onClick = { ui.selectedWorkflowId = wf.id },
                            onToggle = { checked -> toggleWorkflow(wf, checked, workflowsEpoch) },
                        )
                    }
                }
            }
            if (recorderState.message != null && !recorderState.active) {
                Spacer(Modifier.height(12.dp))
                NoticeCard(
                    text = recorderState.message!!,
                    tone = if (recorderState.aborted) PillTone.DANGER else PillTone.NEUTRAL,
                )
            }
            Spacer(Modifier.height(20.dp))
        }
    }

    // New automation entry
    DcBottomSheet(
        visible = ui.dataEpoch == workflowsEpoch && ui.showNewSheet,
        onDismiss = { ui.showNewSheet = false },
        kicker = "新建自动化",
        title = "选择创建方式",
    ) {
        NoticeCard(text = "两种方式生成的都是草案：不会自动启用，也不会自动授予高风险权限。保存与启用前需要你审阅、编辑并试运行。", tone = PillTone.NEUTRAL)
        Spacer(Modifier.height(14.dp))
        CreateOptionCard(
            title = "输入自动化语句",
            description = "用一句话描述要做什么，由云端模型生成带步骤与触发的草案（例如「每天 22:30 开启勿扰并设好明早 6:40 闹钟」）。",
            onClick = {
                ui.showNewSheet = false
                ui.genError = null
                ui.showStatementSheet = true
            },
        )
        Spacer(Modifier.height(10.dp))
        CreateOptionCard(
            title = "录制操作",
            description = "切换到真实 App 手动走一遍。只记录无障碍语义动作，不保存视频与截图，不记录密码/验证码；遇到微信立即终止录制。",
            onClick = {
                val ok = container.workflowRecorder.start()
                if (ok) {
                    ui.showNewSheet = false
                    vm.showToast("录制已开始：请切换到要操作的 App；从通知栏「结束录制」完成")
                    findActivity(context)?.moveTaskToBack(true)
                } else {
                    vm.showToast(container.workflowRecorder.state.value.message ?: "无法开始录制，请先开启无障碍服务")
                }
            },
        )
        Spacer(Modifier.height(8.dp))
        Text("录制最长 10 分钟；硬保护 App（微信）立即终止；普通敏感 App 自动暂停录制。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
    }

    // Statement creation sheet
    val statementSheetVisible = ui.dataEpoch == workflowsEpoch && ui.showStatementSheet
    DcBottomSheet(
        visible = statementSheetVisible,
        onDismiss = { if (!ui.generating) ui.showStatementSheet = false },
        kicker = "生成草案 · 不自动启用",
        title = "输入自动化语句",
    ) {
        DcTextField(
            value = if (ui.dataEpoch == workflowsEpoch) ui.statement else "",
            onValueChange = { ui.statement = it; ui.genError = null },
            placeholder = "例如：每天 22:30 开启勿扰并设明早 6:40 闹钟",
            singleLine = false,
            maxLines = 4,
            enabled = !ui.generating,
        )
        Spacer(Modifier.height(10.dp))
        FieldLabel("示例")
        Spacer(Modifier.height(6.dp))
        HorizontalChipRow {
            listOf(
                "每天 22:30 开启勿扰模式并设好明早 6:40 闹钟",
                "每天 8:00 打开设置查看电池用量",
                "工作日 7:30 打开时钟查看闹钟",
            ).forEach { sample ->
                ChipButton(sample.take(18) + "…", onClick = { ui.statement = sample; ui.genError = null })
            }
        }
        Spacer(Modifier.height(12.dp))
        NoticeCard(
            text = "生成的是草案，不会自动启用或自动授予高风险权限；涉及微信（com.tencent.mm）的步骤会被拒绝。模型不可用或断网时不会生成伪流程。",
            tone = PillTone.WARN,
        )
        if (ui.genError != null) {
            Spacer(Modifier.height(10.dp))
            NoticeCard(text = ui.genError!!, tone = PillTone.DANGER)
        }
        Spacer(Modifier.height(14.dp))
        SheetButtonsRow(
            left = { mod -> SecondaryButton("取消", onClick = { if (!ui.generating) ui.showStatementSheet = false }, modifier = mod, enabled = !ui.generating) },
            right = { mod ->
                PrimaryButton(
                    text = if (ui.generating) "生成中…" else "生成草案",
                    enabled = !ui.generating && ui.statement.isNotBlank(),
                    onClick = {
                        if (ui.generating) return@PrimaryButton
                        val text = ui.statement.trim()
                        if (text.isBlank()) {
                            ui.genError = "请先输入自动化执行语句"
                            return@PrimaryButton
                        }
                        val generationUi = ui
                        generationUi.generating = true
                        generationUi.genError = null
                        val generateEpoch = workflowsEpoch
                        if (container.taskEngine.currentDataEpoch() != generateEpoch) {
                            generationUi.generating = false
                            generationUi.genError = "数据已清除或快照已过期，草案未生成"
                            return@PrimaryButton
                        }
                        scope.launch {
                            val result = runCatching { container.workflowDraftGenerator.generate(text) }
                            // H14-03 residual: a cleared generation discards the old-generation
                            // generation result/error instead of writing into new UI state.
                            if (container.taskEngine.currentDataEpoch() != generateEpoch) return@launch
                            generationUi.generating = false
                            result.onSuccess { draft ->
                                val outcome = WorkflowUiActions.saveWorkflow(
                                    barrier = container.taskEngine,
                                    db = container.db,
                                    scheduler = container.scheduler,
                                    workflow = draft,
                                    epoch = generateEpoch,
                                    schedule = false,
                                )
                                vm.refreshLists()
                                if (container.taskEngine.currentDataEpoch() != generateEpoch) return@onSuccess
                                if (!outcome.saved) {
                                    generationUi.genError = outcome.error ?: "数据已清除或快照已过期，草案未保存"
                                    return@onSuccess
                                }
                                generationUi.statement = ""
                                generationUi.showStatementSheet = false
                                generationUi.selectedWorkflowId = draft.id
                                vm.showToast("已生成草案「${draft.name}」；未自动启用，请审阅步骤与触发")
                            }.onFailure { e ->
                                generationUi.genError = (e as? ModelException)?.message ?: e.message ?: "生成失败，请检查模型配置或网络"
                            }
                        }
                    },
                    modifier = mod,
                )
            },
        )
        Spacer(Modifier.height(4.dp))
        Text("API Key 在「设置 → 模型」配置；请求只发送给你配置的供应商。", modifier = Modifier.fillMaxWidth(), fontSize = 11.sp, color = DroidCueColors.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }

    // Workflow detail sheet
    DcBottomSheet(
        visible = selected != null,
        onDismiss = { ui.selectedWorkflowId = null },
        kicker = selected?.let { wf ->
            when (wf.source) {
                "statement" -> "语句生成"
                "record" -> "录制生成"
                else -> "手动创建"
            }
        },
        title = selected?.name,
        header = if (selected != null) {
            {
                DetailEnableSwitch(
                    checked = selected.enabled,
                    onCheckedChange = { checked ->
                        toggleWorkflow(selected, checked, workflowsEpoch) { detailNotice = it }
                    },
                )
            }
        } else null,
        footer = if (selected != null) {
            {
                WorkflowDetailActions(
                    wf = selected,
                    onEdit = { onEditWorkflow(selected, workflowsEpoch) },
                    onStartManual = { defaultMode ->
                        ui.manualSourceNote = "来源：自动化详情。立即执行，不创建或启用定时自动化，也不修改流程模板；每轮仍经过安全校验与确认。"
                        // H12-01: carry the snapshot epoch paired with the displayed workflow.
                        ui.manualWorkflowEpoch = workflowsEpoch
                        ui.manualWorkflow = selected
                        ui.manualDefaultMode = defaultMode
                    },
                    onSaveDraft = {
                        val saved = selected.copy(draft = false, enabled = false, updatedAt = System.currentTimeMillis())
                        if (updateWorkflow(saved, workflowsEpoch).fullyApplied) {
                            vm.showToast("流程已保存并保持停用；设置触发时间后可在列表开启")
                        }
                    },
                )
            }
        } else null,
    ) {
        if (selected != null) {
            WorkflowDetailContent(
                wf = selected,
                notice = detailNotice,
                onToggleLocked = { checked ->
                    if (checked && !container.lockCredentialManager.hasCredential()) {
                        ui.pendingLockEnableFor = selected.id
                        ui.pendingLockEnableEpoch = workflowsEpoch
                        ui.showLockSheet = true
                    } else {
                        if (updateWorkflow(
                                dev.droidcue.app.workflow.WorkflowVersionPolicy.withUpdatedPolicy(
                                    selected, selected.policy.copy(allowLockedRun = checked),
                                ),
                                workflowsEpoch,
                            ).fullyApplied
                        ) {
                            vm.showToast(if (checked) "已开启本流程「锁屏时自动解锁」" else "已关闭锁屏自动解锁")
                        }
                    }
                },
                onUpdatePolicy = { updatedPolicy ->
                    updateWorkflow(
                        dev.droidcue.app.workflow.WorkflowVersionPolicy.withUpdatedPolicy(selected, updatedPolicy),
                        workflowsEpoch,
                    )
                },
                onEditTrigger = { ui.triggerEditingFor = selected.id },
                onDelete = { ui.confirmDeleteFor = selected.id },
                hasCredential = container.lockCredentialManager.hasCredential(),
                credentialLabel = container.lockCredentialManager.typeLabel(),
            )
        }
    }

    val visibleManualWorkflow = ui.visibleManualWorkflow(workflowsEpoch)
    ManualRunSheet(
        visible = visibleManualWorkflow != null,
        workflow = visibleManualWorkflow,
        defaultMode = ui.manualDefaultMode,
        defaultCount = 3,
        sourceNote = ui.manualSourceNote,
        onDismiss = { ui.manualWorkflow = null },
        onStart = start@{ spec ->
            val wf = ui.visibleManualWorkflow(workflowsEpoch)
            if (wf != null) {
                // H19-09: re-check the cache availability and re-read the authoritative persisted
                // workflow at execution time; an old open snapshot cannot enter runner.run().
                if (workflowAvailability != UiListAvailability.OK) {
                    ui.manualWorkflow = null
                    vm.showToast("流程列表来自缓存或暂时不可用，请先重试加载后再执行")
                    return@start
                }
                val readResult = runCatching {
                    container.taskEngine.withDataEpoch(ui.manualWorkflowEpoch) {
                        container.db.readWorkflow(wf.id)
                    }
                }.getOrNull()
                val fresh = when (readResult) {
                    is WorkflowReadResult.Found -> readResult.workflow
                    null -> {
                        ui.manualWorkflow = null
                        vm.showToast("数据已清除或本地存储暂时不可用，无法执行")
                        return@start
                    }
                    WorkflowReadResult.Missing, WorkflowReadResult.Corrupt -> {
                        ui.manualWorkflow = null
                        vm.showToast("流程已删除或数据损坏，无法执行")
                        return@start
                    }
                    is WorkflowReadResult.Unavailable -> {
                        ui.manualWorkflow = null
                        vm.showToast("读取流程失败：${readResult.error.message ?: "本地存储暂不可用"}")
                        return@start
                    }
                }
                if (fresh.version != wf.version || fresh.updatedAt != wf.updatedAt) {
                    ui.manualWorkflow = null
                    vm.showToast("流程已更新，请重新打开后再执行")
                    return@start
                }
                when (val result = container.workflowRunner.run(
                    fresh, spec, triggerType = "manual", dataEpoch = ui.manualWorkflowEpoch,
                )) {
                    is RunStart.Started -> {
                        ui.manualWorkflow = null
                        ui.selectedWorkflowId = null
                        vm.openRun()
                    }
                    is RunStart.Error -> vm.showToast(result.message)
                    is RunStart.Busy -> vm.showToast("当前有任务正在执行（${result.owner}），请稍后再试")
                }
            }
        },
    )

    LockCredentialSheet(
        visible = ui.dataEpoch == workflowsEpoch && ui.showLockSheet,
        vm = vm,
        onDismiss = {
            ui.showLockSheet = false
            ui.pendingLockEnableFor = null
        },
        onSaved = {
            ui.showLockSheet = false
            val pendingId = ui.pendingLockEnableFor
            val pendingEpoch = ui.pendingLockEnableEpoch
            ui.pendingLockEnableFor = null
            if (pendingId != null) {
                // H14-03: use the snapshot epoch captured when the sheet opened; never re-read
                // the current generation at save time.
                val wf = if (container.taskEngine.currentDataEpoch() == pendingEpoch) {
                    runCatching {
                        container.taskEngine.withDataEpoch(pendingEpoch) {
                            when (val read = container.db.readWorkflow(pendingId)) {
                                is WorkflowReadResult.Found -> read.workflow
                                else -> null
                            }
                        }
                    }.getOrNull()
                } else {
                    null
                }
                if (wf == null) {
                    vm.showToast("数据已清除或快照已过期，未自动开启锁屏执行")
                } else {
                    val outcome = updateWorkflow(
                        dev.droidcue.app.workflow.WorkflowVersionPolicy.withUpdatedPolicy(
                            wf, wf.policy.copy(allowLockedRun = true),
                        ),
                        pendingEpoch,
                    )
                    if (outcome.fullyApplied) {
                        vm.showToast("锁屏凭据已加密保存；已为本流程开启「锁屏时自动解锁」")
                    }
                }
            } else {
                vm.showToast("锁屏凭据已加密保存；请到具体流程中开启「锁屏时自动解锁」")
            }
        },
    )

    val triggerWf = if (ui.dataEpoch == workflowsEpoch) {
        workflows.firstOrNull { it.id == ui.triggerEditingFor }
    } else {
        null
    }
    if (triggerWf != null) {
        TriggerSheet(
            visible = true,
            initial = triggerWf.trigger,
            onDismiss = { ui.triggerEditingFor = null },
            onSave = { trigger ->
                val updated = triggerWf.copy(trigger = trigger, updatedAt = System.currentTimeMillis())
                val outcome = updateWorkflow(updated, workflowsEpoch)
                ui.triggerEditingFor = null
                if (outcome.fullyApplied) vm.showToast("触发设置已保存：${trigger.display}")
            },
        )
    }

    val deleteWf = if (ui.dataEpoch == workflowsEpoch) {
        workflows.firstOrNull { it.id == ui.confirmDeleteFor }
    } else {
        null
    }
    DcBottomSheet(
        visible = deleteWf != null,
        onDismiss = { ui.confirmDeleteFor = null },
        title = "删除流程「${deleteWf?.name.orEmpty()}」？",
    ) {
        NoticeCard(
            text = "将删除流程模板与保存过的所有内容，并取消它的定时触发器；已生成的历史运行记录不受影响。此操作不可恢复。",
            tone = PillTone.DANGER,
        )
        Spacer(Modifier.height(14.dp))
        SheetButtonsRow(
            left = { mod -> SecondaryButton("取消", onClick = { ui.confirmDeleteFor = null }, modifier = mod) },
            right = { mod ->
                DangerButton(
                    text = "删除流程",
                    filled = true,
                    height = 44.dp,
                    onClick = {
                        if (workflowAvailability != UiListAvailability.OK) {
                            ui.confirmDeleteFor = null
                            vm.showToast("流程列表来自缓存或暂时不可用，请先重试加载后再删除")
                            return@DangerButton
                        }
                        deleteWf?.let {
                            val deleted = WorkflowUiActions.deleteWorkflow(
                                barrier = container.taskEngine,
                                db = container.db,
                                scheduler = container.scheduler,
                                workflowId = it.id,
                                epoch = workflowsEpoch,
                            )
                            vm.refreshLists()
                            if (deleted) {
                                if (ui.selectedWorkflowId == it.id) ui.selectedWorkflowId = null
                                vm.showToast("已删除流程「${it.name}」")
                            } else {
                                vm.showToast("流程未删除：数据已清除或本地存储暂不可用")
                            }
                        }
                        ui.confirmDeleteFor = null
                    },
                    modifier = mod,
                )
            },
        )
    }
}

@Composable
private fun CreateOptionCard(title: String, description: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DroidCueColors.card)
            .border(1.dp, DroidCueColors.line, shape)
            .clickable(onClick = onClick)
            .padding(14.dp),
    ) {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
        Spacer(Modifier.height(4.dp))
        Text(description, fontSize = 12.sp, lineHeight = 19.sp, color = DroidCueColors.muted)
    }
}

private data class TriggerHero(val time: String, val label: String, val timeLike: Boolean)

/** Prominent trigger summary shared by the automation list and the detail trigger card. */
private fun triggerHero(trigger: Trigger, nowMillis: Long = System.currentTimeMillis()): TriggerHero {
    if (trigger.type != "schedule") return TriggerHero("--:--", "待设置", true)
    return when (trigger.kind) {
        "daily" -> TriggerHero(trigger.time ?: "--:--", "每天", true)
        "workdays" -> TriggerHero(trigger.time ?: "--:--", "工作日", true)
        "interval" -> TriggerHero("${trigger.intervalMinutes ?: 60} 分钟", "间隔", false)
        "once" -> {
            val at = trigger.atMillis
            if (at == null) {
                TriggerHero(trigger.time ?: "--:--", "单次", true)
            } else {
                val cal = Calendar.getInstance().apply { timeInMillis = at }
                val now = Calendar.getInstance().apply { timeInMillis = nowMillis }
                val time = String.format(Locale.ROOT, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
                val date = SimpleDateFormat(
                    if (cal.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "MM-dd" else "yyyy-MM-dd",
                    Locale.CHINA,
                ).format(cal.time)
                TriggerHero(time, "单次 · $date", true)
            }
        }
        else -> TriggerHero(trigger.time ?: "--:--", "待设置", true)
    }
}

@Composable
private fun WorkflowLedgerCard(
    wf: WorkflowDefinition,
    enabled: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val hasRepeat = wf.steps.any { it.isRepeat }
    val hero = triggerHero(wf.trigger)
    val heroFont = when {
        !hero.timeLike -> if (hero.time.length <= 6) 18.sp else 15.sp
        hero.time.length <= 5 -> 25.sp
        else -> 18.sp
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DroidCueColors.card)
            .border(1.dp, if (wf.enabled) DroidCueColors.ink.copy(alpha = 0.45f) else DroidCueColors.line, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.width(92.dp)) {
            Text(
                hero.time,
                fontFamily = MonoFamily,
                fontSize = heroFont,
                lineHeight = (heroFont.value * 1.15f).sp,
                fontWeight = FontWeight.Bold,
                color = if (wf.enabled) DroidCueColors.ink else DroidCueColors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                hero.label,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = DroidCueColors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(wf.name, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Text("${wf.countSteps()} 步", fontSize = 11.sp, color = DroidCueColors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (wf.draft) Pill("草案", PillTone.WARN)
                else if (wf.enabled) Pill("已启用", PillTone.SUCCESS)
                else Pill("已停用", PillTone.NEUTRAL)
                if (wf.policy.allowLockedRun) Pill("锁屏执行", PillTone.INK)
                if (wf.policy.aiFallback) Pill("AI 修复", PillTone.CUE)
                if (hasRepeat) Pill("重复块", PillTone.NEUTRAL)
            }
        }
        DcSwitch(checked = wf.enabled, onCheckedChange = onToggle, enabled = enabled)
    }
}

@Composable
private fun DetailEnableSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val label = if (checked) "停用自动化" else "启用自动化"
    Box(
        modifier = Modifier.size(52.dp),
        contentAlignment = Alignment.Center,
    ) {
        DcSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun WorkflowDetailActions(
    wf: WorkflowDefinition,
    onEdit: () -> Unit,
    onStartManual: (String) -> Unit,
    onSaveDraft: () -> Unit,
) {
    if (wf.draft) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            SecondaryButton("立即试运行", onClick = { onStartManual("once") }, modifier = Modifier.weight(1f))
            SecondaryButton("编辑流程", onClick = onEdit, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        PrimaryButton("保存流程", onClick = onSaveDraft, modifier = Modifier.fillMaxWidth())
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            SecondaryButton("立即执行…", onClick = { onStartManual("once") }, modifier = Modifier.weight(1f))
            PrimaryButton("编辑流程", onClick = onEdit, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun WorkflowDetailContent(
    wf: WorkflowDefinition,
    notice: String?,
    hasCredential: Boolean,
    credentialLabel: String,
    onToggleLocked: (Boolean) -> Unit,
    onUpdatePolicy: (dev.droidcue.app.data.WorkflowPolicy) -> Unit,
    onEditTrigger: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (wf.draft) Pill("草案 · 不自动启用", PillTone.WARN) else if (wf.enabled) Pill("已启用", PillTone.SUCCESS) else Pill("已停用", PillTone.NEUTRAL)
        Pill("${wf.countSteps()} 步", PillTone.NEUTRAL)
        if (wf.policy.allowLockedRun) Pill("锁屏执行", PillTone.INK)
        if (wf.policy.aiFallback) Pill("AI 修复", PillTone.CUE)
    }
    Spacer(Modifier.height(10.dp))
    if (!notice.isNullOrBlank()) {
        NoticeCard(text = notice, tone = PillTone.CUE)
        Spacer(Modifier.height(10.dp))
    }
    if (wf.draft) {
        NoticeCard(
            text = "这是草案：步骤、调度与权限均由你审阅后手动保存启用；不自动授予高风险权限，不自动开启锁屏执行。",
            tone = PillTone.WARN,
        )
        Spacer(Modifier.height(10.dp))
    }

    // Trigger
    SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
        val hero = triggerHero(wf.trigger)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "触发时间",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = DroidCueColors.muted,
                )
                Spacer(Modifier.height(4.dp))
                if (wf.trigger.type == "schedule") {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            hero.time,
                            fontFamily = MonoFamily,
                            fontSize = if (hero.timeLike && hero.time.length <= 5) 34.sp else 24.sp,
                            lineHeight = 38.sp,
                            fontWeight = FontWeight.Bold,
                            color = DroidCueColors.ink,
                            maxLines = 1,
                        )
                        Text(
                            hero.label,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DroidCueColors.inkSoft,
                            modifier = Modifier.padding(bottom = 5.dp),
                            maxLines = 1,
                        )
                    }
                } else {
                    Text(
                        "待设置 · 可先手动立即执行",
                        fontSize = 14.sp,
                        color = DroidCueColors.amber,
                    )
                }
            }
            TextAction("更改", onClick = onEditTrigger)
        }
    }
    Spacer(Modifier.height(10.dp))

    // Steps preview
    SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("流程步骤", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
            Text("${wf.steps.size} 个顶层步骤", fontFamily = MonoFamily, fontSize = 11.sp, color = DroidCueColors.muted)
        }
        Spacer(Modifier.height(8.dp))
        WorkflowStepsPreview(wf.steps)
    }
    Spacer(Modifier.height(12.dp))

    FieldLabel("策略开关", modifier = Modifier.padding(start = 2.dp))
    Spacer(Modifier.height(6.dp))

    // Bounded AI fallback (FR-W16)
    SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        ToggleRow(
            title = "失败时允许 AI 修复（最多 ${WorkflowFallbackPolicy.effectiveMaxSteps(wf.policy)} 步，仅失败时触发）",
            subtitle = if (wf.policy.aiFallback) {
                "已开启 · 仅修复选择器失效/前置等待超时/后置校验不通过/界面不符；每一步仍过安全确认与窄风险授权，不改写原流程"
            } else {
                "未开启（默认）· 确定性重放失败时直接失败并记录，不调用模型"
            },
            checked = wf.policy.aiFallback,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(aiFallback = it)) },
        )
        Text(
            "修复动作以「AI 修复」记入本次运行；锁屏/自动解锁流程与 ai_goal 不触发；成功后可在记录详情另存为草稿。",
            fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
        )
    }
    Spacer(Modifier.height(10.dp))

    // Locked run policy
    SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        ToggleRow(
            title = "锁屏时自动解锁",
            subtitle = when {
                !hasCredential -> "需先在设置中录入锁屏解锁方式（$credentialLabel）"
                wf.policy.allowLockedRun -> "已开启 · 仅本流程 · 触发时最多尝试一次，失败即终止并通知"
                else -> "未开启 · 到点遇锁屏仅跳过并通知；手动执行永远不自动解锁"
            },
            checked = wf.policy.allowLockedRun,
            onCheckedChange = onToggleLocked,
        )
        ToggleRow(
            title = "执行结束后恢复锁屏",
            subtitle = "仅锁屏自动解锁执行的流程生效；需在设置中启用设备管理员，未启用时跳过回锁",
            checked = wf.policy.restoreLockState,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(restoreLockState = it)) },
        )
        Text(
            "仅本地定时触发可用；AI 任务、MCP 与手动执行永久不可解锁。锁屏内容不会进入模型或记录。",
            fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
        )
    }
    Spacer(Modifier.height(10.dp))

    // Scheduled run constraints
    SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        Text("定时运行约束", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
        Spacer(Modifier.height(2.dp))
        Text(
            "仅对定时触发生效；手动立即执行不受限制；不满足时会通知你而不自动执行。",
            fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
        )
        Spacer(Modifier.height(4.dp))
        ToggleRow(
            title = "仅在空闲时执行（不抢屏）",
            subtitle = "亮屏解锁时，触发前一个阈值窗口内没有操作才执行；锁屏或息屏视为空闲，通话或有其他任务时视为忙",
            checked = wf.policy.onlyWhenIdle,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(onlyWhenIdle = it)) },
        )
        if (wf.policy.onlyWhenIdle) {
            Text("空闲阈值", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = DroidCueColors.inkSoft)
            Spacer(Modifier.height(4.dp))
            SegmentedControl(
                options = WorkflowConstraintPolicy.IDLE_THRESHOLD_LABELS,
                selectedIndex = WorkflowConstraintPolicy.nearestIdleThresholdPresetIndex(wf.policy.idleThresholdSeconds),
                onSelect = { index ->
                    onUpdatePolicy(
                        wf.policy.copy(
                            idleThresholdSeconds = WorkflowConstraintPolicy.IDLE_THRESHOLD_PRESETS[index],
                        )
                    )
                },
            )
            Spacer(Modifier.height(4.dp))
        }
        ToggleRow(
            title = "仅在充电时执行",
            checked = wf.policy.requireCharging,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(requireCharging = it)) },
        )
        ToggleRow(
            title = "仅在连接 Wi-Fi 时执行",
            checked = wf.policy.requireWifi,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(requireWifi = it)) },
        )
    }
    Spacer(Modifier.height(10.dp))

    // Narrow risk grants
    SectionCard(padding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        Text("窄风险授权", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
        Spacer(Modifier.height(2.dp))
        Text("默认全部需要你在手机上手动确认；删除与支付始终确认，不可授权。", fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted)
        Spacer(Modifier.height(4.dp))
        ToggleRow(
            title = "允许发送类步骤（不再逐次确认）",
            checked = wf.policy.sendGranted,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(sendGranted = it)) },
        )
        ToggleRow(
            title = "允许修改设置类步骤",
            checked = wf.policy.changeGranted,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(changeGranted = it)) },
        )
        ToggleRow(
            title = "允许安全设置类步骤",
            checked = wf.policy.securityGranted,
            onCheckedChange = { onUpdatePolicy(wf.policy.copy(securityGranted = it)) },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("删除 / 支付", modifier = Modifier.weight(1f), fontSize = 13.sp, color = DroidCueColors.inkSoft)
            Pill("始终确认", PillTone.DANGER)
        }
    }
    Spacer(Modifier.height(10.dp))

    Text(
        "运行时按保存步骤确定性重放，正常执行不调用 AI；每轮/每步仍经过安全校验与确认。手动执行不创建或启用定时自动化、不改模板。",
        fontSize = 11.sp, lineHeight = 17.sp, color = DroidCueColors.muted,
    )
    Spacer(Modifier.height(6.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextAction("删除流程", onClick = onDelete, color = DroidCueColors.danger)
        Text("更新于 ${formatDateTime(wf.updatedAt)}", fontFamily = MonoFamily, fontSize = 10.sp, color = DroidCueColors.muted)
    }
}

@Composable
private fun WorkflowStepsPreview(steps: List<WorkflowStep>, prefix: String = "") {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEachIndexed { index, step ->
            val path = "$prefix${index + 1}"
            if (step.isRepeat) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(DroidCueColors.paper.copy(alpha = 0.7f))
                        .padding(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(path, fontFamily = MonoFamily, fontSize = 10.sp, color = DroidCueColors.muted)
                        Text("重复块", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DroidCueColors.ink)
                        Pill(step.repeat?.summary ?: "未设置", PillTone.NEUTRAL)
                    }
                    Spacer(Modifier.height(6.dp))
                    WorkflowStepsPreview(step.steps, "$path.")
                }
            } else {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(path, fontFamily = MonoFamily, fontSize = 10.sp, color = DroidCueColors.muted, modifier = Modifier.width(26.dp).padding(top = 2.dp))
                    Column(Modifier.weight(1f)) {
                        Text(step.displayTitle, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.ink, maxLines = 2)
                        val detail = buildList {
                            step.target?.let { add(it.display) }
                            step.expect?.let { add("校验 ${it.display}") }
                            step.precondition?.let { add("前置 ${it.display}") }
                            add("超时 ${step.timeoutMs / 1000}s")
                        }.joinToString(" · ")
                        Text(detail, fontSize = 10.sp, lineHeight = 15.sp, color = DroidCueColors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun TriggerSheet(
    visible: Boolean,
    initial: Trigger,
    onDismiss: () -> Unit,
    onSave: (Trigger) -> Unit,
) {
    val context = LocalContext.current
    val pickerSeed = remember(initial) {
        TriggerPickerPolicy.stateFromTrigger(initial, System.currentTimeMillis())
    }
    val quickDates = remember(initial) {
        TriggerPickerPolicy.quickDateChoices(System.currentTimeMillis())
    }
    val accessibilityConnected = DroidCueAccessibilityService.connected.collectAsStateWithLifecycle().value
    val accessibilityEnabled = DroidCueAccessibilityService.isServiceEnabled(context) && accessibilityConnected
    var kindIndex by remember(initial) {
        mutableIntStateOf(
            when (pickerSeed.kind) {
                TriggerPickerPolicy.KIND_DAILY -> 1
                TriggerPickerPolicy.KIND_WORKDAYS -> 2
                TriggerPickerPolicy.KIND_ONCE -> 3
                TriggerPickerPolicy.KIND_INTERVAL -> 4
                else -> 0
            }
        )
    }
    var hour by remember(initial) { mutableIntStateOf(pickerSeed.hour) }
    var minute by remember(initial) { mutableIntStateOf(pickerSeed.minute) }
    var onceDateUtcMillis by remember(initial) { mutableStateOf(pickerSeed.onceDateUtcMillis) }
    var intervalMinutes by remember(initial) { mutableIntStateOf(pickerSeed.intervalMinutes) }
    var error by remember(initial) { mutableStateOf<String?>(null) }
    var showTimePicker by remember(initial) { mutableStateOf(false) }
    var showDatePicker by remember(initial) { mutableStateOf(false) }
    val timeCaption = "24 小时制 · 本地时区"

    fun selectKind(index: Int) {
        kindIndex = index
        error = null
        if (index == 3) {
            val next = TriggerPickerPolicy.ensureFutureOnceSelection(
                onceDateUtcMillis,
                hour,
                minute,
                System.currentTimeMillis(),
            )
            onceDateUtcMillis = next.dateUtcMillis
            hour = next.hour
            minute = next.minute
        }
    }

    fun saveTrigger() {
        val build = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState(
                kind = when (kindIndex) {
                    1 -> TriggerPickerPolicy.KIND_DAILY
                    2 -> TriggerPickerPolicy.KIND_WORKDAYS
                    3 -> TriggerPickerPolicy.KIND_ONCE
                    4 -> TriggerPickerPolicy.KIND_INTERVAL
                    else -> TriggerPickerPolicy.KIND_NONE
                },
                hour = hour,
                minute = minute,
                onceDateUtcMillis = onceDateUtcMillis,
                intervalMinutes = intervalMinutes,
            ),
            System.currentTimeMillis(),
        )
        val trigger = build.trigger
        if (trigger == null) {
            error = build.error ?: TriggerPickerPolicy.ERROR_ONCE_NOT_FUTURE
            return
        }
        onSave(trigger)
    }

    DcBottomSheet(
        visible = visible,
        onDismiss = onDismiss,
        kicker = "流程触发",
        title = "设置触发时间",
        footer = {
            SheetButtonsRow(
                left = { mod -> SecondaryButton("取消", onClick = onDismiss, modifier = mod) },
                right = { mod -> PrimaryButton(text = "保存触发", onClick = { saveTrigger() }, modifier = mod) },
            )
        },
    ) {
        FieldLabel("触发类型")
        Spacer(Modifier.height(6.dp))
        HorizontalChipRow {
            listOf("不排程" to "none", "每天" to "daily", "工作日" to "workdays", "单次" to "once", "间隔" to "interval")
                .forEachIndexed { index, (label, _) ->
                    ChipButton(label, selected = kindIndex == index, onClick = { selectKind(index) })
                }
        }
        if (kindIndex != 0 && !accessibilityEnabled) {
            Spacer(Modifier.height(12.dp))
            NoticeCard(
                text = "无障碍服务未连接，到点后流程将无法执行；请先在「设置 → 运行前自检」开启 DroidCue 屏幕操作",
                tone = PillTone.WARN,
            )
        }
        Spacer(Modifier.height(14.dp))
        when (kindIndex) {
            1, 2 -> {
                FieldLabel("时间")
                Spacer(Modifier.height(6.dp))
                TriggerPickerField(
                    value = TriggerPickerPolicy.formatTime(hour, minute),
                    action = "选择时间",
                    supporting = timeCaption,
                    emphasize = true,
                    onClick = { showTimePicker = true },
                )
                Spacer(Modifier.height(6.dp))
                Text(if (kindIndex == 1) "每天在设备本地时区的该时间触发。" else "仅在周一至周五触发，跳过周末。", fontSize = 11.sp, color = DroidCueColors.muted)
            }
            3 -> {
                FieldLabel("日期")
                Spacer(Modifier.height(6.dp))
                TriggerPickerField(
                    value = onceDateUtcMillis?.let(TriggerPickerPolicy::formatDate) ?: "--",
                    action = "选择日期",
                    supporting = "本地日期",
                    badge = onceDateUtcMillis?.let(TriggerPickerPolicy::weekdayLabel),
                    onClick = { showDatePicker = true },
                )
                Spacer(Modifier.height(8.dp))
                FieldLabel("常用日期")
                Spacer(Modifier.height(6.dp))
                HorizontalChipRow {
                    quickDates.forEach { option ->
                        ChipButton(
                            text = option.label,
                            selected = onceDateUtcMillis == option.dateUtcMillis,
                            onClick = {
                                onceDateUtcMillis = option.dateUtcMillis
                                error = null
                            },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                FieldLabel("时间")
                Spacer(Modifier.height(6.dp))
                TriggerPickerField(
                    value = TriggerPickerPolicy.formatTime(hour, minute),
                    action = "选择时间",
                    supporting = timeCaption,
                    emphasize = true,
                    onClick = { showTimePicker = true },
                )
                Spacer(Modifier.height(8.dp))
                NoticeCard(
                    text = "单次触发：${TriggerPickerPolicy.formatOnceSummary(onceDateUtcMillis, hour, minute)}",
                    tone = PillTone.CUE,
                )
                Spacer(Modifier.height(6.dp))
                Text("按设备本地时区解析；时间必须晚于当前时间。", fontSize = 11.sp, color = DroidCueColors.muted)
            }
            4 -> {
                FieldLabel("间隔")
                Spacer(Modifier.height(6.dp))
                Stepper(
                    value = intervalMinutes,
                    onValueChange = { intervalMinutes = TriggerPickerPolicy.clampInterval(it) },
                    min = TriggerPickerPolicy.MIN_INTERVAL_MINUTES,
                    max = TriggerPickerPolicy.MAX_INTERVAL_MINUTES,
                    suffix = " 分钟",
                )
                Spacer(Modifier.height(6.dp))
                Text("按上次计划时间加间隔重复；重启后按当前时间重新计算。", fontSize = 11.sp, color = DroidCueColors.muted)
            }
            else -> NoticeCard(text = "不设置定时触发：流程仍可从详情手动立即执行或重复执行，但列表开关无法启用。", tone = PillTone.NEUTRAL)
        }
        if (error != null) {
            Spacer(Modifier.height(10.dp))
            NoticeCard(text = error!!, tone = PillTone.DANGER)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "精确闹钟权限未授予时会自动降级为非精确触发；重启/改时区后自动重排下一次触发。",
            modifier = Modifier.fillMaxWidth(),
            fontSize = 11.sp,
            lineHeight = 17.sp,
            color = DroidCueColors.muted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }

    if (visible && showTimePicker) {
        val nowAtOpen = remember {
            val cal = Calendar.getInstance()
            cal.get(Calendar.HOUR_OF_DAY) to cal.get(Calendar.MINUTE)
        }
        val quickChips = remember(nowAtOpen) {
            buildList {
                add(Triple("现在", nowAtOpen.first, nowAtOpen.second))
                TriggerPickerPolicy.QUICK_TIMES.forEach { (presetHour, presetMinute) ->
                    add(Triple(TriggerPickerPolicy.formatTime(presetHour, presetMinute), presetHour, presetMinute))
                }
            }
        }
        var draftHour by remember { mutableIntStateOf(hour.coerceIn(0, 23)) }
        var draftMinute by remember { mutableIntStateOf(minute.coerceIn(0, 59)) }
        val hourState = rememberLazyListState(initialFirstVisibleItemIndex = draftHour)
        val minuteState = rememberLazyListState(initialFirstVisibleItemIndex = draftMinute)
        val pickerScope = rememberCoroutineScope()
        fun scrollWheelsTo(targetHour: Int, targetMinute: Int) {
            draftHour = targetHour
            draftMinute = targetMinute
            pickerScope.launch {
                hourState.animateScrollToItem(targetHour.coerceIn(0, 23))
                minuteState.animateScrollToItem(targetMinute.coerceIn(0, 59))
            }
        }
        PickerDialog(
            kicker = "流程触发",
            title = "选择时间",
            onDismiss = { showTimePicker = false },
        ) {
            Text(
                TriggerPickerPolicy.formatTime(draftHour, draftMinute),
                fontFamily = MonoFamily,
                fontSize = 40.sp,
                lineHeight = 46.sp,
                fontWeight = FontWeight.Bold,
                color = DroidCueColors.ink,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                timeCaption,
                modifier = Modifier.fillMaxWidth(),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = DroidCueColors.muted,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                quickChips.chunked(3).forEach { rowChips ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowChips.forEach { (label, presetHour, presetMinute) ->
                            ChipButton(
                                text = label,
                                selected = draftHour == presetHour && draftMinute == presetMinute,
                                onClick = { scrollWheelsTo(presetHour, presetMinute) },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            TimeWheelPicker(
                hourState = hourState,
                minuteState = minuteState,
                hour = draftHour,
                minute = draftMinute,
                onHourChange = { draftHour = it },
                onMinuteChange = { draftMinute = it },
            )
            Spacer(Modifier.height(12.dp))
            SheetButtonsRow(
                left = { mod -> SecondaryButton("取消", onClick = { showTimePicker = false }, modifier = mod) },
                right = { mod ->
                    PrimaryButton(
                        text = "确定",
                        onClick = {
                            hour = draftHour
                            minute = draftMinute
                            error = null
                            showTimePicker = false
                        },
                        modifier = mod,
                    )
                },
            )
        }
    }

    if (visible && showDatePicker) {
        val now = remember { System.currentTimeMillis() }
        val today = TriggerPickerPolicy.localDateFromUtcMillis(
            TriggerPickerPolicy.offsetLocalDateUtcMillis(now, 0)
        )
        val todayMonthIndex = TriggerPickerPolicy.monthIndex(today.year, today.month)
        val initialDate = onceDateUtcMillis?.let(TriggerPickerPolicy::localDateFromUtcMillis)
        val initialMonthIndex = initialDate?.let { TriggerPickerPolicy.monthIndex(it.year, it.month) } ?: todayMonthIndex
        val initialPage = TriggerPickerPolicy.datePickerPageForMonth(todayMonthIndex, initialMonthIndex)
        val pagerState = rememberPagerState(
            initialPage = initialPage,
            pageCount = { TriggerPickerPolicy.DATE_PICKER_MONTH_PAGES },
        )
        var draftSelected by remember { mutableStateOf(onceDateUtcMillis) }
        val selectedDate = draftSelected
        PickerDialog(
            kicker = "单次触发",
            title = "选择日期",
            onDismiss = { showDatePicker = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(DroidCueColors.surface)
                    .border(1.dp, DroidCueColors.line, RoundedCornerShape(18.dp))
                    .padding(horizontal = 8.dp, vertical = 10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        selectedDate?.let(TriggerPickerPolicy::formatDate) ?: "--",
                        fontFamily = SerifFamily,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = DroidCueColors.ink,
                    )
                    if (selectedDate != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(DroidCueColors.cueSoft)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                TriggerPickerPolicy.weekdayLabel(selectedDate),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = DroidCueColors.cueStrong,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                TriggerDateCalendar(
                    pagerState = pagerState,
                    todayMonthIndex = todayMonthIndex,
                    selectedDateUtcMillis = draftSelected,
                    nowMillis = now,
                    onSelectDate = {
                        draftSelected = it
                        error = null
                    },
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "可选今天及之后的日期",
                modifier = Modifier.fillMaxWidth(),
                fontSize = 11.sp,
                color = DroidCueColors.muted,
            )
            Spacer(Modifier.height(12.dp))
            SheetButtonsRow(
                left = { mod -> SecondaryButton("取消", onClick = { showDatePicker = false }, modifier = mod) },
                right = { mod ->
                    PrimaryButton(
                        text = "确定",
                        onClick = {
                            draftSelected?.let { onceDateUtcMillis = it }
                            error = null
                            showDatePicker = false
                        },
                        modifier = mod,
                    )
                },
            )
        }
    }
}

private val TimeWheelItemHeight = 40.dp
private const val TIME_WHEEL_VISIBLE_ITEMS = 5

@Composable
private fun TimeWheelPicker(
    hourState: LazyListState,
    minuteState: LazyListState,
    hour: Int,
    minute: Int,
    onHourChange: (Int) -> Unit,
    onMinuteChange: (Int) -> Unit,
) {
    val wheelHeight = TimeWheelItemHeight * TIME_WHEEL_VISIBLE_ITEMS
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(wheelHeight),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(TimeWheelItemHeight)
                .clip(RoundedCornerShape(14.dp))
                .background(DroidCueColors.cueSoft),
        )
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            TimeWheelColumn(
                count = 24,
                state = hourState,
                selectedValue = hour,
                onSelectedChange = onHourChange,
                accessibilityLabel = "小时",
                modifier = Modifier.weight(1f),
            )
            Text(
                ":",
                modifier = Modifier.padding(horizontal = 4.dp),
                fontFamily = MonoFamily,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = DroidCueColors.ink,
            )
            TimeWheelColumn(
                count = 60,
                state = minuteState,
                selectedValue = minute,
                onSelectedChange = onMinuteChange,
                accessibilityLabel = "分钟",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TimeWheelColumn(
    count: Int,
    state: LazyListState,
    selectedValue: Int,
    onSelectedChange: (Int) -> Unit,
    accessibilityLabel: String,
    modifier: Modifier = Modifier,
) {
    val flingBehavior = rememberSnapFlingBehavior(lazyListState = state)
    // With contentPadding = 2 * itemHeight and height = 5 * itemHeight, SnapPosition.Center
    // aligns the selected item to content-space offset 0, whose center sits at
    // viewportSize.height / 2 - beforeContentPadding.
    val centeredIndex by remember(state, count) {
        derivedStateOf {
            val info = state.layoutInfo
            val targetCenter = info.viewportSize.height / 2f - info.beforeContentPadding
            info.visibleItemsInfo
                .minByOrNull { abs(it.offset + it.size / 2f - targetCenter) }
                ?.index
                ?.coerceIn(0, count - 1)
                ?: state.firstVisibleItemIndex.coerceIn(0, count - 1)
        }
    }
    LaunchedEffect(centeredIndex) {
        if (centeredIndex != selectedValue) onSelectedChange(centeredIndex)
    }
    val scope = rememberCoroutineScope()
    LazyColumn(
        state = state,
        flingBehavior = flingBehavior,
        contentPadding = PaddingValues(vertical = TimeWheelItemHeight * (TIME_WHEEL_VISIBLE_ITEMS / 2)),
        modifier = modifier.height(TimeWheelItemHeight * TIME_WHEEL_VISIBLE_ITEMS),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(count, key = { it }) { index ->
            val distance = abs(index - centeredIndex)
            val targetAlpha = when (distance) {
                0 -> 1f
                1 -> 0.55f
                else -> 0.22f
            }
            val targetScale = when (distance) {
                0 -> 1f
                1 -> 0.86f
                else -> 0.76f
            }
            val alpha by animateFloatAsState(targetAlpha, label = "wheelItemAlpha")
            val scale by animateFloatAsState(targetScale, label = "wheelItemScale")
            val label = String.format(Locale.ROOT, "%02d", index)
            val isSelected = index == centeredIndex
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(TimeWheelItemHeight)
                    .graphicsLayer {
                        this.alpha = alpha
                        scaleX = scale
                        scaleY = scale
                    }
                    .clickable(role = Role.Button) {
                        scope.launch { state.animateScrollToItem(index) }
                    }
                    .semantics {
                        contentDescription = "${UiText.translate(accessibilityLabel)} $label"
                        selected = isSelected
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontFamily = MonoFamily,
                    fontSize = 18.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isSelected) DroidCueColors.ink else DroidCueColors.muted,
                )
            }
        }
    }
}

@Composable
private fun TriggerDateCalendar(
    pagerState: PagerState,
    todayMonthIndex: Int,
    selectedDateUtcMillis: Long?,
    nowMillis: Long,
    onSelectDate: (Long) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentPage = pagerState.currentPage
    val (displayYear, displayMonth) = remember(currentPage, todayMonthIndex) {
        TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, currentPage)
    }
    val canGoPrevious = currentPage > 0
    val canGoNext = currentPage < TriggerPickerPolicy.DATE_PICKER_MONTH_PAGES - 1
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(if (canGoPrevious) DroidCueColors.card else Color.Transparent)
                .clickable(enabled = canGoPrevious, role = Role.Button) {
                    scope.launch {
                        pagerState.animateScrollToPage((pagerState.currentPage - 1).coerceAtLeast(0))
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = "上个月",
                tint = if (canGoPrevious) DroidCueColors.ink else DroidCueColors.lineStrong,
            )
        }
        Text(
            String.format(Locale.ROOT, "%04d-%02d", displayYear, displayMonth),
            fontFamily = MonoFamily,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = DroidCueColors.ink,
        )
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(if (canGoNext) DroidCueColors.card else Color.Transparent)
                .clickable(enabled = canGoNext, role = Role.Button) {
                    scope.launch {
                        pagerState.animateScrollToPage(
                            (pagerState.currentPage + 1)
                                .coerceAtMost(TriggerPickerPolicy.DATE_PICKER_MONTH_PAGES - 1)
                        )
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "下个月",
                tint = if (canGoNext) DroidCueColors.ink else DroidCueColors.lineStrong,
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth()) {
        listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日").forEach { label ->
            Text(
                label,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = DroidCueColors.muted,
                maxLines = 1,
            )
        }
    }
    Spacer(Modifier.height(2.dp))
    val gridPageHeight = TriggerDateCellHeight * 6
    HorizontalPager(
        state = pagerState,
        modifier = Modifier
            .fillMaxWidth()
            .height(gridPageHeight),
    ) { page ->
        val (pageYear, pageMonth) = remember(page, todayMonthIndex) {
            TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, page)
        }
        TriggerMonthGrid(
            year = pageYear,
            month = pageMonth,
            selectedDateUtcMillis = selectedDateUtcMillis,
            nowMillis = nowMillis,
            onSelectDate = onSelectDate,
        )
    }
}

private val TriggerDateCellHeight = 44.dp

@Composable
private fun TriggerMonthGrid(
    year: Int,
    month: Int,
    selectedDateUtcMillis: Long?,
    nowMillis: Long,
    onSelectDate: (Long) -> Unit,
) {
    val days = remember(year, month) { TriggerPickerPolicy.monthGridDays(year, month) }
    val todayUtcMillis = remember(nowMillis) { TriggerPickerPolicy.offsetLocalDateUtcMillis(nowMillis, 0) }
    Column(Modifier.fillMaxWidth()) {
        days.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { day ->
                    if (day == null) {
                        Spacer(Modifier.weight(1f).height(TriggerDateCellHeight))
                    } else {
                        val dateUtcMillis = TriggerPickerPolicy.utcDateMillis(year, month, day)
                        val selectable = TriggerPickerPolicy.isDateSelectable(dateUtcMillis, nowMillis)
                        val selected = selectedDateUtcMillis == dateUtcMillis
                        val isToday = todayUtcMillis == dateUtcMillis
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(TriggerDateCellHeight)
                                .clickable(enabled = selectable, role = Role.Button) { onSelectDate(dateUtcMillis) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            selected -> DroidCueColors.ink
                                            isToday -> DroidCueColors.cueSoft
                                            else -> Color.Transparent
                                        }
                                    )
                                    .then(
                                        if (isToday && !selected) {
                                            Modifier.border(1.dp, DroidCueColors.cue, CircleShape)
                                        } else {
                                            Modifier
                                        }
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    day.toString(),
                                    fontFamily = MonoFamily,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected || isToday) FontWeight.Bold else FontWeight.Medium,
                                    color = when {
                                        selected -> DroidCueColors.white
                                        !selectable -> DroidCueColors.muted.copy(alpha = 0.35f)
                                        isToday -> DroidCueColors.cueStrong
                                        else -> DroidCueColors.ink
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerDialog(
    kicker: String,
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val scrimInteraction = remember { MutableInteractionSource() }
        val cardInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x99101C1E))
                .clickable(interactionSource = scrimInteraction, indication = null, onClick = onDismiss)
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 380.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(DroidCueColors.card)
                    .border(1.dp, DroidCueColors.line, RoundedCornerShape(28.dp))
                    .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        kicker,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = DroidCueColors.cueStrong,
                        letterSpacing = 0.4.sp,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        title,
                        fontFamily = SerifFamily,
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = DroidCueColors.ink,
                    )
                }
                Spacer(Modifier.height(12.dp))
                content()
            }
        }
    }
}

@Composable
private fun TriggerPickerField(
    value: String,
    action: String,
    onClick: () -> Unit,
    supporting: String? = null,
    badge: String? = null,
    emphasize: Boolean = false,
) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DroidCueColors.surface)
            .border(1.dp, DroidCueColors.line, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    value,
                    fontFamily = MonoFamily,
                    fontSize = if (emphasize) 34.sp else 24.sp,
                    lineHeight = if (emphasize) 40.sp else 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = DroidCueColors.ink,
                )
                if (badge != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(DroidCueColors.cueSoft)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(badge, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.cueStrong)
                    }
                }
            }
            if (!supporting.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(supporting, fontSize = 11.sp, color = DroidCueColors.muted)
            }
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(DroidCueColors.cueSoft)
                .padding(horizontal = 11.dp, vertical = 7.dp),
        ) {
            Text(action, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = DroidCueColors.cueStrong)
        }
    }
}

private fun findActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}
