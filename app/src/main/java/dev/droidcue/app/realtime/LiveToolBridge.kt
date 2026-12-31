package dev.droidcue.app.realtime

import dev.droidcue.app.agent.ExternalToolApproval
import dev.droidcue.app.agent.LaunchAppPolicy
import dev.droidcue.app.agent.OverlayControlPolicy
import dev.droidcue.app.agent.WaitPolicy
import dev.droidcue.app.agent.approvalElementLabel
import dev.droidcue.app.agent.approvalTargetFingerprint
import dev.droidcue.app.agent.elementIdentity
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.EffectiveTargetPolicy
import dev.droidcue.app.safety.InputInteractionPolicy
import dev.droidcue.app.safety.LiveBlock
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.safety.RiskAssessment
import dev.droidcue.app.safety.RiskLevel
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.SafetyGate
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.SelfAppSafetyPolicy
import dev.droidcue.app.safety.TapIntent
import dev.droidcue.app.provider.ToolArgumentValidator
import dev.droidcue.app.task.ConfirmationChoice
import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.ConfirmationSource
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

fun interface LiveActionExecutor {
    /**
     * Executes a Live tool call against the latest screen. Implementations must re-capture the
     * screen, verify it still matches [context]'s snapshot/connection generation, re-run
     * SafetyGate and use [context.approval] (never auto-approve execution-time risk upgrades).
     */
    suspend fun execute(
        call: RealtimeToolCall,
        context: LiveToolContext,
        approvedByUser: Boolean,
    ): LiveExecutionResult
}

data class LiveToolDescription(
    val actionSummary: String,
    val riskText: String,
    val targetPackage: String,
    val readOnly: Boolean,
    val forceConfirm: Boolean = false,
    val forceReason: String? = null,
    /** Identity of the actual accepting control chain, bound into approvals (H6). */
    val effectiveIdentity: String = "",
    /** Gesture scope used to build [effectiveIdentity]; frozen into the approval for execution. */
    val gestureIdentityIncluded: Boolean = false,
)

/**
 * Bridges Gemini Live tool calls to the existing action schema, SafetyGate, ConfirmationManager and
 * action executor. High-risk actions suspend on [awaitConfirmation] (the WebSocket stays open);
 * denied/timeout/cancelled never reach the executor. Hard-protected WeChat, sensitive apps,
 * protected URLs, locked screens, password/OTP pages (including unknown/incomplete scans) and
 * FLAG_SECURE coordinate actions are blocked before any action or confirmation. Approvals are bound
 * to the exact call, arguments, snapshot version, full element identity and the control actually
 * hit by coordinate actions.
 */
class LiveToolBridge(
    private val safetyGate: SafetyGate,
    private val awaitConfirmation: suspend (ConfirmationRequest, LiveToolContext) -> ConfirmationChoice,
    private val executor: LiveActionExecutor,
    private val confirmationTimeoutMs: Long = DEFAULT_CONFIRMATION_TIMEOUT_MS,
    /** Resolves launch_app(app=name) to a launcher package; null = unavailable (executor re-resolves). */
    private val launchAppResolver: (String) -> LaunchAppPolicy.Match? = { null },
    /** L1: explicit package normalization uses the same package-only LaunchAppPolicy function as Agent. */
    private val launchAppPackageNormalizer: ((String) -> String?)? = null,
    /**
     * M-07: verifies an explicit package against the system launcher/installed app list. Only a
     * verified canonical package may be used as an audit target; raw model input never is.
     */
    private val launchAppPackageVerifier: ((String) -> String?)? = null,
    /**
     * M7: structured audit sink matching Agent executeTool's onAudit fields
     * (actionType, risk, decision, finalTargetPackage). Early bridge blocks call it directly;
     * successful execution audits through the executor without duplication. Carries no free text.
     */
    private val audit: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    /** H7-03: elapsedRealtime-domain clock matching LiveToolContext.deadlineElapsedMs. */
    private val elapsedRealtimeClock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private fun deadlineExpired(context: LiveToolContext): Boolean {
        val deadline = context.deadlineElapsedMs ?: return false
        return elapsedRealtimeClock() >= deadline
    }

    private fun timeoutOutcome(
        call: RealtimeToolCall,
        context: LiveToolContext,
        message: String,
    ): LiveToolOutcome {
        val snap = safeSnapshot(context)
        return LiveToolOutcome(
            callId = call.id,
            name = call.name,
            ok = false,
            status = LiveToolOutcome.STATUS_TIMEOUT,
            message = message,
            screenSummary = snap?.summary,
            screenSnapshot = snap,
            nonRetryable = false,
        )
    }

    suspend fun handle(call: RealtimeToolCall, context: LiveToolContext): LiveToolOutcome {
        val name = call.name
        val rawArgs = call.arguments
        val safeContextSnapshot = safeSnapshot(context)

        if (context.isCancelled()) {
            return LiveToolOutcome(
                callId = call.id,
                name = name,
                ok = false,
                status = LiveToolOutcome.STATUS_CANCELLED,
                message = "工具调用已取消，未执行。",
                screenSummary = safeContextSnapshot?.summary,
                screenSnapshot = safeContextSnapshot,
            )
        }
        // H7-03: the frozen absolute deadline is rechecked before finish/confirmation/dispatch.
        if (deadlineExpired(context)) {
            return timeoutOutcome(call, context, "会话剩余时间不足，未执行动作。")
        }

        if (name == "finish") {
            val finishArgs = when (val norm = LiveToolSchema.validateAndNormalize(name, rawArgs)) {
                is ToolArgumentValidator.Result.Valid -> norm.args
                is ToolArgumentValidator.Result.Invalid -> return error(call, context, norm.error)
            }
            val summary = finishArgs.string("summary")?.trim().orEmpty()
            if (summary.isEmpty()) return error(call, context, "finish 缺少必填参数：summary")
            if (deadlineExpired(context)) {
                return timeoutOutcome(call, context, "会话剩余时间不足，未接受完成结果。")
            }
            val snap = if (context.blockedCode != null || context.sensitiveFieldPage) null else safeSnapshot(context)
            return LiveToolOutcome(
                callId = call.id,
                name = name,
                ok = true,
                status = LiveToolOutcome.STATUS_OK,
                message = summary,
                screenSummary = snap?.summary,
                screenSnapshot = snap,
            )
        }

        // A fixed-duration wait reads nothing and has no side effect, so DroidCue's own UI block
        // cannot prevent it (same as navigation tools leaving the self screen).
        val screenIndependentWait = name == WaitPolicy.TOOL_NAME &&
            context.blockedCode == ScreenAccessPolicy.CODE_SELF_APP
        if (!screenIndependentWait) {
            context.blockedCode?.let { code ->
                val block = context.block ?: LiveBlock(
                    code = code,
                    message = context.blockedMessage.orEmpty(),
                    packageName = context.blockedPackageName,
                )
                val decision = when (code) {
                    LiveToolOutcome.STATUS_BLOCKED_PROTECTED -> "blocked_protected_app"
                    LiveToolOutcome.STATUS_BLOCKED_SENSITIVE -> "blocked_sensitive_app"
                    ScreenAccessPolicy.CODE_SYSTEM_DIALOG -> "blocked_system_dialog"
                    else -> null
                }
                // M8/M-08: audit attribution uses only the package actually hit by the block; the
                // code and package are taken from the same immutable block object.
                if (decision != null) {
                    val risk = if (decision == "blocked_system_dialog") "security" else RiskLevel.SECURITY.label
                    runCatching {
                        audit(call.name, risk, decision, LiveLog.auditTargetOrUnknown(block.packageName))
                    }
                }
                return blocked(
                    call,
                    context,
                    code = code,
                    message = context.blockedMessage?.ifBlank { null } ?: block.message.ifBlank {
                        "当前界面受保护或已锁屏，DroidCue 已暂停读取与操作。"
                    },
                )
            }
        }
        val rawContextSnapshot = context.snapshot
        val scanIncomplete = rawContextSnapshot?.sensitiveScanIncomplete == true ||
            safeContextSnapshot?.sensitiveScanIncomplete == true ||
            context.receiptSnapshot?.sensitiveScanIncomplete == true
        val sensitivePage = context.sensitiveFieldPage || rawContextSnapshot?.hasSensitiveField == true ||
            scanIncomplete
        if (sensitivePage) {
            return LiveToolOutcome(
                callId = call.id,
                name = name,
                ok = false,
                status = LiveToolOutcome.STATUS_NEEDS_USER,
                message = if (scanIncomplete) SCAN_INCOMPLETE_MESSAGE else PASSWORD_PAGE_MESSAGE,
                screenSummary = null,
                screenSnapshot = null,
            )
        }

        val snapshot = context.snapshot
        // H17/M3: a system permission/install dialog on the CURRENT screen blocks every tool.
        // launch_app target checks use the FINAL resolved package below (also for app display names).
        val systemDialog = ScreenAccessPolicy.systemDialogPackage(
            snapshot?.packageName.orEmpty(),
            snapshot?.windowPackages.orEmpty(),
        )
        if (systemDialog != null) {
            return blockedSystemDialog(call, context, systemDialog)
        }
        // DroidCue's own overlay is a first-party control: it needs no target snapshot, no
        // confirmation, and must work even while the target screen is loading or unavailable.
        if (name == OverlayControlPolicy.TOOL_NAME) {
            val args = when (val norm = LiveToolSchema.validateAndNormalize(name, rawArgs)) {
                is ToolArgumentValidator.Result.Valid -> norm.args
                is ToolArgumentValidator.Result.Invalid -> return error(call, context, norm.error)
            }
            if (deadlineExpired(context)) return timeoutOutcome(call, context, "会话剩余时间不足，未执行动作。")
            val result = try {
                executor.execute(call.copy(arguments = args), context.copy(approval = null), false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LiveExecutionResult(
                    ok = false,
                    status = LiveToolOutcome.STATUS_ERROR,
                    message = "悬浮窗控制失败：${e.message ?: "未知错误"}",
                )
            }
            if (context.isCancelled()) return cancelledOutcome(call, context)
            val expired = deadlineExpired(context)
            val ok = result.ok && !expired
            val status = when {
                !result.ok -> result.status
                expired -> LiveToolOutcome.STATUS_TIMEOUT
                else -> result.status
            }
            val message = if (result.ok && expired) "任务剩余时间不足，未接受执行结果" else result.message
            val blocked = result.block != null || result.screenBlockCode != null
            val snap = if (blocked) null else safeSnapshot(context)
            return LiveToolOutcome(
                callId = call.id,
                name = name,
                ok = ok,
                status = status,
                message = message,
                screenSummary = snap?.summary,
                screenSnapshot = snap,
                screenBlockCode = result.screenBlockCode,
                screenBlockMessage = result.screenBlockMessage,
                blockedPackageName = result.blockedPackageName,
                block = result.block,
                actionDispatched = result.actionDispatched,
                nonRetryable = !ok && (result.actionOutcomeUnknown || (expired && result.actionDispatched)),
            )
        }
        val needsSnapshot = name !in setOf("launch_app", "open_url", "finish", WaitPolicy.TOOL_NAME)
        if (needsSnapshot) {
            if (snapshot == null) {
                return error(call, context, "当前没有可用界面快照，请等待画面同步后再试")
            }
            val receiptSnapshot = safeSnapshot(context) ?: snapshot
            val providedSnapshotId = rawArgs.string("snapshotId")?.trim().orEmpty()
            if (providedSnapshotId.isEmpty()) {
                return LiveToolOutcome(
                    callId = call.id,
                    name = name,
                    ok = false,
                    status = LiveToolOutcome.STATUS_SNAPSHOT_STALE,
                    message = "snapshot_stale：缺少 snapshot_id，无法确定动作依据的界面快照。请使用最新界面摘要中的 snapshot_id 重试。",
                    screenSummary = receiptSnapshot.summary,
                    screenSnapshot = receiptSnapshot,
                )
            }
            if (providedSnapshotId != snapshot.snapshotId) {
                return LiveToolOutcome(
                    callId = call.id,
                    name = name,
                    ok = false,
                    status = LiveToolOutcome.STATUS_SNAPSHOT_STALE,
                    message = "snapshot_stale：动作依据的不是最新界面快照，请根据最新界面摘要重新决定。",
                    screenSummary = receiptSnapshot.summary,
                    screenSnapshot = receiptSnapshot,
                )
            }
        }
        val args = when (val norm = LiveToolSchema.validateAndNormalize(name, rawArgs)) {
            is ToolArgumentValidator.Result.Valid -> norm.args
            is ToolArgumentValidator.Result.Invalid -> return error(call, context, norm.error)
        }
        LiveToolPolicy.validateArgs(name, args)?.let { validationError ->
            return error(call, context, validationError)
        }
        var verifiedLaunchTarget: String? = null
        val resolvedLaunchTarget: String? = if (name == "launch_app") {
            val launchArgs = LaunchAppPolicy.parse(args) ?: return error(call, context, LaunchAppPolicy.NEEDS_ARG_ERROR)
            if (launchArgs.packageName != null) {
                // L1: explicit package only matches package names through the same normalization
                // used by Agent (never display labels); unmatched keeps the original value.
                val rawPackage = launchArgs.packageName
                val normalized = runCatching { launchAppPackageNormalizer?.invoke(rawPackage) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: rawPackage
                // M-07: audit/block attribution accepts only a system-verified canonical package.
                // M-07: only an installed/system-verified canonical package (or the normalizer's
                // canonical case correction, which itself requires a system package match) may be
                // audited; hard-protected/sensitive/system-dialog names are NOT a verification bypass.
                val verifiedBySystem = runCatching { launchAppPackageVerifier?.invoke(rawPackage) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                val verified = verifiedBySystem ?: if (launchAppPackageVerifier == null) {
                    normalized.takeIf { it != rawPackage && it.equals(rawPackage, ignoreCase = true) }
                } else {
                    null
                }
                verifiedLaunchTarget = verified
                normalized
            } else {
                val appName = launchArgs.appName!!
                when (val match = launchAppResolver(appName)) {
                    is LaunchAppPolicy.Match.Unique -> {
                        verifiedLaunchTarget = match.packageName
                        match.packageName
                    }
                    LaunchAppPolicy.Match.NotFound -> return error(call, context, LaunchAppPolicy.notFoundMessage(appName))
                    is LaunchAppPolicy.Match.Ambiguous ->
                        return error(call, context, LaunchAppPolicy.ambiguousMessage(appName, match.packages))
                    null -> null
                }
            }
        } else {
            null
        }
        val launchAuditTarget: String? = if (name == "launch_app") {
            verifiedLaunchTarget?.takeIf { it.isNotBlank() } ?: LiveLog.UNKNOWN_TARGET
        } else {
            null
        }
        val effectiveArgs = if (name == "launch_app" && resolvedLaunchTarget != null) {
            buildJsonObject { put("package", resolvedLaunchTarget) }
        } else {
            args
        }

        val elementId = args.int("elementId")
        val element = elementId?.let { id -> snapshot?.elements?.firstOrNull { it.id == id } }
        if (elementId != null && snapshot != null && element == null) {
            return error(call, context, "elementId $elementId 不在当前界面快照中，请使用最新界面摘要中的编号")
        }
        if (name == "tap" && element == null && (args.number("x") == null || args.number("y") == null)) {
            return error(call, context, "tap 需要 elementId 或归一化 x/y 坐标")
        }
        if (name == "set_toggle" && (element == null || element.source == "ocr" || !element.checkable)) {
            return error(call, context, "set_toggle 需要当前快照中有效的开关 elementId")
        }
        if ((name == "type" || name == "clear_text")) {
            if (element == null) return error(call, context, "$name 需要当前快照中有效的输入框 elementId")
            if (element.source == "ocr") return error(call, context, OCR_INPUT_UNSUPPORTED)
            if (!element.editable) return error(call, context, "目标元素不是可编辑输入框，未执行输入")
        }
        if (name == "long_press" && element == null) {
            return error(call, context, "long_press 需要当前快照中有效的 elementId")
        }

        if (needsSnapshot && snapshot == null) {
            return error(call, context, "当前没有可用界面快照，请等待画面同步后再试")
        }
        val realElement = element?.takeIf { it.source != "ocr" }
        val coordinateAction = ActionRiskPolicy.isCoordinateAction(name, realElement != null)
        if (snapshot != null && coordinateAction && snapshot.secureState != SecureScreenState.ALLOWED) {
            val secure = snapshot.secureState == SecureScreenState.SECURE_BLOCKED
            // M4: error receipts always use the newest safe observation in the batch.
            val receipt = safeSnapshot(context)
            return LiveToolOutcome(
                callId = call.id,
                name = name,
                ok = false,
                status = LiveToolOutcome.STATUS_SECURE_BLOCKED,
                message = if (secure) {
                    "FLAG_SECURE 页面不支持基于坐标的操作，请使用界面树元素或由用户自行操作。"
                } else {
                    "尚未确认页面是否禁止截屏，禁止基于坐标的操作，请等待新一轮画面同步后再试。"
                },
                screenSummary = receipt?.summary,
                screenSnapshot = receipt,
            )
        }

        val targetPackage = if (name == "launch_app") resolvedLaunchTarget.orEmpty() else snapshot?.packageName.orEmpty()
        // M3: final resolved package is checked as a system installer/permission component,
        // consistently for explicit package and app display-name paths.
        if (name == "launch_app" && ProtectedApps.isSystemDialog(targetPackage)) {
            return blockedSystemDialog(call, context, targetPackage, auditTargetPackage = launchAuditTarget)
        }
        if (name == "open_url" && ProtectedApps.isProtectedUrl(args.string("url"))) {
            return blocked(
                call,
                context,
                code = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
                message = "微信（com.tencent.mm）在硬保护名单中，禁止通过链接打开。",
                targetPackage = "com.tencent.mm",
                auditRisk = RiskLevel.SECURITY.label,
                auditDecision = "blocked_protected_app",
            )
        }
        if (ProtectedApps.isHardProtected(targetPackage) || ProtectedApps.isHardProtected(snapshot?.packageName)) {
            val fromLaunch = targetPackage.takeIf { name == "launch_app" && ProtectedApps.isHardProtected(it) } != null
            val pkg = targetPackage.takeIf { ProtectedApps.isHardProtected(it) } ?: snapshot?.packageName.orEmpty()
            return blocked(
                call,
                context,
                code = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
                message = "微信（com.tencent.mm）在当前版本硬保护名单中，不读取、不截图、不启动、不操作。",
                targetPackage = pkg,
                auditRisk = RiskLevel.SECURITY.label,
                auditDecision = "blocked_protected_app",
                auditTargetPackage = if (fromLaunch) launchAuditTarget else null,
            )
        }
        if (ProtectedApps.isSensitive(targetPackage) || ProtectedApps.isSensitive(snapshot?.packageName)) {
            val fromLaunch = targetPackage.takeIf { name == "launch_app" && ProtectedApps.isSensitive(it) } != null
            val pkg = targetPackage.takeIf { ProtectedApps.isSensitive(it) } ?: snapshot?.packageName.orEmpty()
            return blocked(
                call,
                context,
                code = LiveToolOutcome.STATUS_BLOCKED_SENSITIVE,
                message = "「${ProtectedApps.displayName(pkg)}」属于敏感 App，默认禁止自动操作，请交给自己处理。",
                targetPackage = pkg,
                auditRisk = RiskLevel.SECURITY.label,
                auditDecision = "blocked_sensitive_app",
                auditTargetPackage = if (fromLaunch) launchAuditTarget else null,
            )
        }

        val description = LiveToolPolicy.describe(name, effectiveArgs, element, snapshot, targetPackage)
        if (SelfAppSafetyPolicy.isSecretOperation(
                actionName = name,
                targetText = description.riskText,
                actionSummary = description.actionSummary,
                hasSecretControls = snapshot?.hasSecretControls == true,
            )
        ) {
            return blocked(
                call,
                context,
                code = SelfAppSafetyPolicy.CODE_SECRET_OPERATION,
                message = SelfAppSafetyPolicy.SECRET_OPERATION_MESSAGE,
                targetPackage = description.targetPackage,
                auditRisk = RiskLevel.SECURITY.label,
                auditDecision = "blocked_secret_operation",
                auditTargetPackage = if (name == "launch_app") launchAuditTarget else null,
            )
        }
        val tapIntent = LiveToolPolicy.tapIntent(name, args, element, snapshot)
        val hitElement = tapIntent?.target?.let { hit ->
            snapshot?.riskElements?.firstOrNull { it.id == hit.id }
                ?: snapshot?.elements?.firstOrNull { it.id == hit.id }
        }
        val swipeTargetFingerprint = if (name == "swipe") {
            LiveToolPolicy.swipeIntent(name, args, snapshot)?.targets?.mapNotNull { target ->
                val element = snapshot?.elements?.firstOrNull { it.id == target.id }
                    ?: snapshot?.riskElements?.firstOrNull { it.id == target.id }
                element?.let { realtimeElementIdentity(it) }
            }?.sorted()?.joinToString("|").orEmpty()
        } else {
            ""
        }
        var assessment = safetyGate.assess(
            description.actionSummary,
            description.riskText,
            description.targetPackage,
            context.settings,
            readOnly = description.readOnly,
        )
        if (description.forceConfirm && !assessment.hardProtected && !ProtectedApps.isSensitive(description.targetPackage)) {
            assessment = assessment.copy(
                level = if (assessment.level == RiskLevel.NONE) RiskLevel.CAUTION else assessment.level,
                mustConfirm = true,
                reason = description.forceReason ?: assessment.reason,
            )
        }
        if (assessment.hardProtected) {
            return blocked(
                call,
                context,
                code = LiveToolOutcome.STATUS_BLOCKED_PROTECTED,
                message = "微信（com.tencent.mm）在当前版本硬保护名单中，不读取、不截图、不启动、不操作。",
                targetPackage = description.targetPackage,
                auditRisk = assessment.level.label,
                auditDecision = "blocked_protected_app",
                auditTargetPackage = if (name == "launch_app") launchAuditTarget else null,
            )
        }
        if (ProtectedApps.isSensitive(description.targetPackage) &&
            name in setOf("launch_app", "open_url")
        ) {
            return blocked(
                call,
                context,
                code = LiveToolOutcome.STATUS_BLOCKED_SENSITIVE,
                message = "「${ProtectedApps.displayName(description.targetPackage)}」属于敏感 App，默认禁止自动操作，请交给自己处理。",
                targetPackage = description.targetPackage,
                auditRisk = assessment.level.label,
                auditDecision = "blocked_sensitive_app",
                auditTargetPackage = if (name == "launch_app") launchAuditTarget else null,
            )
        }

        var approvedByUser = false
        var approval: ExternalToolApproval? = null
        if (assessment.mustConfirm) {
            val request = buildConfirmation(
                call = call,
                actionSummary = description.actionSummary,
                riskText = description.riskText,
                snapshot = snapshot,
                targetPackage = description.targetPackage,
                assessment = assessment,
                context = context,
            )
            val choice = try {
                awaitConfirmation(request, context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return LiveToolOutcome(
                    callId = call.id,
                    name = name,
                    ok = false,
                    status = LiveToolOutcome.STATUS_CANCELLED,
                    message = "确认流程异常，未执行动作：${e.message ?: "未知错误"}",
                    screenSummary = safeContextSnapshot?.summary,
                    screenSnapshot = safeContextSnapshot,
                )
            }
            if (context.isCancelled()) {
                return cancelledOutcome(call, context)
            }
            when (choice) {
                ConfirmationChoice.APPROVED -> {
                    approvedByUser = true
                    val targetElement = realElement ?: hitElement
                    val baseTargetFingerprint = targetElement?.let { realtimeElementIdentity(it) }
                        ?.takeIf { it.isNotBlank() } ?: swipeTargetFingerprint
                    val targetFingerprint = approvalTargetFingerprint(
                        baseTargetFingerprint,
                        description.effectiveIdentity,
                    )
                    approval = ExternalToolApproval(
                        callId = call.id,
                        tool = name,
                        arguments = effectiveArgs,
                        snapshotId = snapshot?.snapshotId.orEmpty(),
                        fingerprint = snapshot?.fingerprint.orEmpty(),
                        packageName = description.targetPackage,
                        elementId = realElement?.id,
                        elementLabel = realElement?.let {
                            approvalElementLabel(it.label, it.checkable)
                        },
                        riskLevel = assessment.riskSignature,
                        targetFingerprint = targetFingerprint,
                        targetElementId = targetElement?.id,
                        gestureIdentityIncluded = description.gestureIdentityIncluded,
                        windowIdentity = snapshot?.windowIdentity.orEmpty(),
                    )
                }
                ConfirmationChoice.DENIED -> return LiveToolOutcome(
                    callId = call.id,
                    name = name,
                    ok = false,
                    status = LiveToolOutcome.STATUS_DENIED,
                    message = "用户拒绝确认，未执行该动作。",
                    screenSummary = safeContextSnapshot?.summary,
                    screenSnapshot = safeContextSnapshot,
                )
                ConfirmationChoice.TIMEOUT -> {
                    val seconds = request.timeoutMs / 1000
                    val timeoutLabel = if (seconds >= 1) "${seconds} 秒未确认" else "确认超时"
                    return LiveToolOutcome(
                        callId = call.id,
                        name = name,
                        ok = false,
                        status = LiveToolOutcome.STATUS_TIMEOUT,
                        message = "$timeoutLabel，已自动拒绝，未执行该动作。",
                        screenSummary = safeContextSnapshot?.summary,
                        screenSnapshot = safeContextSnapshot,
                    )
                }
                ConfirmationChoice.TAKE_OVER -> return LiveToolOutcome(
                    callId = call.id,
                    name = name,
                    ok = false,
                    status = LiveToolOutcome.STATUS_DENIED,
                    message = "用户选择自己操作，未执行该动作。",
                    screenSummary = safeContextSnapshot?.summary,
                    screenSnapshot = safeContextSnapshot,
                )
                ConfirmationChoice.CANCELLED -> return LiveToolOutcome(
                    callId = call.id,
                    name = name,
                    ok = false,
                    status = LiveToolOutcome.STATUS_CANCELLED,
                    message = "确认已取消，未执行该动作。",
                    screenSummary = safeContextSnapshot?.summary,
                    screenSnapshot = safeContextSnapshot,
                )
            }
        }

        if (context.isCancelled()) {
            return cancelledOutcome(call, context)
        }
        if (deadlineExpired(context)) {
            return timeoutOutcome(call, context, "会话剩余时间不足，未执行动作。")
        }
        val result = try {
            executor.execute(call.copy(arguments = effectiveArgs), context.copy(approval = approval), approvedByUser)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveExecutionResult(
                ok = false,
                status = LiveToolOutcome.STATUS_ERROR,
                message = "动作执行失败：${e.message ?: "未知错误"}",
            )
        }
        val blockedOrSensitive = result.status == LiveToolOutcome.STATUS_BLOCKED_PROTECTED ||
            result.status == LiveToolOutcome.STATUS_BLOCKED_SENSITIVE ||
            result.status == LiveToolOutcome.STATUS_NEEDS_USER ||
            result.status == LiveToolOutcome.STATUS_DEVICE_LOCKED ||
            result.status == LiveToolOutcome.STATUS_TAKE_OVER
        // A screen that became protected/sensitive/uncertain during execution must not echo old data.
        val freshSnapshot = when {
            blockedOrSensitive -> null
            result.screenBlockCode != null -> null
            result.status == LiveToolOutcome.STATUS_SECURE_BLOCKED -> result.screenSnapshot ?: safeSnapshot(context)
            else -> result.screenSnapshot
        }
        val freshSummary = if (blockedOrSensitive || result.screenBlockCode != null) null
        else result.screenSummary ?: freshSnapshot?.summary
        val resultBlock = result.block ?: when {
            result.screenBlockCode != null -> LiveBlock(
                code = result.screenBlockCode,
                message = result.screenBlockMessage ?: result.message,
                packageName = result.blockedPackageName,
            )
            blockedOrSensitive || result.blockedPackageName.isNotBlank() -> LiveBlock(
                code = result.status,
                message = result.message,
                packageName = result.blockedPackageName,
            )
            else -> null
        }
        // H7-04/H7-03: success acceptance is centralized here too — a result that crossed the
        // absolute deadline or carries an unverified dispatch can never be reported as success or
        // silently retryable (real dispatch facts + human-verification hint are preserved).
        val expiredAtAccept = deadlineExpired(context)
        val unknownOutcome = result.actionOutcomeUnknown
        var finalOk = result.ok
        var finalStatus = result.status
        var finalMessage = result.message
        var finalSnapshot = freshSnapshot
        var finalSummary = freshSummary
        if (finalOk && expiredAtAccept) {
            finalOk = false
            finalStatus = LiveToolOutcome.STATUS_TIMEOUT
            finalMessage = buildString {
                append("任务剩余时间不足，未接受执行结果")
                if (result.actionDispatched) {
                    append("；动作已派发，结果未核实，请人工核实，未自动重试")
                }
            }
            finalSnapshot = null
            finalSummary = null
        } else if (finalOk && unknownOutcome) {
            finalOk = false
            finalStatus = LiveToolOutcome.STATUS_ACTION_FAILED
            finalMessage = if (result.message.contains("人工核实") || result.message.contains("未核实")) {
                result.message
            } else {
                "${result.message}；动作已派发但结果未核实，请人工核实，未自动重试"
            }
        } else if (!finalOk && result.actionDispatched &&
            !finalMessage.contains("人工核实") && !finalMessage.contains("未核实")
        ) {
            finalMessage = "$finalMessage；已派发的动作可能已生效，请人工核实"
        }
        return LiveToolOutcome(
            callId = call.id,
            name = name,
            ok = finalOk,
            status = finalStatus,
            message = finalMessage,
            screenSummary = finalSummary,
            screenSnapshot = finalSnapshot,
            screenBlockCode = resultBlock?.code ?: result.screenBlockCode,
            screenBlockMessage = resultBlock?.message ?: result.screenBlockMessage,
            blockedPackageName = resultBlock?.packageName ?: result.blockedPackageName,
            block = resultBlock,
            actionDispatched = result.actionDispatched,
            freshObservation = !expiredAtAccept && !blockedOrSensitive &&
                result.screenBlockCode == null && result.screenSnapshot != null,
            nonRetryable = unknownOutcome || (expiredAtAccept && result.actionDispatched),
        )
    }

    private fun cancelledOutcome(call: RealtimeToolCall, context: LiveToolContext): LiveToolOutcome {
        val snap = safeSnapshot(context)
        return LiveToolOutcome(
            callId = call.id,
            name = call.name,
            ok = false,
            status = LiveToolOutcome.STATUS_CANCELLED,
            message = "工具调用已取消，未执行。",
            screenSummary = snap?.summary,
            screenSnapshot = snap,
        )
    }

    private fun error(call: RealtimeToolCall, context: LiveToolContext, message: String): LiveToolOutcome {
        val snap = safeSnapshot(context)
        return LiveToolOutcome(
            callId = call.id,
            name = call.name,
            ok = false,
            status = LiveToolOutcome.STATUS_ERROR,
            message = message,
            screenSummary = snap?.summary,
            screenSnapshot = snap,
        )
    }

    private fun blockedSystemDialog(
        call: RealtimeToolCall,
        context: LiveToolContext,
        packageName: String,
        auditTargetPackage: String? = null,
    ): LiveToolOutcome = blocked(
        call = call,
        context = context,
        code = LiveToolOutcome.STATUS_NEEDS_USER,
        message = "当前是系统权限/安装确认弹窗（$packageName），不会代替用户授权，请自行处理。",
        targetPackage = packageName,
        auditRisk = "security",
        auditDecision = "blocked_system_dialog",
        auditTargetPackage = auditTargetPackage,
        screenBlockCode = ScreenAccessPolicy.CODE_SYSTEM_DIALOG,
        screenBlockMessage = "系统权限/安装确认弹窗",
    )

    private fun blocked(
        call: RealtimeToolCall,
        context: LiveToolContext,
        code: String,
        message: String,
        targetPackage: String? = null,
        auditRisk: String? = null,
        auditDecision: String? = null,
        auditTargetPackage: String? = null,
        screenBlockCode: String = code,
        screenBlockMessage: String = message,
    ): LiveToolOutcome {
        val resolvedTarget = auditTargetPackage ?: targetPackage
        val blockedPackage = resolvedTarget?.takeIf { it.isNotBlank() }
            ?: context.blockedPackageName.takeIf { it.isNotBlank() }
        if (resolvedTarget != null && auditDecision != null) {
            runCatching {
                audit(call.name, auditRisk ?: "none", auditDecision, LiveLog.auditTargetOrUnknown(resolvedTarget))
            }
        }
        val block = LiveBlock(
            code = screenBlockCode,
            message = screenBlockMessage,
            packageName = blockedPackage.orEmpty(),
        )
        return LiveToolOutcome(
            callId = call.id,
            name = call.name,
            ok = false,
            status = code,
            message = message,
            // Never echo screen content back when a protected/sensitive target is blocked.
            screenSummary = null,
            screenSnapshot = null,
            screenBlockCode = screenBlockCode,
            screenBlockMessage = screenBlockMessage,
            blockedPackageName = blockedPackage.orEmpty(),
            block = block,
        )
    }

    private fun buildConfirmation(
        call: RealtimeToolCall,
        actionSummary: String,
        riskText: String,
        snapshot: LiveScreenSnapshot?,
        targetPackage: String,
        assessment: RiskAssessment,
        context: LiveToolContext,
    ): ConfirmationRequest {
        val title = when (assessment.level) {
            RiskLevel.MONEY -> "要执行支付相关操作吗？"
            RiskLevel.DELETE -> "要删除这项内容吗？"
            RiskLevel.SEND -> "要发送这条内容吗？"
            RiskLevel.SECURITY -> "要修改安全相关设置吗？"
            RiskLevel.CHANGE -> "要修改这项设置吗？"
            RiskLevel.CAUTION, RiskLevel.NONE -> "要继续这个操作吗？"
        }
        return ConfirmationRequest(
            title = title,
            targetApp = ProtectedApps.displayName(targetPackage.ifBlank { snapshot?.packageName.orEmpty() }),
            action = actionSummary,
            objectText = riskText.replace('\n', ' ').trim().take(140).ifBlank { "（无文本对象）" },
            riskLabel = assessment.level.label,
            riskNote = assessment.reason + "。请在手机悬浮窗或确认弹窗按钮确认（Gemini Live 会话期间不提供语音确认）；MCP 不能代确认。",
            // H7-03: carry the frozen elapsedRealtime absolute deadline into the confirmation
            // request so the wait itself cannot outlive the session/task deadline.
            timeoutMs = context.deadlineElapsedMs?.let { deadline ->
                val remaining = (deadline - elapsedRealtimeClock()).coerceAtLeast(0L)
                minOf(confirmationTimeoutMs, remaining)
            } ?: confirmationTimeoutMs,
            deadlineAtMs = context.deadlineElapsedMs,
            source = ConfirmationSource.LIVE_REALTIME,
            requestId = call.id,
            sessionId = context.sessionId,
            allowedChannels = ConfirmationRequest.PHONE_ONLY_CHANNELS,
        )
    }

    private fun safeSnapshot(context: LiveToolContext): LiveScreenSnapshot? {
        if (context.blockedCode != null) return null
        if (context.sensitiveFieldPage) return null
        // Receipts/summaries prefer the newest safe observation within the batch; snapshotId
        // validation still uses context.snapshot.
        val snap = context.receiptSnapshot ?: context.snapshot ?: return null
        if (snap.hasSensitiveField || snap.sensitiveScanIncomplete) return null
        return snap
    }

    companion object {
        const val DEFAULT_CONFIRMATION_TIMEOUT_MS: Long = 60_000L
        private const val OCR_INPUT_UNSUPPORTED =
            "该元素由截图 OCR 定位，暂不支持直接输入文字，请改用界面树中的输入框"
        const val PASSWORD_PAGE_MESSAGE =
            "当前页面包含密码或验证码输入框。DroidCue 不读取、不输入、不发送，请你自己完成这一步。"
        const val SCAN_INCOMPLETE_MESSAGE = ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE
    }
}

/** Same action/risk wording as AgentEngine.executeTool so SafetyGate classifications stay aligned. */
internal object LiveToolPolicy {
    fun validateArgs(name: String, args: JsonObject): String? = when (name) {
        "tap" -> if (args.int("elementId") == null) {
            ActionRiskPolicy.validateTap(args.number("x"), args.number("y"))
        } else {
            null
        }
        "swipe" -> ActionRiskPolicy.validateSwipe(
            args.number("x1"),
            args.number("y1"),
            args.number("x2"),
            args.number("y2"),
            args.int("durationMs"),
        )
        else -> null
    }

    fun tapIntent(
        name: String,
        args: JsonObject,
        element: RealtimeToolElement?,
        snapshot: LiveScreenSnapshot?,
    ): TapIntent? {
        if (name != "tap" || element != null) return null
        val x = args.number("x")
        val y = args.number("y")
        if (x == null || y == null) return null
        return ActionRiskPolicy.classifyTap(
            riskTargets(snapshot),
            x,
            y,
            snapshot?.width ?: 0,
            snapshot?.height ?: 0,
        )
    }

    private fun riskTargets(snapshot: LiveScreenSnapshot?): List<RiskTarget> {
        val riskSource = snapshot?.riskElements?.takeIf { it.isNotEmpty() } ?: snapshot?.elements.orEmpty()
        return riskSource.mapNotNull { e ->
            val b = e.bounds ?: return@mapNotNull null
            // B2: carry longClickable so Live and Agent candidate sets/identities align.
            // B1: risk label considers every label field, not only the display-priority label;
            // conflict detection uses the semantic label (no placeholder hint).
            RiskTarget(
                e.id, RiskTextPolicy.element(e.text, e.description, e.hint, e.label), b.left, b.top, b.right, b.bottom,
                e.checkable, e.source, e.clickable, e.longClickable, semanticLabelOf(e),
            )
        }
    }

    /**
     * Stable semantic name for Live elements: mirror ScreenElement.semanticLabel without exposing
     * labelHint separately — an accessibility alias on [RealtimeToolElement.label] that is absent
     * from the raw fields wins; otherwise text/description are used and the placeholder hint is
     * excluded.
     */
    private fun semanticLabelOf(e: RealtimeToolElement): String {
        val full = RiskTextPolicy.join(e.text, e.description, e.hint)
        val label = e.label.trim()
        if (label.isNotBlank() && !full.contains(label)) return label
        return RiskTextPolicy.join(e.text, e.description).ifBlank { label.ifBlank { full } }
    }

    fun swipeIntent(
        name: String,
        args: JsonObject,
        snapshot: LiveScreenSnapshot?,
    ): dev.droidcue.app.safety.SwipeIntent? {
        if (name != "swipe") return null
        val x1 = args.number("x1") ?: 0.0
        val y1 = args.number("y1") ?: 0.0
        val x2 = args.number("x2") ?: 0.0
        val y2 = args.number("y2") ?: 0.0
        return ActionRiskPolicy.classifySwipe(
            riskTargets(snapshot), x1, y1, x2, y2, args.int("durationMs"),
            snapshot?.width ?: 0, snapshot?.height ?: 0,
        )
    }

    fun describe(
        name: String,
        args: JsonObject,
        element: RealtimeToolElement?,
        snapshot: LiveScreenSnapshot?,
        targetPackage: String,
    ): LiveToolDescription {
        val elementName = element?.let { readableName(it) }.orEmpty()
        val elementIdArg = args.int("elementId")
        fun label(take: Int): String = element?.let { readableName(it).take(take) } ?: elementIdArg.toString()
        val tapIntent = tapIntent(name, args, element, snapshot)
        val swipeRisk = swipeIntent(name, args, snapshot)
        val explicitTarget = element?.takeIf { it.source != "ocr" }?.let { e ->
            e.bounds?.let { b ->
                RiskTarget(
                    e.id, RiskTextPolicy.element(e.text, e.description, e.hint, e.label),
                    b.left, b.top, b.right, b.bottom, e.checkable, e.source, e.clickable, e.longClickable,
                    semanticLabelOf(e),
                )
            }
        }
        val includeGesture = snapshot?.secureState == SecureScreenState.ALLOWED
        val effectiveTarget = if (explicitTarget != null && name in setOf("tap", "long_press", "set_toggle")) {
            EffectiveTargetPolicy.resolveExplicitWithGesture(
                elements = riskTargets(snapshot),
                target = explicitTarget,
                longPress = name == "long_press",
                toggle = name == "set_toggle" || (name == "tap" && explicitTarget.checkable),
                screenWidth = snapshot?.width ?: 0,
                screenHeight = snapshot?.height ?: 0,
                includeGesture = includeGesture,
            )
        } else {
            null
        }
        val effectiveName = effectiveTarget?.label?.takeIf { it.isNotBlank() } ?: elementName
        val actionSummary = when (name) {
            "tap" -> if (element != null) {
                val state = if (element.checkable) "（当前：${if (element.checked) "开" else "关"}）" else ""
                "点击「${elementName.take(40)}」$state"
            } else {
                val hint = tapIntent?.target?.label?.takeIf { it.isNotBlank() }
                    ?.let { "「${it.replace('\n', ' ').take(30)}」" }.orEmpty()
                "点击坐标 (${args.number("x")?.toInt()},${args.number("y")?.toInt()})$hint"
            }
            "set_toggle" -> if (element != null) {
                val expected = args.bool("value") ?: !element.checked
                val verb = if (expected) "打开" else "关闭"
                "$verb「${elementName.take(40)}」（当前：${if (element.checked) "开" else "关"}）"
            } else "切换开关"
            "long_press" -> "长按「${label(40)}」"
            "type" -> "输入文本到「${label(30)}」"
            "clear_text" -> "清空「${label(30)}」"
            "scroll" -> "滚动页面 ${args.string("direction") ?: "down"}"
            "swipe" -> "滑动屏幕"
            "press_key" -> "按下按键 ${args.string("key") ?: ""}"
            "launch_app" -> "打开 App ${ProtectedApps.displayName(targetPackage)}"
            "open_url" -> "打开链接 ${args.string("url").orEmpty().take(60)}"
            "wait_for" -> "等待「${args.string("text").orEmpty()}」出现"
            WaitPolicy.TOOL_NAME -> "等待 ${args.int("ms") ?: 0} 毫秒"
            else -> name
        }
        val riskText = when (name) {
            "tap", "long_press" -> when {
                element?.checkable == true -> RiskTextPolicy.target(
                    checkable = true,
                    element.label,
                    element.text,
                    element.description,
                    element.hint,
                    effectiveName,
                )
                element != null -> RiskTextPolicy.target(
                    checkable = false,
                    element.label,
                    element.text,
                    element.description,
                    element.hint,
                    effectiveName,
                )
                tapIntent != null -> tapIntent.riskText
                else -> ""
            }
            "set_toggle" -> RiskTextPolicy.target(
                checkable = true,
                element?.label,
                element?.text,
                element?.description,
                element?.hint,
                effectiveName,
            )
            "type", "clear_text" -> RiskTextPolicy.join(
                element?.label,
                element?.text,
                element?.description,
                element?.hint,
            )
            "swipe" -> swipeRisk?.riskText.orEmpty()
            "launch_app" -> ""
            "open_url" -> args.string("url").orEmpty()
            "wait_for" -> args.string("text").orEmpty()
            WaitPolicy.TOOL_NAME -> ""
            "press_key" -> args.string("key").orEmpty()
            else -> ""
        }
        val editableFocusTap = InputInteractionPolicy.isEditableFocusTap(
            name,
            editable = element?.editable == true,
            checkable = element?.checkable == true,
            source = element?.source.orEmpty(),
        )
        val readOnly = when (name) {
            "launch_app", "wait_for", WaitPolicy.TOOL_NAME, "scroll", "press_key",
            "type", "clear_text" -> true
            // Focusing/typing in an ordinary input is not the send/pay decision; the button tap
            // that actually sends/pays is still assessed normally.
            "tap" -> editableFocusTap
            "swipe" -> swipeRisk?.readOnly == true
            else -> false
        }
        // Ordinary taps never require confirmation merely because the tree target is unresolvable
        // (canvas/game pages); risk words in riskText are still assessed by SafetyGate.
        val forceConfirm = (name != "tap" && tapIntent?.forceConfirm == true) ||
            swipeRisk?.forceConfirm == true ||
            (name != "tap" && !editableFocusTap && effectiveTarget?.forceConfirm == true)
        val forceReason = (if (name != "tap" && !editableFocusTap) effectiveTarget?.forceReason else null)
            ?: (if (name != "tap") tapIntent?.forceReason else null)
            ?: swipeRisk?.forceReason
        return LiveToolDescription(
            actionSummary = actionSummary,
            riskText = riskText,
            targetPackage = targetPackage,
            readOnly = readOnly,
            forceConfirm = forceConfirm,
            forceReason = forceReason,
            effectiveIdentity = effectiveTarget?.identity.orEmpty(),
            gestureIdentityIncluded = includeGesture,
        )
    }

    private fun readableName(element: RealtimeToolElement): String {
        val label = element.label.trim()
        if (label.isNotBlank()) return label
        return if (element.checkable) "开关" else "元素"
    }
}

/** Canonical identity of a live snapshot element (matches ScreenElement identity for approvals). */
internal fun realtimeElementIdentity(element: RealtimeToolElement): String = elementIdentity(
    label = element.label,
    text = element.text,
    description = element.description,
    hint = element.hint,
    viewId = element.viewId,
    className = element.className,
    bounds = element.boundsText,
    checkable = element.checkable,
    checked = element.checked,
    clickable = element.clickable,
    longClickable = element.longClickable,
    scrollable = element.scrollable,
    editable = element.editable,
    enabled = element.enabled,
)

private fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.int(name: String): Int? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toIntOrNull()

private fun JsonObject.number(name: String): Double? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toDoubleOrNull()

private fun JsonObject.bool(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
