package dev.droidcue.app.execution

/**
 * H6 (fourth review): live window observation read from the accessibility service at the final
 * navigation dispatch boundary. It never comes from the old/target snapshot used to build the
 * approval; it is read on the spot from `windows`/`rootInActiveWindow`.
 */
data class LiveWindowObservation(
    val packageName: String,
    val windowIdentity: String,
)

/**
 * Decision for a navigation tool bound to a source window:
 * - [NotRequired]: unbound navigation (e.g. from DroidCue's own UI, no source window identity)
 *   keeps working unchanged;
 * - [Allowed]: the live active window matches the approved source package + window identity;
 * - [Denied]: the live window changed or cannot be read/confirmed (fail closed, return stale).
 */
sealed interface NavigationWindowResult {
    data object NotRequired : NavigationWindowResult
    data object Allowed : NavigationWindowResult
    data class Denied(val message: String) : NavigationWindowResult
}

/** Shared navigation/source-window policy for Agent, Live/external and Workflow execution. */
object NavigationWindowPolicy {
    val NAVIGATION_TOOLS = setOf("launch_app", "open_url")

    fun isNavigationTool(toolName: String): Boolean = toolName in NAVIGATION_TOOLS

    /** Same format as the accessibility snapshot's windowIdentity (window id/title/root class). */
    fun formatWindowIdentity(windowId: Int, title: String?, className: String?): String =
        "id=$windowId|title=${title.orEmpty().trim()}|class=${className.orEmpty().trim()}"

    fun requiresSourceWindowCheck(toolName: String, sourceWindowIdentity: String?): Boolean =
        isNavigationTool(toolName) && !sourceWindowIdentity.isNullOrBlank()

    /**
     * Compares the approval/source-window binding against a LIVE observation. A bound navigation
     * without a readable/confirmable live window is rejected (fail closed). An unbound navigation
     * (blank source window identity) never requires a live read.
     */
    fun evaluateLive(
        toolName: String,
        sourcePackage: String?,
        sourceWindowIdentity: String?,
        live: LiveWindowObservation?,
    ): NavigationWindowResult {
        if (!isNavigationTool(toolName)) return NavigationWindowResult.NotRequired
        val expectedWindow = sourceWindowIdentity?.trim().orEmpty()
        if (expectedWindow.isEmpty()) return NavigationWindowResult.NotRequired
        val expectedPackage = sourcePackage?.trim().orEmpty()
        if (expectedPackage.isEmpty()) {
            return NavigationWindowResult.Denied("无法确认导航来源窗口所属应用，未派发动作。请重新观察。")
        }
        if (live == null) {
            return NavigationWindowResult.Denied("无法读取当前现场窗口身份，未派发动作。请重新观察。")
        }
        val livePackage = live.packageName.trim()
        if (livePackage != expectedPackage) {
            return NavigationWindowResult.Denied("当前前台应用已切换（$livePackage），未派发动作。请重新观察。")
        }
        val liveWindow = live.windowIdentity.trim()
        if (liveWindow.isEmpty() || liveWindow != expectedWindow) {
            return NavigationWindowResult.Denied("所在窗口已切换或无法确认，未派发动作。请重新观察。")
        }
        return NavigationWindowResult.Allowed
    }
}

/** Verifies bound navigation against a live reader (service.windows/rootInActiveWindow). */
class NavigationWindowGate(
    private val readLiveWindow: (expectedPackage: String) -> LiveWindowObservation?,
) {
    fun evaluate(
        toolName: String,
        sourcePackage: String?,
        sourceWindowIdentity: String?,
    ): NavigationWindowResult {
        if (!NavigationWindowPolicy.requiresSourceWindowCheck(toolName, sourceWindowIdentity)) {
            return NavigationWindowResult.NotRequired
        }
        val expectedPackage = sourcePackage?.trim().orEmpty()
        if (expectedPackage.isEmpty()) {
            return NavigationWindowPolicy.evaluateLive(toolName, sourcePackage, sourceWindowIdentity, null)
        }
        val live = runCatching { readLiveWindow(expectedPackage) }.getOrNull()
        return NavigationWindowPolicy.evaluateLive(toolName, sourcePackage, sourceWindowIdentity, live)
    }
}
