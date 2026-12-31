package dev.droidcue.app.context

import dev.droidcue.app.accessibility.DroidCueAccessibilityService

/** Reads the current foreground/package/app-stack snapshot from the accessibility service. */
object ContextScreenBridge {
    fun current(): ContextScreenSnapshot? {
        val service = runCatching { DroidCueAccessibilityService.instance }.getOrNull() ?: return null
        val rootPackage = runCatching { service.currentForegroundPackage() }.getOrNull().orEmpty().trim()
        val packageName = rootPackage.ifBlank {
            runCatching { service.lastForegroundPackage() }.getOrNull().orEmpty().trim()
        }
        val appStack = runCatching { service.recentForegroundPackages() }.getOrDefault(emptyList())
        val pageKey = runCatching { service.currentPageKey() }.getOrNull().orEmpty()
        val screenVersion = runCatching { service.currentScreenVersion() }.getOrNull().orEmpty()
        if (packageName.isBlank() && appStack.isEmpty() && pageKey.isBlank() && screenVersion.isBlank()) {
            return null
        }
        return ContextScreenSnapshot(
            packageName = packageName,
            pageKey = pageKey,
            appStack = appStack,
            screenVersion = screenVersion,
        )
    }
}
