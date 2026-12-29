package dev.droidcue.app

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.ui.AppRoot
import dev.droidcue.app.ui.AppViewModel
import dev.droidcue.app.ui.DroidCueTheme

class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by viewModels()
    private val returnToAppPolicy = ReturnToAppPolicy()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.handleIntent(intent)
        setContent {
            DroidCueTheme {
                AppRoot(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        // Screen-off can begin before onStop; record the lock reason as soon as it is observable.
        if (!isChangingConfigurations && isScreenOffOrLocked()) {
            returnToAppPolicy.onBackgrounded(screenOffOrLocked = true)
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            returnToAppPolicy.onBackgrounded(screenOffOrLocked = isScreenOffOrLocked())
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { DroidCueApp.container.updateManager.onAppResumed() }
        val lastAutomationUnlockElapsedMs = runCatching {
            DroidCueApp.container.unlockExecutor.lastAutomationUnlockElapsedMs()
        }.getOrNull()
        if (returnToAppPolicy.consumeUserReturn(lastAutomationUnlockElapsedMs)) {
            val container = DroidCueApp.container
            val activeTask = container.taskEngine.current.value?.takeIf { it.isActive }
            // Only an in-app task is cancelled when the user returns to DroidCue. Real-time/web/MCP
            // tasks may intentionally operate DroidCue itself, so bringing it forward must not abort them.
            val appTaskActive = activeTask != null && activeTask.source == TaskSource.APP
            val frozenRunId = container.workflowRunner.current.value?.takeIf { it.isActive }?.id
            if (!container.confirmationManager.hasPending()) {
                if (container.realtimeSessionManager.state.value.isActive) {
                    container.realtimeSessionManager.stopByReturnToApp()
                }
                if (appTaskActive && activeTask != null) {
                    container.taskEngine.cancelLocalTaskById(activeTask.id, "returned_to_app")
                }
                if (frozenRunId != null) {
                    container.workflowRunner.cancel("returned_to_app", expectedRunId = frozenRunId)
                }
            }
        }
    }

    /**
     * True while the display is off or the keyguard is locked. Both framework queries are sampled
     * defensively: a failing PowerManager query assumes interactive (no suppression), a failing
     * KeyguardManager query assumes unlocked.
     */
    private fun isScreenOffOrLocked(): Boolean {
        val interactive = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        }.getOrDefault(true)
        val keyguardLocked = runCatching {
            (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        }.getOrDefault(false)
        return !interactive || keyguardLocked
    }

    companion object {
        const val EXTRA_OPEN_LIVE_VOICE = "open_live_voice"
        const val EXTRA_OPEN_RECORDER_DRAFT = "open_recorder_draft"
    }
}
