package dev.droidcue.app.execution

import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.accessibility.ApprovedTargetPolicy
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.PointActionKind
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.SwipePathPolicy
import dev.droidcue.app.safety.SwipeTargetIdentity
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

enum class DispatchDenyKind {
    CANCELLED,
    CONNECTION_STALE,
    BUDGET_EXPIRED,
    DEVICE_LOCKED,
    PROTECTED_APP,
    SENSITIVE_APP,
    SYSTEM_DIALOG,
    SENSITIVE_SCREEN,
    UNKNOWN_SCREEN,
    SCREEN_CHANGED,
}

/** Four-state result of a gesture dispatch attempt (system rejected / interrupted / done / unknown). */
enum class GestureDispatchState {
    /** dispatchGesture() was rejected synchronously: nothing was sent. */
    NOT_ACCEPTED,
    /** System accepted the gesture, then reported it cancelled/interrupted. */
    CANCELLED_AFTER_START,
    /** System accepted and reported the gesture completed. */
    COMPLETED,
    /** System accepted the gesture but its final outcome could not be observed; never auto-replay. */
    UNKNOWN,
}

/**
 * Dispatch phases (B3):
 * - [PRE_DISPATCH]: before the first side effect of an action; exact content version + page
 *   fingerprint binding must still match.
 * - [POST_VERIFY]: read-only verification/readback AFTER a side effect was accepted (its own
 *   expected changes are allowed). This phase NEVER authorizes a side effect.
 * - [POST_DISPATCH]: before a NEW side effect after an earlier side effect of the same action was
 *   accepted (focus -> paste, selection -> cut, retry). Window/package/safety checks PLUS the page
 *   context identity must still match: the window identity (window id/title/class) and a context
 *   fingerprint over all non-target controls (including clickable/editable labels) while excluding
 *   only the approved target's own mutable fields. Pages without any distinguishing evidence are
 *   refused (conservative re-observe); it is not an unconditional Allow.
 */
enum class DispatchPhase {
    PRE_DISPATCH,
    POST_VERIFY,
    POST_DISPATCH,
}

/**
 * B-03: coordinate landing / swipe-path constraint evaluated AFTER overlay suppression settles and
 * immediately before the real dispatchGesture call, using the full live node scan.
 */
data class PointDispatchConstraint(
    val x: Float,
    val y: Float,
    val approvedTargets: List<ElementTargetSpec>?,
    val requireUnidentified: Boolean = false,
    val kind: PointActionKind = PointActionKind.TAP,
)

data class SwipePathConstraint(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val expectedTargets: List<SwipeTargetIdentity>?,
    val requireUnidentified: Boolean = false,
)

/**
 * B-03 pure constraint evaluator shared by the accessibility dispatch boundary and JVM tests: the
 * point/swipe constraints are recomputed from the full live scan AFTER the overlay settle delay.
 */
object DispatchConstraintPolicy {
    fun pointSatisfied(
        constraint: PointDispatchConstraint?,
        targets: List<RiskTarget>?,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean? {
        if (constraint == null) return null
        if (targets == null || screenWidth <= 0 || screenHeight <= 0) return false
        if (constraint.requireUnidentified) {
            val intent = ActionRiskPolicy.classifyPoint(
                targets,
                constraint.x.toDouble() / screenWidth * 1000.0,
                constraint.y.toDouble() / screenHeight * 1000.0,
                screenWidth,
                screenHeight,
                constraint.kind,
            )
            return intent.target == null
        }
        val approved = constraint.approvedTargets ?: return false
        if (approved.isEmpty()) return false
        return ApprovedTargetPolicy.pointMatchesApproved(
            constraint.x,
            constraint.y,
            screenWidth,
            screenHeight,
            targets,
            approved,
            constraint.kind,
        )
    }

    fun swipeSatisfied(
        constraint: SwipePathConstraint?,
        liveTargets: List<RiskTarget>?,
    ): Boolean? {
        if (constraint == null) return null
        if (liveTargets == null) return false
        if (constraint.requireUnidentified) return liveTargets.isEmpty()
        return SwipePathPolicy.matches(constraint.expectedTargets.orEmpty(), liveTargets)
    }
}

/**
 * Caller-supplied cancellation/identity checks evaluated by the accessibility service right before
 * every side effect (including after overlay suppression settles and before every retry).
 */
data class ActionDispatchGuard(
    val isCancelled: () -> Boolean = { false },
    val isConnectionStale: () -> Boolean = { false },
    /** Late-bound task budget check evaluated again at the final dispatch boundary (H7). */
    val isBudgetExpired: () -> Boolean = { false },
    /** Absolute monotonic task/repair deadline in SystemClock.elapsedRealtime domain (N-H01/H-02). */
    val deadlineElapsedMs: Long? = null,
    /** Actual task/automation duration limit used to derive the timeout message at dispatch. */
    val budgetMaxDurationMs: Long = AgentLoopPolicy.TASK_MAX_DURATION_MS,
    val expectedPackage: String? = null,
    /** Content/text-change version the approved screen snapshot corresponded to. */
    val expectedContentVersion: Long? = null,
    /** Page fingerprint of the approved screen snapshot; recomputed at dispatch time. */
    val expectedFingerprint: String? = null,
    /**
     * Page-context fingerprint (all non-target controls incl. clickable/editable labels, package)
     * used before a follow-up side effect after the action's own first dispatch (POST_DISPATCH).
     */
    val expectedContextFingerprint: String? = null,
    /**
     * False when the approved observation's full-range page-context scan was truncated: the page
     * identity cannot be proven, so POST_DISPATCH fails closed and requires a fresh observation.
     */
    val expectedContextComplete: Boolean = true,
    /** Window identity (window id/title/class) of the approved observation (B3). */
    val expectedWindowIdentity: String? = null,
    /**
     * Stable identity of the approved input target whose own mutable fields (text/description/
     * hint/labelHint/checked/bounds) are excluded when computing the current context fingerprint.
     */
    val expectedContextTarget: ElementTargetSpec? = null,
    /**
     * Structural token set for snapshots captured during a sustained animation burst on a dynamic
     * page (non-null enables structural dispatch verification instead of whole-text hashes).
     */
    val expectedDynamicTokens: Set<String>? = null,
    /**
     * Ordinary fast-dispatch target from an unsettled/animated observation: element taps may
     * re-resolve the same semantic target by its live bounds (unique semantic identity required;
     * coordinate constraints are rebased to the live rectangle).
     */
    val allowMovedTarget: Boolean = false,
    /** B-03: final coordinate landing constraint evaluated after the overlay settle delay. */
    val pointConstraint: PointDispatchConstraint? = null,
    /** B-03: final swipe/scroll touched-target constraint evaluated at the dispatch boundary. */
    val swipeConstraint: SwipePathConstraint? = null,
    /**
     * Invoked at the exact moment Android accepts a side effect (node action returned true or a
     * gesture was accepted). Independent from any later postcheck text.
     */
    val onDispatched: () -> Unit = {},
) {
    fun withPointConstraint(constraint: PointDispatchConstraint?): ActionDispatchGuard =
        if (constraint == null) this else copy(pointConstraint = constraint)

    fun withSwipeConstraint(constraint: SwipePathConstraint?): ActionDispatchGuard =
        if (constraint == null) this else copy(swipeConstraint = constraint)

    companion object {
        val NONE = ActionDispatchGuard()
    }
}

/** M-01: bounds the post-confirmation "return to the confirmed app" wait by remaining task budget. */
object ForegroundRestorePolicy {
    const val DEFAULT_WAIT_MS: Long = 2500L

    fun boundedWaitMs(remainingBudgetMs: Long, requestedMs: Long = DEFAULT_WAIT_MS): Long =
        minOf(requestedMs.coerceAtLeast(0L), remainingBudgetMs.coerceAtLeast(0L))

    fun deadlineMs(nowMs: Long, requestedMs: Long = DEFAULT_WAIT_MS, budgetDeadlineMs: Long? = null): Long =
        listOfNotNull(nowMs + requestedMs.coerceAtLeast(0L), budgetDeadlineMs).minOrNull() ?: nowMs
}

/** Point-in-time state evaluated at the last moment before an accessibility side effect. */
data class DispatchCheckState(
    val cancelled: Boolean = false,
    val connectionStale: Boolean = false,
    /** True when the task's monotonic deadline elapsed before this final dispatch boundary. */
    val budgetExpired: Boolean = false,
    /** Actual duration limit of the budget that expired (for accurate timeout wording). */
    val maxDurationMs: Long = AgentLoopPolicy.TASK_MAX_DURATION_MS,
    val deviceLocked: Boolean = false,
    val activePackage: String = "",
    val windowPackages: List<String> = emptyList(),
    val expectedPackage: String? = null,
    /** Sensitive-field scan of all visible windows evaluated at the dispatch boundary. */
    val sensitiveState: FieldScanState = FieldScanState.CLEAN,
    /** Current content/text-change version. */
    val contentVersion: Long = 0L,
    val expectedContentVersion: Long? = null,
    /** Current page fingerprint computed at the dispatch boundary (null if unreadable). */
    val pageFingerprint: String? = null,
    val expectedFingerprint: String? = null,
    /** Current page-context fingerprint for POST_DISPATCH follow-up side effects. */
    val pageContextFingerprint: String? = null,
    val expectedContextFingerprint: String? = null,
    /** False when the dispatch-time full-range page-context scan was truncated/incomplete. */
    val contextEvidenceComplete: Boolean = true,
    /** False when the approved observation's page-context evidence was incomplete. */
    val expectedContextEvidenceComplete: Boolean = true,
    /** Current window identity (window id/title/class) evaluated at the dispatch boundary. */
    val windowIdentity: String? = null,
    val expectedWindowIdentity: String? = null,
    /** True when the current context has non-target semantic text/descriptions as evidence. */
    val contextHasSemanticEvidence: Boolean = false,
    /** B-03: null = unconstrained; false = point/swipe constraint changed at the dispatch boundary. */
    val pointConstraintOk: Boolean? = null,
    val swipePathConstraintOk: Boolean? = null,
    /** PRE_DISPATCH enforces content/fingerprint binding; POST_VERIFY checks safety only. */
    val phase: DispatchPhase = DispatchPhase.PRE_DISPATCH,
    /** True when page verification uses the dynamic structural skeleton instead of text hashes. */
    val requireDynamicStructure: Boolean = false,
    /** Result of the dynamic structural + bound-target live check (false fails closed). */
    val dynamicStructureOk: Boolean = true,
)

sealed interface DispatchDecision {
    data object Allow : DispatchDecision
    /**
     * M-08: immutable attribution captured at the first dispatch decision. [packageName] is the
     * package actually hit by a protection rule (never re-queried later from a changed screen).
     */
    data class Deny(
        val kind: DispatchDenyKind,
        val message: String,
        val packageName: String = "",
    ) : DispatchDecision
}

/**
 * Last-moment dispatch policy shared by the accessibility service and the Live/Agent/Workflow
 * executors (B3/H2). Cancellation, connection generation, lock screen, protected/sensitive apps,
 * system permission/install dialogs, sensitive or unknown pages, an unreadable foreground package
 * and a changed page identity all stop an action before it is dispatched.
 */
object ActionDispatchPolicy {
    /** Consistent wording for any deny observed after a side effect was already accepted. */
    const val POST_DISPATCH_INTERRUPT_SUFFIX = "动作已派发或可能已生效，回读或后续操作被安全策略中断"

    private fun deny(
        state: DispatchCheckState,
        kind: DispatchDenyKind,
        reason: String,
        packageName: String = "",
        retryHint: Boolean = false,
    ): DispatchDecision.Deny {
        val message = when (state.phase) {
            DispatchPhase.PRE_DISPATCH ->
                "$reason，未派发动作${if (retryHint) "，请重新观察" else ""}。"
            DispatchPhase.POST_VERIFY, DispatchPhase.POST_DISPATCH ->
                "$reason；$POST_DISPATCH_INTERRUPT_SUFFIX${if (retryHint) "，请重新观察" else ""}。"
        }
        return DispatchDecision.Deny(kind, message, packageName)
    }

    /** Explicit safety blocks shared by PRE and POST phases (package attribution preserved). */
    private fun safetyDeny(state: DispatchCheckState): DispatchDecision.Deny? {
        if (state.deviceLocked) {
            return deny(state, DispatchDenyKind.DEVICE_LOCKED, "设备已锁屏", state.activePackage)
        }
        val packages = buildList {
            if (state.activePackage.isNotBlank()) add(state.activePackage)
            addAll(state.windowPackages)
        }
        packages.firstOrNull { ProtectedApps.isHardProtected(it) }?.let { pkg ->
            return deny(state, DispatchDenyKind.PROTECTED_APP, "微信（$pkg）在硬保护名单中", pkg)
        }
        packages.firstOrNull { ProtectedApps.isSensitive(it) }?.let { pkg ->
            return deny(state, DispatchDenyKind.SENSITIVE_APP, "「${ProtectedApps.displayName(pkg)}」属于敏感 App", pkg)
        }
        packages.firstOrNull { ProtectedApps.isSystemDialog(it) }?.let { pkg ->
            return deny(
                state, DispatchDenyKind.SYSTEM_DIALOG,
                "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权", pkg,
            )
        }
        if (state.sensitiveState == FieldScanState.SENSITIVE) {
            return deny(
                state, DispatchDenyKind.SENSITIVE_SCREEN,
                "当前页面包含密码或验证码输入框", state.activePackage,
            )
        }
        if (state.sensitiveState == FieldScanState.UNKNOWN) {
            return deny(
                state, DispatchDenyKind.UNKNOWN_SCREEN,
                ScreenAccessPolicy.SCAN_INCOMPLETE_MESSAGE, state.activePackage,
            )
        }
        return null
    }

    fun evaluate(state: DispatchCheckState): DispatchDecision {
        if (state.cancelled) {
            val message = if (state.phase == DispatchPhase.PRE_DISPATCH) "动作已取消，未派发。" else
                "动作已取消；$POST_DISPATCH_INTERRUPT_SUFFIX。"
            return DispatchDecision.Deny(DispatchDenyKind.CANCELLED, message)
        }
        if (state.connectionStale) {
            val message = if (state.phase == DispatchPhase.PRE_DISPATCH) "连接已失效，动作未派发。" else
                "连接已失效；$POST_DISPATCH_INTERRUPT_SUFFIX。"
            return DispatchDecision.Deny(DispatchDenyKind.CONNECTION_STALE, message)
        }
        val postPhase = state.phase == DispatchPhase.POST_VERIFY || state.phase == DispatchPhase.POST_DISPATCH
        if (postPhase) {
            // Round 8: after a side effect was accepted, an already-observed explicit safety
            // block (system dialog/lock/sensitive/hard-protected) wins over generic budget expiry
            // so the real block and needs_user hand-off are not overwritten by a plain timeout.
            safetyDeny(state)?.let { return it }
        }
        if (state.budgetExpired) {
            return DispatchDecision.Deny(
                DispatchDenyKind.BUDGET_EXPIRED,
                AgentLoopPolicy.taskTimeoutMessage(state.maxDurationMs),
            )
        }
        if (!postPhase) {
            // PRE_DISPATCH: budget expiry always stops before dispatch (zero side effects) and
            // keeps precedence over scene blocks, preserving the original deny ordering.
            safetyDeny(state)?.let { return it }
        }
        val expected = state.expectedPackage?.trim().orEmpty()
        if (expected.isNotEmpty()) {
            if (state.activePackage.isBlank()) {
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "无法确认当前前台应用")
            }
            if (state.activePackage != expected) {
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "界面已切换（当前 ${state.activePackage}）")
            }
        }
        if (state.phase == DispatchPhase.POST_VERIFY) {
            // Read-only readback after an accepted side effect: only cancellation, connection,
            // lock, protected/sensitive/system-dialog screens and foreground package are checked.
            return DispatchDecision.Allow
        }
        if (state.pointConstraintOk == false) {
            return deny(state, DispatchDenyKind.SCREEN_CHANGED, "坐标落点控件与批准对象不一致或无法确认")
        }
        if (state.swipePathConstraintOk == false) {
            return deny(state, DispatchDenyKind.SCREEN_CHANGED, "滑动/滚动路径触达控件与批准评估不一致或无法确认")
        }
        if (state.phase == DispatchPhase.POST_DISPATCH) {
            val expectedVersion = state.expectedContentVersion
            if (expectedVersion != null && state.contentVersion < expectedVersion) {
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "界面内容版本回退")
            }
            // Never unconditional Allow: the page context (window identity + all non-target
            // controls incl. clickable/editable labels) must still match the approved observation
            // even though the approved target's own text / IME layout may have changed.
            if (state.requireDynamicStructure) {
                if (!state.dynamicStructureOk) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面结构已变化或无法确认")
                }
            } else {
                if (!state.expectedContextEvidenceComplete || !state.contextEvidenceComplete) {
                    return deny(
                        state, DispatchDenyKind.SCREEN_CHANGED,
                        "页面身份证据不完整或扫描被截断", retryHint = true,
                    )
                }
                val expectedContext = state.expectedContextFingerprint
                if (expectedContext.isNullOrBlank()) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "无法确认页面上下文")
                }
                if (state.pageContextFingerprint == null || state.pageContextFingerprint != expectedContext) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面上下文已变化或无法确认")
                }
            }
            val expectedWindow = state.expectedWindowIdentity?.trim().orEmpty()
            val currentWindow = state.windowIdentity?.trim().orEmpty()
            if (expectedWindow.isNotEmpty()) {
                if (currentWindow.isEmpty() || currentWindow != expectedWindow) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "窗口身份已变化或无法确认")
                }
            } else if (!state.requireDynamicStructure && !state.contextHasSemanticEvidence) {
                // No window identity and no non-target semantic text: the page cannot be
                // distinguished from another same-layout page; require a fresh observation.
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面缺乏足够区分证据", retryHint = true)
            }
            return DispatchDecision.Allow
        }
        val expectedVersion = state.expectedContentVersion
        if (expectedVersion != null && state.contentVersion != expectedVersion) {
            return deny(state, DispatchDenyKind.SCREEN_CHANGED, "界面内容已变化")
        }
        if (state.requireDynamicStructure) {
            // Dynamic animation page: the structural skeleton and bound target were verified live
            // (package/window identity/sensitive scan checks above remain unchanged).
            if (!state.dynamicStructureOk) {
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面结构已变化或无法确认")
            }
        } else {
            val expectedFingerprint = state.expectedFingerprint
            if (expectedFingerprint != null && state.pageFingerprint != expectedFingerprint) {
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面身份已变化或无法确认")
            }
        }
        // H1: pre-dispatch also binds the ORIGINAL window identity and non-target page context
        // (same fail-closed rule as POST_DISPATCH); a same-package/same-layout window switch or
        // same-Activity page switch must never reach the dispatch boundary.
        val expectedWindow = state.expectedWindowIdentity?.trim().orEmpty()
        if (expectedWindow.isNotEmpty()) {
            val currentWindow = state.windowIdentity?.trim().orEmpty()
            if (currentWindow.isEmpty() || currentWindow != expectedWindow) {
                return deny(state, DispatchDenyKind.SCREEN_CHANGED, "窗口身份已变化或无法确认")
            }
        }
        if (!state.requireDynamicStructure) {
            val expectedContext = state.expectedContextFingerprint
            if (expectedContext != null) {
                if (!state.expectedContextEvidenceComplete || !state.contextEvidenceComplete) {
                    return deny(
                        state, DispatchDenyKind.SCREEN_CHANGED,
                        "页面身份证据不完整或扫描被截断", retryHint = true,
                    )
                }
                if (expectedContext.isBlank()) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "无法确认页面上下文")
                }
                if (state.pageContextFingerprint == null || state.pageContextFingerprint != expectedContext) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面上下文已变化或无法确认")
                }
                if (expectedWindow.isEmpty() && !state.contextHasSemanticEvidence) {
                    return deny(state, DispatchDenyKind.SCREEN_CHANGED, "页面缺乏足够区分证据", retryHint = true)
                }
            }
        }
        return DispatchDecision.Allow
    }
}

/**
 * M-08: converts an immutable dispatch denial into an ActionResult without re-reading the live
 * screen. Protected/sensitive/system-dialog attribution is exactly the package captured when the
 * policy first denied the dispatch, even if that app disappeared before conversion.
 */
object DispatchDenyResultPolicy {
    fun toActionResult(deny: DispatchDecision.Deny): ActionResult = when (deny.kind) {
        DispatchDenyKind.CANCELLED, DispatchDenyKind.CONNECTION_STALE, DispatchDenyKind.BUDGET_EXPIRED ->
            ActionResult.Failure(deny.message, cancelled = true)
        DispatchDenyKind.DEVICE_LOCKED ->
            ActionResult.Blocked(deny.packageName, ScreenAccessPolicy.CODE_DEVICE_LOCKED, deny.message)
        DispatchDenyKind.PROTECTED_APP ->
            ActionResult.Blocked(deny.packageName, "protected_app", deny.message)
        DispatchDenyKind.SENSITIVE_APP ->
            ActionResult.Blocked(deny.packageName, "sensitive_app", deny.message)
        DispatchDenyKind.SYSTEM_DIALOG ->
            ActionResult.Blocked(deny.packageName, ScreenAccessPolicy.CODE_SYSTEM_DIALOG, deny.message)
        DispatchDenyKind.SENSITIVE_SCREEN ->
            ActionResult.Blocked(deny.packageName, "sensitive_field_page", deny.message)
        DispatchDenyKind.UNKNOWN_SCREEN ->
            ActionResult.Blocked(deny.packageName, "sensitive_scan_incomplete", deny.message)
        DispatchDenyKind.SCREEN_CHANGED ->
            ActionResult.Failure("snapshot_stale：${deny.message}", stale = true)
    }
}

/**
 * Normalizes the independent dispatch fact into any action result (H1): once Android accepted a
 * side effect, failures/readback mismatches must carry `dispatched=true` even if they were built
 * later from a fresh readback error, so callers never report "not executed" or allow retries.
 */
object DispatchOutcomePolicy {
    /** Rewrites any pre-dispatch denial wording once a side effect was actually accepted. */
    private fun postDispatchMessage(message: String): String {
        if (!message.contains("未派发动作") && !message.contains("动作未派发")) return message
        val reason = message
            .substringBefore("，未派发动作")
            .substringBefore("，动作未派发")
            .removeSuffix("，请重新观察")
            .removeSuffix("。")
            .trimEnd('，', '；', '。', ' ')
        return "$reason；${ActionDispatchPolicy.POST_DISPATCH_INTERRUPT_SUFFIX}。"
    }

    fun withDispatchFact(result: ActionResult, dispatched: Boolean): ActionResult {
        if (!dispatched) return result
        return when (result) {
            is ActionResult.Failure -> result.copy(
                dispatched = true,
                message = postDispatchMessage(result.message),
            )
            is ActionResult.Blocked -> result.copy(
                dispatched = true,
                message = postDispatchMessage(result.message),
            )
            else -> result
        }
    }

    /** A failure after a side effect was accepted (or may have been) is an uncertain outcome. */
    fun isUncertainFailure(failure: ActionResult.Failure): Boolean =
        failure.uncertain || failure.sideEffectStarted
}

/**
 * Coordinates overlay suppression (which includes the settle delay) with a fresh dispatch check
 * taken AFTER suppression settles and immediately before the gesture is sent. Tests can inject the
 * suppression lambda to simulate cancellation / app switch during the settle window.
 */
class ActionDispatchBoundary(
    private val state: () -> DispatchCheckState,
    private val suppressOverlay: suspend (suspend () -> Boolean) -> Boolean = { block -> block() },
    private val onDispatched: () -> Unit = {},
) {
    data class Outcome(
        val dispatched: Boolean,
        val gestureStarted: Boolean,
        val denied: DispatchDecision.Deny?,
        val gestureState: GestureDispatchState = if (gestureStarted) GestureDispatchState.COMPLETED else GestureDispatchState.NOT_ACCEPTED,
    )

    /** Legacy boolean gesture result: true => completed, false => not accepted by the system. */
    suspend fun dispatch(gesture: suspend () -> Boolean): Outcome =
        dispatchGesture { if (gesture()) GestureDispatchState.COMPLETED else GestureDispatchState.NOT_ACCEPTED }

    /**
     * Dispatches a gesture and preserves the actual four-state outcome. On coroutine cancellation
     * after the gesture callback begins, the result is [GestureDispatchState.UNKNOWN] (the caller
     * sees CancellationException, but the boundary never reports a safe "not started" state).
     */
    suspend fun dispatchGesture(gesture: suspend () -> GestureDispatchState): Outcome =
        dispatchGestureWithAcceptance { gesture() }

    /**
     * H2: [gesture] receives an acceptance callback that MUST be invoked at the exact moment the
     * platform accepts the gesture (dispatchGesture returned true), BEFORE its completion callback
     * arrives. The boundary guarantees [onDispatched] runs at most once either through that
     * callback or when the gesture returns a started state.
     */
    suspend fun dispatchGestureWithAcceptance(
        gesture: suspend (onAccepted: () -> Unit) -> GestureDispatchState,
    ): Outcome {
        var denied: DispatchDecision.Deny? = null
        var gestureState = GestureDispatchState.NOT_ACCEPTED
        var attempted = false
        val notified = AtomicBoolean(false)
        val notify = {
            if (notified.compareAndSet(false, true)) runCatching { onDispatched() }
        }
        val ok = suppressOverlay {
            // B-03: state() is evaluated AFTER the overlay settle delay and immediately before
            // dispatchGesture; the service's state provider re-scans the full live node range and
            // recomputes point/swipe constraints there, so a late-moving control fails closed.
            when (val decision = ActionDispatchPolicy.evaluate(state())) {
                is DispatchDecision.Deny -> {
                    denied = decision
                    false
                }
                DispatchDecision.Allow -> {
                    attempted = true
                    gestureState = try {
                        gesture { notify() }
                    } catch (e: CancellationException) {
                        if (attempted) gestureState = GestureDispatchState.UNKNOWN
                        throw e
                    } catch (_: Exception) {
                        GestureDispatchState.UNKNOWN
                    }
                    if (gestureState != GestureDispatchState.NOT_ACCEPTED) notify()
                    gestureState == GestureDispatchState.COMPLETED
                }
            }
        }
        val started = attempted && gestureState != GestureDispatchState.NOT_ACCEPTED
        return Outcome(
            dispatched = ok,
            gestureStarted = started,
            denied = denied,
            gestureState = gestureState,
        )
    }
}

/** Element-backed actions vs coordinate gesture fallbacks (H6 / FLAG_SECURE tri-state). */
object ElementActionPolicy {
    sealed interface Fallback {
        data object Gesture : Fallback
        data class Fail(val message: String) : Fallback
    }

    /**
     * FLAG_SECURE (and not-yet-probed) pages allow only node-level actions; a failed/unavailable
     * node action must never degrade into a coordinate tap/long-press/swipe.
     */
    fun gestureFallback(
        secureState: SecureScreenState,
        nodeActionSucceeded: Boolean,
        nodeAvailable: Boolean,
    ): Fallback = when {
        nodeActionSucceeded -> Fallback.Fail("已由节点动作完成")
        secureState == SecureScreenState.SECURE_BLOCKED && !nodeAvailable ->
            Fallback.Fail("FLAG_SECURE 页面目标元素不存在或不可用，禁止坐标手势")
        secureState == SecureScreenState.SECURE_BLOCKED ->
            Fallback.Fail("FLAG_SECURE 页面节点动作失败，禁止退化为坐标手势")
        secureState == SecureScreenState.UNPROBED && !nodeAvailable ->
            Fallback.Fail("尚未确认页面是否禁止截屏，目标元素不可用，禁止坐标手势")
        secureState == SecureScreenState.UNPROBED ->
            Fallback.Fail("尚未确认页面是否禁止截屏，禁止退化为坐标手势")
        else -> Fallback.Gesture
    }

    fun allowGestureFallback(
        secureState: SecureScreenState,
        nodeActionSucceeded: Boolean,
        nodeAvailable: Boolean,
    ): Boolean = gestureFallback(secureState, nodeActionSucceeded, nodeAvailable) is Fallback.Gesture
}

/**
 * Production node-action + fallback runner shared by tap/long-press/scroll/set-toggle paths. It is
 * injectable so tests exercise the real decision and count actual gesture executions instead of
 * re-implementing the branch.
 */
class ElementGestureExecutor(
    private val nodeAction: () -> Boolean,
    private val gestureAction: suspend () -> GestureDispatchState,
    private val onGestureOutcome: (GestureDispatchState) -> Unit = {},
) {
    suspend fun execute(secureState: SecureScreenState, nodeAvailable: Boolean): Result {
        val nodeSucceeded = nodeAction()
        if (nodeSucceeded) return Result.NodeCompleted
        return when (val fallback = ElementActionPolicy.gestureFallback(secureState, false, nodeAvailable)) {
            is ElementActionPolicy.Fallback.Fail -> Result.Failed(fallback.message)
            ElementActionPolicy.Fallback.Gesture -> {
                val state = gestureAction()
                onGestureOutcome(state)
                Result.GestureAttempted(state)
            }
        }
    }

    sealed interface Result {
        data object NodeCompleted : Result
        data class GestureAttempted(val state: GestureDispatchState) : Result
        data class Failed(val message: String) : Result
    }
}
