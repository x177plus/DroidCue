package dev.droidcue.app

import android.app.Application
import android.widget.Toast
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.VoiceLine
import dev.droidcue.app.context.ContextRouteKind
import dev.droidcue.app.i18n.UiText
import dev.droidcue.app.task.LiveInstructionRouter
import dev.droidcue.app.task.LiveRouteResult
import dev.droidcue.app.task.SubmitResult
import dev.droidcue.app.voice.VoiceCommandRouter
import dev.droidcue.app.voice.VoiceMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Routes a manually typed overlay command to the active session or starts a new task. */
object OverlayCommandDispatcher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Single-flight lock: concurrent/double-tapped overlay commands never interleave routes. */
    private val routeMutex = Mutex()

    fun dispatch(app: Application, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val container = (app as DroidCueApp).container
        scope.launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    routeMutex.withLock { route(container, trimmed) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                "指令发送失败：${e.message ?: e.javaClass.simpleName}"
            }
            runCatching {
                Toast.makeText(container.app, UiText.translate(message), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun route(container: AppContainer, text: String): String {
        val target = OverlayCommandPolicy.target(
            realtimeActive = container.realtimeSessionManager.isActive(),
            webLiveActive = container.webLiveSession.state.value.active,
            phoneLive = container.voiceManager.state.value.mode == VoiceMode.LIVE,
            taskActive = container.taskEngine.current.value?.isActive == true,
        )
        return when (target) {
            OverlayCommandTarget.REALTIME ->
                if (container.realtimeSessionManager.sendTypedUserText(text)) "已发送" else "实时会话未就绪，指令未发送"
            OverlayCommandTarget.WEB_LIVE -> {
                val result = container.webLiveSession.submitFinal(text)
                result.message.ifBlank { if (result.action == "rejected") "实时指令未发送" else "已发送" }
            }
            OverlayCommandTarget.PHONE_LIVE ->
                if (container.voiceManager.submitTypedLiveText(text)) "已发送" else "实时指令未就绪，指令未发送"
            OverlayCommandTarget.ACTIVE_TASK -> routeActiveTask(container, text)
            OverlayCommandTarget.IDLE -> routeNewTask(container, text)
        }
    }

    private suspend fun routeActiveTask(container: AppContainer, text: String): String {
        val active = container.taskEngine.current.value?.takeIf { it.isActive }
            ?: return routeNewTask(container, text)
        val router: LiveInstructionRouter = container.liveInstructionRouter
        val result = router.routeActive(
            active = active,
            text = text,
            source = TaskSource.APP,
            voiceLine = VoiceLine(text, "instruction"),
        )
        return when (result) {
            is LiveRouteResult.Appended ->
                if (result.reason == "queued_workflow") "已排队，当前自动化结束后执行" else "已追加到当前任务"
            is LiveRouteResult.Replaced -> {
                val label = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                if (label != null) "已切换并开始新任务 · $label" else "已切换并开始新任务"
            }
            is LiveRouteResult.Started -> {
                val label = dev.droidcue.app.context.ContextIntentLabels.fromReason(result.reason)
                if (label != null) "已开始执行 · $label" else "已开始执行"
            }
            is LiveRouteResult.Busy -> result.message
            is LiveRouteResult.Error -> result.message
            is LiveRouteResult.Paused -> "已暂停 · 可说继续或终止操作"
            is LiveRouteResult.Resumed -> "已继续执行"
            is LiveRouteResult.Stopped -> "已终止当前任务"
            LiveRouteResult.Cancelled -> "指令已取消"
        }
    }

    private suspend fun routeNewTask(container: AppContainer, text: String): String {
        // Cancel/pause words with no active task are no-ops: never start a task named "暂停".
        when (VoiceCommandRouter.classify(text, isFinal = true)) {
            VoiceCommandRouter.ControlCommand.CANCEL, VoiceCommandRouter.ControlCommand.PAUSE ->
                return "当前没有正在执行的任务"
            else -> Unit
        }
        val decision = container.contextInstructionResolver.resolveIdle(text)
        if (decision.kind == ContextRouteKind.REJECTED) {
            return decision.errorMessage ?: "指令无法执行"
        }
        val continuation = decision.kind == ContextRouteKind.CONTINUATION
        return when (val result = container.taskEngine.submit(
            text,
            TaskSource.APP,
            continuedFromTaskId = decision.continuedFromTaskId.takeIf { continuation },
            contextBlock = decision.contextBlock.takeIf { continuation },
            contextIntent = decision.intent?.name.takeIf { continuation },
            resolvedPreviousPackage = decision.previousPackage.takeIf {
                decision.kind == ContextRouteKind.PREVIOUS_APP
            },
        )) {
            is SubmitResult.Started -> {
                val label = decision.intentLabel.takeIf { it.isNotBlank() }
                if (label != null) "已开始执行 · $label" else "已开始执行"
            }
            is SubmitResult.Busy -> "当前有任务正在执行，请先等待或终止它"
            is SubmitResult.Cancelled -> result.message
            is SubmitResult.PersistenceUnavailable -> result.message
            is SubmitResult.Error -> result.message
        }
    }
}
