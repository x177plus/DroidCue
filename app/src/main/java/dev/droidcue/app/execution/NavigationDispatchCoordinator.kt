package dev.droidcue.app.execution

import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.safety.DeepLinkDecision
import dev.droidcue.app.safety.DeepLinkPolicy
import dev.droidcue.app.safety.ProtectedApps

/**
 * N-H01: launch_app/open_url resolution (PackageManager queries, receiver resolution) and final
 * Intent/extras construction can be slow. Every actual startActivity path — direct app launch,
 * unique URL receiver and the system chooser — builds the final Intent first, then re-evaluates
 * cancellation + the real absolute budget deadline + the full pre-dispatch safety guard
 * immediately before dispatch, so an expired/cancelled/protected screen never starts an Activity.
 */
internal class NavigationDispatchCoordinator<R>(
    private val clock: () -> Long,
    private val resolveAppIntent: (String) -> R?,
    private val resolveReceivers: (String) -> List<String>,
    private val buildUrlIntent: (String, String) -> R? = { _, _ -> null },
    private val buildChooserIntent: (String, List<String>) -> R? = { _, _ -> null },
    private val startIntent: (R) -> Throwable?,
    /** Full dispatch guard: lock/protected/sensitive/system dialog/screen identity/sensitive field. */
    private val guardCheck: (() -> ActionResult?)? = null,
    /** Frozen source package (or explicit unknown marker) used when the chooser takes over. */
    private val takeOverSourcePackage: () -> String = { "" },
    private val budgetMaxDurationMs: Long = AgentLoopPolicy.TASK_MAX_DURATION_MS,
) {
    private fun guardFailure(guard: ActionDispatchGuard?, deadlineElapsedMs: Long? = null): ActionResult.Failure? {
        if (guard?.isCancelled?.invoke() == true) {
            return ActionResult.Failure("动作已取消，未派发。", cancelled = true)
        }
        val now = clock()
        val expired = guard?.isBudgetExpired?.invoke() == true ||
            guard?.deadlineElapsedMs?.let { now >= it } == true ||
            (deadlineElapsedMs != null && now >= deadlineElapsedMs)
        if (expired) {
            return ActionResult.Failure(
                AgentLoopPolicy.taskTimeoutMessage(guard?.budgetMaxDurationMs ?: budgetMaxDurationMs),
                cancelled = true,
            )
        }
        return null
    }

    /** Final guard after the final Intent/extras are fully constructed, immediately before startActivity. */
    private fun finalGuard(guard: ActionDispatchGuard?, deadlineElapsedMs: Long?): ActionResult? {
        guardFailure(guard, deadlineElapsedMs)?.let { return it }
        guardCheck?.let { check ->
            val blocked = runCatching { check() }.getOrElse { e ->
                ActionResult.Failure("派发前安全校验失败：${e.message ?: "未知错误"}", cancelled = true)
            }
            if (blocked != null) return blocked
        }
        guardFailure(guard, deadlineElapsedMs)?.let { return it }
        return null
    }

    fun launchApp(
        packageName: String,
        guard: ActionDispatchGuard?,
        deadlineElapsedMs: Long? = null,
    ): ActionResult {
        guardFailure(guard, deadlineElapsedMs)?.let { return it }
        val intent = resolveAppIntent(packageName)
            ?: return ActionResult.Failure("找不到可启动的 App: $packageName")
        // Package resolution/Intent construction may have consumed the remaining budget or the
        // guarded screen may have changed: run the complete guard before startActivity.
        finalGuard(guard, deadlineElapsedMs)?.let { return it }
        val error = startIntent(intent)
        return if (error == null) {
            ActionResult.Success("已打开 ${ProtectedApps.displayName(packageName)}")
        } else {
            ActionResult.Failure("启动失败: ${error.message ?: packageName}")
        }
    }

    fun openUrl(
        url: String,
        guard: ActionDispatchGuard?,
        deadlineElapsedMs: Long? = null,
    ): ActionResult {
        guardFailure(guard, deadlineElapsedMs)?.let { return it }
        val candidates = resolveReceivers(url)
        // Receiver resolution may have consumed the remaining budget.
        guardFailure(guard, deadlineElapsedMs)?.let { return it }
        return when (val decision = DeepLinkPolicy.decide(candidates, url)) {
            is DeepLinkDecision.Blocked -> ActionResult.Blocked(decision.packageName, decision.code, decision.message)
            is DeepLinkDecision.Rejected -> ActionResult.Failure(decision.message)
            is DeepLinkDecision.Open -> {
                val intent = buildUrlIntent(url, decision.packageName)
                    ?: return ActionResult.Failure("无法构造链接启动 Intent")
                finalGuard(guard, deadlineElapsedMs)?.let { return it }
                val error = startIntent(intent)
                if (error == null) {
                    ActionResult.Success("已打开链接（${ProtectedApps.displayName(decision.packageName)}）")
                } else {
                    ActionResult.Failure("打开链接失败: ${error.message}")
                }
            }
            is DeepLinkDecision.Chooser -> {
                // Freeze the real source package (or explicit unknown marker) before building the
                // chooser/extras so a construction pause can never change take-over attribution.
                val sourcePackage = runCatching { takeOverSourcePackage() }.getOrDefault("")
                    .trim().ifBlank { UNKNOWN_SOURCE_PACKAGE }
                val chooser = buildChooserIntent(url, decision.safePackages)
                    ?: return ActionResult.Failure("无法构造系统选择器 Intent")
                finalGuard(guard, deadlineElapsedMs)?.let { return it }
                val error = startIntent(chooser)
                if (error == null) {
                    ActionResult.TakeOver(
                        "存在多个可接收该链接的应用，已交给用户从系统选择器选择打开方式，自动操作已暂停",
                        sourcePackage,
                        decision.safePackages,
                    )
                } else {
                    ActionResult.Failure("打开链接失败: ${error.message}")
                }
            }
        }
    }

    companion object {
        /** Explicit marker when the origin package cannot be determined (never skipped as blank). */
        const val UNKNOWN_SOURCE_PACKAGE: String = "unknown"
    }
}
