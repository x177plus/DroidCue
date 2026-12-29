package dev.droidcue.app.accessibility

/**
 * Shared pre/post screenshot version verification (B2/H7). Ordinary captures and Live frame
 * captures must both prove that the frozen window/content versions and foreground package did not
 * change across the async screenshot, and that the foreground identity is readable.
 */
object CaptureConsistencyPolicy {
    const val REASON_PACKAGE_UNREADABLE = "界面已切换：无法确认前台应用"
    const val REASON_PACKAGE_CHANGED = "界面已切换，已丢弃本次截图"
    const val REASON_VERSION_CHANGED = "界面已更新，已丢弃本次截图"

    fun verify(
        expectedPackage: String,
        expectedWindowVersion: Long,
        expectedContentVersion: Long,
        afterPackage: String,
        afterWindowVersion: Long,
        afterContentVersion: Long,
    ): String? = when {
        expectedPackage.isBlank() || afterPackage.isBlank() -> REASON_PACKAGE_UNREADABLE
        afterPackage != expectedPackage -> REASON_PACKAGE_CHANGED
        afterWindowVersion != expectedWindowVersion || afterContentVersion != expectedContentVersion ->
            REASON_VERSION_CHANGED
        else -> null
    }
}
