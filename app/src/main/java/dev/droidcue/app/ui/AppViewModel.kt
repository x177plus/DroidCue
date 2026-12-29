package dev.droidcue.app.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.droidcue.app.DroidCueApp
import dev.droidcue.app.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ToastMessage(val id: Long = System.nanoTime(), val text: String)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    val container get() = (getApplication<Application>() as DroidCueApp).container

    /** H12-01/M16-03: epoch + lists + read failure are published as an indivisible snapshot. */
    private val snapshots = UiDataSnapshots(container.db, container.taskEngine, viewModelScope)
    val uiState: StateFlow<UiDataState> = snapshots.state
    val history: StateFlow<HistorySnapshot> = snapshots.history
    val workflows: StateFlow<WorkflowsSnapshot> = snapshots.workflows
    /** H12-01 residual: explicit unavailable state when a persisted-list refresh failed. */
    val readFailure: StateFlow<UiReadFailure?> = snapshots.readFailure
    /** H14-03 residual: observable data generation used by Compose to reset local UI state. */
    val dataEpoch: StateFlow<Long> = snapshots.dataEpoch

    private val _navRequest = MutableStateFlow<String?>(null)
    val navRequest: StateFlow<String?> = _navRequest.asStateFlow()

    private val _toast = MutableStateFlow<ToastMessage?>(null)
    val toast: StateFlow<ToastMessage?> = _toast.asStateFlow()

    private val _showRun = MutableStateFlow(false)
    val showRun: StateFlow<Boolean> = _showRun.asStateFlow()

    init {
        viewModelScope.launch {
            container.db.revision.collect { refreshLists() }
        }
        refreshLists()
    }

    fun refreshLists(): Job = snapshots.refresh()

    fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(MainActivity.EXTRA_OPEN_LIVE_VOICE, false)) {
            _navRequest.value = "live"
        }
        if (intent.getBooleanExtra(MainActivity.EXTRA_OPEN_RECORDER_DRAFT, false)) {
            _navRequest.value = "draft"
        }
        // Do not re-handle the same intent on config changes.
        intent.removeExtra(MainActivity.EXTRA_OPEN_LIVE_VOICE)
        intent.removeExtra(MainActivity.EXTRA_OPEN_RECORDER_DRAFT)
    }

    fun requestNav(target: String) {
        _navRequest.value = target
    }

    fun openRun() {
        _showRun.value = true
    }

    fun closeRun() {
        _showRun.value = false
    }

    fun consumeNavRequest() {
        _navRequest.value = null
    }

    fun showToast(text: String) {
        _toast.value = ToastMessage(text = text)
    }

    fun dismissToast(id: Long) {
        if (_toast.value?.id == id) _toast.value = null
    }
}
