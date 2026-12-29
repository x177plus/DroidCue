package dev.droidcue.app.workflow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.droidcue.app.DroidCueApp
import dev.droidcue.app.AppContainer
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AuditEntry
import dev.droidcue.app.data.ManualRepeatSpec
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.service.NotificationHelper
import dev.droidcue.app.task.TaskEngine

/** H10-01/H10-02: narrow host seam so tests can drive the real receiver with real dependencies. */
internal interface ScheduleHost {
    val db: AppDatabase
    val scheduler: WorkflowScheduler
    val scheduledRunConstraintChecker: ScheduledRunConstraintChecker
    val lockCredentialManager: LockCredentialManager
    val workflowRunner: WorkflowRunner
    val taskEngine: TaskEngine
}

private class ContainerScheduleHost(private val container: AppContainer) : ScheduleHost {
    override val db: AppDatabase get() = container.db
    override val scheduler: WorkflowScheduler get() = container.scheduler
    override val scheduledRunConstraintChecker: ScheduledRunConstraintChecker
        get() = container.scheduledRunConstraintChecker
    override val lockCredentialManager: LockCredentialManager get() = container.lockCredentialManager
    override val workflowRunner: WorkflowRunner get() = container.workflowRunner
    override val taskEngine: TaskEngine get() = container.taskEngine
}

class ScheduleReceiver : BroadcastReceiver() {
    /** H10-01 test seam: real receiver code with an injected host; production uses AppContainer. */
    @Volatile internal var hostOverride: ScheduleHost? = null
    /** H10-01 test hook: runs after the due/retry workflow was frozen and before runner.run. */
    @Volatile internal var beforeWorkflowRunHook: (() -> Unit)? = null

    private fun host(): ScheduleHost = hostOverride ?: ContainerScheduleHost(DroidCueApp.container)

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val workflowId = intent.getStringExtra(EXTRA_WORKFLOW_ID) ?: return
        val missedRetryExtra = intent.getBooleanExtra(EXTRA_MISSED_RETRY, false)
        val bypassConstraintsExtra = intent.getBooleanExtra(EXTRA_BYPASS_CONSTRAINTS, false)
        val scheduledAtExtra = intent.getLongExtra(EXTRA_SCHEDULED_AT, 0L)
        val triggerToken = intent.getStringExtra(EXTRA_TRIGGER_TOKEN)
        val workflowVersion = intent.getIntExtra(EXTRA_WORKFLOW_VERSION, 0)
        when (WorkflowConstraintPolicy.resolveFireRoute(action, missedRetryExtra, bypassConstraintsExtra)) {
            WorkflowConstraintPolicy.FireRoute.SCHEDULED ->
                handleScheduledFire(context, workflowId, scheduledAtExtra, triggerToken)
            WorkflowConstraintPolicy.FireRoute.MISSED_RETRY ->
                handleRetry(context, workflowId, scheduledAtExtra, triggerToken, workflowVersion, missed = true)
            WorkflowConstraintPolicy.FireRoute.CONSTRAINT_RETRY ->
                handleRetry(context, workflowId, scheduledAtExtra, triggerToken, workflowVersion, missed = false)
            WorkflowConstraintPolicy.FireRoute.IGNORE -> return
        }
    }

    private fun handleScheduledFire(
        context: Context,
        workflowId: String,
        firedScheduledAt: Long,
        firedToken: String?,
    ) {
        val host = host()
        val now = System.currentTimeMillis()
        val fire = host.scheduler.onScheduledFire(workflowId, firedScheduledAt, firedToken, now)
        val due = fire as? ScheduledFireResult.Due ?: return
        val workflow = due.workflow
        val scheduledAt = due.instance.scheduledAt
        val triggerToken = due.instance.token
        val epoch = due.dataEpoch

        // 运行约束检查在锁屏自动解锁/执行之前；不满足则只通知，不自动执行。
        val constraint = host.scheduledRunConstraintChecker.evaluate(workflow, now)
        if (constraint is WorkflowConstraintPolicy.Decision.Skip) {
            val summary = WorkflowConstraintPolicy.auditSummary(workflow.name, scheduledAt, constraint)
            addScheduleAudit(host, workflow, riskLevel = "none", decision = "skipped_constraint", summary = summary, epoch = epoch)
            host.scheduler.postNotExecuted(
                workflow = workflow,
                scheduledAt = scheduledAt,
                triggerToken = triggerToken,
                reason = constraint.message,
                kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                autoDisabledOnce = due.onceAutoDisabled,
                epoch = epoch,
            )
            return
        }

        val locked = host.lockCredentialManager.isDeviceLocked()
        if (locked && !workflow.policy.allowLockedRun) {
            val msg = "到点触发时手机处于锁屏，流程「${workflow.name}」未开启锁屏自动解锁，本次跳过"
            addScheduleAudit(host, workflow, riskLevel = "security", decision = "skipped_locked", summary = msg, epoch = epoch)
            host.scheduler.postNotExecuted(
                workflow = workflow,
                scheduledAt = scheduledAt,
                triggerToken = triggerToken,
                reason = WorkflowMissedRunPolicy.REASON_LOCKED,
                kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                autoDisabledOnce = due.onceAutoDisabled,
                epoch = epoch,
            )
            return
        }
        beforeWorkflowRunHook?.let { runCatching { it() } }
        val result = host.workflowRunner.run(
            workflow, ManualRepeatSpec(), triggerType = "schedule", dataEpoch = epoch,
        )
        when (result) {
            is RunStart.Started -> host.scheduler.clearRetryNotification(workflow.id, epoch)
            is RunStart.Error -> {
                addScheduleAudit(
                    host, workflow, riskLevel = "none",
                    decision = "not_started_${result.code ?: "error"}", summary = result.message,
                    epoch = epoch,
                )
                postResultForEpoch(host, epoch, context, "DroidCue · 流程未执行", result.message)
            }
            is RunStart.Busy -> {
                val msg = "当前有其他任务正在执行，流程「${workflow.name}」本次未自动执行"
                addScheduleAudit(host, workflow, riskLevel = "none", decision = "skipped_busy", summary = msg, epoch = epoch)
                host.scheduler.postNotExecuted(
                    workflow = workflow,
                    scheduledAt = scheduledAt,
                    triggerToken = triggerToken,
                    reason = WorkflowMissedRunPolicy.REASON_BUSY,
                    kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
                    autoDisabledOnce = due.onceAutoDisabled,
                    epoch = epoch,
                )
            }
        }
    }

    /**
     * 通知「立即执行」显式补跑：一次性凭据绑定流程版本与原触发实例，校验通过后原子消费。
     * 设备锁屏时不会凭通知自动解锁执行（要求先解锁）；Busy 时保留合法重试；成功启动撤销通知。
     */
    private fun handleRetry(
        context: Context,
        workflowId: String,
        scheduledAtExtra: Long,
        triggerToken: String?,
        workflowVersion: Int,
        missed: Boolean,
    ) {
        val host = host()
        // H10-01: freeze the generation before validateRetry reads the persisted workflow.
        val epoch = host.taskEngine.currentDataEpoch()
        val kind = if (missed) ScheduledRetryPolicy.KIND_MISSED else ScheduledRetryPolicy.KIND_CONSTRAINT
        val prefix = if (missed) "missed_retry" else "constraint_retry"
        val validation = host.scheduler.validateRetryResult(
            workflowId = workflowId,
            scheduledAt = scheduledAtExtra,
            triggerToken = triggerToken,
            workflowVersion = workflowVersion,
            kind = kind,
            epoch = epoch,
        )
        if (validation is RetryValidationResult.Invalid) {
            // Only a confirmed invalid/missing/changed credential is deleted.
            host.scheduler.rejectAndClearRetry(
                workflowId = workflowId,
                scheduledAt = scheduledAtExtra,
                triggerToken = triggerToken,
                workflowVersion = workflowVersion,
                kind = kind,
                epoch = epoch,
            )
            return
        }
        if (validation is RetryValidationResult.Unavailable) {
            // M19-06: transient storage read failure preserves the valid credential/notification.
            addScheduleAudit(
                host, workflow = dev.droidcue.app.data.WorkflowDefinition(id = workflowId, name = workflowId),
                riskLevel = "none", decision = "${prefix}_unavailable",
                summary = validation.message, epoch = epoch,
            )
            postResultForEpoch(host, epoch, context, "DroidCue · 请稍后重试", validation.message)
            return
        }
        val preview = (validation as RetryValidationResult.Valid).claim
        if (host.lockCredentialManager.isDeviceLocked()) {
            val msg = "设备锁屏时不会通过通知自动解锁执行，请先解锁手机后再点「立即执行」"
            addScheduleAudit(
                host, preview.workflow, riskLevel = "security",
                decision = "${prefix}_requires_unlock", summary = msg, epoch = epoch,
            )
            postResultForEpoch(host, epoch, context, "DroidCue · 请先解锁", msg)
            return
        }
        val claim = when (val claimResult = host.scheduler.claimRetryResult(
            workflowId = workflowId,
            scheduledAt = scheduledAtExtra,
            triggerToken = triggerToken,
            workflowVersion = workflowVersion,
            kind = kind,
            epoch = epoch,
        )) {
            is RetryValidationResult.Invalid -> return
            is RetryValidationResult.Unavailable -> {
                addScheduleAudit(
                    host, preview.workflow, riskLevel = "none",
                    decision = "${prefix}_unavailable", summary = claimResult.message, epoch = epoch,
                )
                postResultForEpoch(host, epoch, context, "DroidCue · 请稍后重试", claimResult.message)
                return
            }
            is RetryValidationResult.Valid -> claimResult.claim
        }
        val workflow = claim.workflow
        val credential = claim.credential
        val startedSummary = if (missed) {
            "用户通过漏跑通知补跑定时流程「${workflow.name}」"
        } else {
            "用户通过定时流程未执行通知补跑流程「${workflow.name}」"
        }
        beforeWorkflowRunHook?.let { runCatching { it() } }
        val result = host.workflowRunner.run(
            workflow, ManualRepeatSpec(), triggerType = "schedule", dataEpoch = epoch,
        )
        when (result) {
            is RunStart.Started -> {
                addScheduleAudit(
                    host, workflow, riskLevel = "none",
                    decision = "${prefix}_started", summary = startedSummary,
                    epoch = epoch,
                )
                host.scheduler.clearRetryNotification(workflow.id, epoch)
            }
            is RunStart.Error -> {
                addScheduleAudit(
                    host, workflow, riskLevel = "none",
                    decision = "${prefix}_not_started_${result.code ?: "error"}", summary = result.message,
                    epoch = epoch,
                )
                host.scheduler.clearRetryNotification(workflow.id, epoch)
                postResultForEpoch(host, epoch, context, "DroidCue · 流程未执行", result.message)
            }
            is RunStart.Busy -> {
                val msg = "当前有其他任务正在执行，流程「${workflow.name}」未执行"
                addScheduleAudit(host, workflow, riskLevel = "none", decision = "skipped_busy", summary = msg, epoch = epoch)
                host.scheduler.restoreRetryAndNotify(
                    credential = credential,
                    reason = WorkflowMissedRunPolicy.REASON_BUSY,
                    epoch = epoch,
                )
            }
        }
    }

    private fun postResultForEpoch(
        host: ScheduleHost,
        epoch: Long,
        context: Context,
        title: String,
        text: String,
    ) {
        host.taskEngine.withDataEpoch(epoch) {
            NotificationHelper.postResult(context, title, text)
        }
    }

    private fun addScheduleAudit(
        host: ScheduleHost,
        workflow: WorkflowDefinition,
        riskLevel: String,
        decision: String,
        summary: String,
        epoch: Long? = null,
    ) {
        val frozen = epoch ?: host.taskEngine.currentDataEpoch()
        host.taskEngine.withDataEpoch(frozen) {
            runCatching {
                host.db.addAudit(
                    AuditEntry(
                        source = "workflow:${workflow.id}",
                        actionType = "schedule",
                        riskLevel = riskLevel,
                        decision = decision,
                        targetApp = "systemui",
                        summary = summary,
                    )
                )
            }
        }
    }

    companion object {
        const val ACTION_RUN_WORKFLOW = WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW
        const val EXTRA_WORKFLOW_ID = "workflow_id"
        /** 标明广播来自漏跑通知的「立即执行」补跑。 */
        const val EXTRA_MISSED_RETRY = "missed_retry"
        /** 标明广播来自「立即执行」显式补跑：跳过运行约束检查（锁屏/互斥/确认仍生效）。 */
        const val EXTRA_BYPASS_CONSTRAINTS = "bypass_constraints"
        /** 通知/闹钟对应的原定触发时刻。 */
        const val EXTRA_SCHEDULED_AT = "scheduled_at"
        /** 本次计划实例的触发令牌（旧代次广播据此忽略）。 */
        const val EXTRA_TRIGGER_TOKEN = "trigger_token"
        /** 补跑凭据绑定的流程版本。 */
        const val EXTRA_WORKFLOW_VERSION = "workflow_version"
    }
}
