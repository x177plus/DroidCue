package dev.droidcue.app.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.droidcue.app.data.RecordItem
import dev.droidcue.app.data.WorkflowDefinition

/**
 * H14-03 residual: an open workflow editor is bound to the data generation it was opened from.
 * A clear-all-data generation change closes the editor immediately (all local draft/sheet state is
 * discarded with the composable) and [visibleWorkflow] never exposes an old-generation workflow.
 */
data class WorkflowEditorOverlayState(
    val workflow: WorkflowDefinition? = null,
    val epoch: Long = 0L,
) {
    fun open(workflow: WorkflowDefinition, epoch: Long): WorkflowEditorOverlayState =
        WorkflowEditorOverlayState(workflow, epoch)

    fun close(): WorkflowEditorOverlayState = copy(workflow = null)

    fun visibleWorkflow(currentEpoch: Long): WorkflowDefinition? =
        workflow?.takeIf { epoch == currentEpoch }

    fun resetForEpoch(currentEpoch: Long): WorkflowEditorOverlayState =
        if (workflow != null && epoch != currentEpoch) WorkflowEditorOverlayState() else this
}

/**
 * H14-03 residual: all ephemeral Automation-screen state (detail/edit/create sheets, statement
 * draft, immediate-run sheet, lock/delete/trigger confirmations) belongs to one data generation.
 * The composable creates a fresh holder keyed by the observed snapshot epoch; [resetForEpoch]
 * provides the same reset for callers/tests holding a state instance across generations.
 */
@Stable
class AutomationScreenState(initialEpoch: Long) {
    var dataEpoch by mutableStateOf(initialEpoch)
        private set
    var selectedWorkflowId by mutableStateOf<String?>(null)
    var showNewSheet by mutableStateOf(false)
    var showStatementSheet by mutableStateOf(false)
    var statement by mutableStateOf("")
    var generating by mutableStateOf(false)
    var genError by mutableStateOf<String?>(null)
    var manualWorkflow by mutableStateOf<WorkflowDefinition?>(null)
    var manualWorkflowEpoch by mutableStateOf(0L)
    var manualSourceNote by mutableStateOf("")
    var manualDefaultMode by mutableStateOf("once")
    var showLockSheet by mutableStateOf(false)
    var pendingLockEnableFor by mutableStateOf<String?>(null)
    var pendingLockEnableEpoch by mutableStateOf(0L)
    var triggerEditingFor by mutableStateOf<String?>(null)
    var confirmDeleteFor by mutableStateOf<String?>(null)

    fun resetForEpoch(currentEpoch: Long): Boolean {
        if (currentEpoch == dataEpoch) return false
        dataEpoch = currentEpoch
        selectedWorkflowId = null
        showNewSheet = false
        showStatementSheet = false
        statement = ""
        generating = false
        genError = null
        manualWorkflow = null
        manualWorkflowEpoch = 0L
        manualSourceNote = ""
        manualDefaultMode = "once"
        showLockSheet = false
        pendingLockEnableFor = null
        pendingLockEnableEpoch = 0L
        triggerEditingFor = null
        confirmDeleteFor = null
        return true
    }

    fun selectedWorkflow(
        workflows: List<WorkflowDefinition>,
        currentEpoch: Long,
    ): WorkflowDefinition? {
        if (dataEpoch != currentEpoch) return null
        return workflows.firstOrNull { it.id == selectedWorkflowId }
    }

    fun visibleManualWorkflow(currentEpoch: Long = dataEpoch): WorkflowDefinition? =
        manualWorkflow?.takeIf { dataEpoch == currentEpoch && manualWorkflowEpoch == currentEpoch }
}

/**
 * H14-03 residual: history filter/detail/immediate-run state is tied to the displayed history
 * snapshot epoch. A clear resets the filter, closes detail/convert sheets and drops old workflow
 * snapshots instead of leaving old-generation content clickable.
 */
@Stable
class HistoryScreenState(initialEpoch: Long) {
    var dataEpoch by mutableStateOf(initialEpoch)
        private set
    var filterIndex by mutableIntStateOf(0)
    var selectedId by mutableStateOf<String?>(null)
    var manualWorkflow by mutableStateOf<WorkflowDefinition?>(null)
    var manualWorkflowEpoch by mutableStateOf<Long?>(null)
    var manualSourceNote by mutableStateOf("")

    fun resetForEpoch(currentEpoch: Long): Boolean {
        if (currentEpoch == dataEpoch) return false
        dataEpoch = currentEpoch
        filterIndex = 0
        selectedId = null
        manualWorkflow = null
        manualWorkflowEpoch = null
        manualSourceNote = ""
        return true
    }

    fun selectedItem(items: List<RecordItem>, currentEpoch: Long): RecordItem? {
        if (dataEpoch != currentEpoch) return null
        return items.firstOrNull { it.id == selectedId }
    }

    fun visibleManualWorkflow(currentEpoch: Long = dataEpoch): WorkflowDefinition? =
        manualWorkflow?.takeIf {
            dataEpoch == currentEpoch && manualWorkflowEpoch != null && manualWorkflowEpoch == currentEpoch
        }
}
