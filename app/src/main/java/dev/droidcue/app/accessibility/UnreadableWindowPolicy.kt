package dev.droidcue.app.accessibility

/**
 * Huawei/Android accessibility window lists can contain a persistent rootless application window
 * that is neither active nor focused (observed as `root=null:a=false:f=false:l=1` alongside a
 * fully readable active Huawei Browser window). Such a background ghost must not poison window
 * observations while a foreground application window is readable.
 *
 * Security boundary:
 * - A rootless active/focused window always fails closed.
 * - Rootless background windows fail closed when there is no readable window to stand on.
 */
internal object UnreadableWindowPolicy {
    fun rootlessForegroundIsFatal(active: Boolean, focused: Boolean): Boolean = active || focused

    fun rootlessBackgroundIsFatal(readableWindows: Int, rootlessBackgroundWindows: Int): Boolean =
        rootlessBackgroundWindows > 0 && readableWindows == 0
}
