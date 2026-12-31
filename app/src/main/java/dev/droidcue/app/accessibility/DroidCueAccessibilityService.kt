package dev.droidcue.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.droidcue.app.DroidCueApp
import dev.droidcue.app.agent.AgentLoopPolicy
import dev.droidcue.app.agent.CanvasTapPolicy
import dev.droidcue.app.agent.DroidCueDiag
import dev.droidcue.app.data.Selector
import dev.droidcue.app.execution.ActionDispatchBoundary
import dev.droidcue.app.execution.AutomationTimingPolicy
import dev.droidcue.app.execution.ActionDispatchGuard
import dev.droidcue.app.execution.ActionDispatchPolicy
import dev.droidcue.app.execution.DispatchCheckState
import dev.droidcue.app.execution.DispatchConstraintPolicy
import dev.droidcue.app.execution.DispatchDecision
import dev.droidcue.app.execution.DispatchDenyResultPolicy
import dev.droidcue.app.execution.DispatchDenyKind
import dev.droidcue.app.execution.DispatchOutcomePolicy
import dev.droidcue.app.execution.DispatchPhase
import dev.droidcue.app.execution.ElementActionPolicy
import dev.droidcue.app.execution.ElementGestureExecutor
import dev.droidcue.app.execution.ForegroundRestorePolicy
import dev.droidcue.app.execution.GestureDispatchState
import dev.droidcue.app.execution.LiveWindowObservation
import dev.droidcue.app.execution.PointDispatchConstraint
import dev.droidcue.app.execution.SwipePathConstraint
import dev.droidcue.app.execution.NavigationDispatchCoordinator
import dev.droidcue.app.execution.NavigationWindowPolicy
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.DeepLinkDecision
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.DeepLinkPolicy
import dev.droidcue.app.safety.FieldScanState
import dev.droidcue.app.safety.TapIntent
import dev.droidcue.app.safety.LockWindowBinding
import dev.droidcue.app.safety.LockWindowIdentity
import dev.droidcue.app.safety.PointActionKind
import dev.droidcue.app.safety.ProtectedApps
import dev.droidcue.app.safety.RiskTextPolicy
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.ScrollExecutionPolicy
import dev.droidcue.app.safety.ScrollGesturePolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.SelfAppSafetyPolicy
import dev.droidcue.app.safety.SwipePathPolicy
import dev.droidcue.app.safety.SwipeTargetIdentity
import dev.droidcue.app.safety.UnlockWindowPolicy
import dev.droidcue.app.service.TapMarkerOverlay
import dev.droidcue.app.service.TaskOverlayController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

open class DroidCueAccessibilityService : AccessibilityService() {

    private val snapshotCounter = AtomicLong(0)
    private val windowChangeCounter = AtomicLong(0)
    /** Semantic content version: bumps on meaningful screen changes, not animation noise bursts. */
    private val contentChangeCounter = AtomicLong(0)
    /** Raw invalidating content events (including suppressed animation noise) for scan freshness. */
    private val rawContentEventCounter = AtomicLong(0)
    private val contentEventNoisePolicy = ContentEventNoisePolicy()
    private val tapMarker by lazy { TapMarkerOverlay(this) }
    @Volatile private var lastPackage: String? = null
    @Volatile private var connected: Boolean = false
    /** Bounded recent foreground app ring (own package/IME/system dialogs filtered). */
    private val foregroundHistory = dev.droidcue.app.context.ContextForegroundHistory(maxSize = 4)
    /** Latest captured page fingerprint for context pageKey freshness. */
    @Volatile private var lastPageFingerprint: String = ""
    private val userInteractionTracker = UserInteractionTracker()
    /** Throttled accessibility event counters (package|eventType|contentChangeTypes) for diagnostics. */
    private val eventDiagCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    @Volatile private var eventDiagFlushAt: Long = 0L
    @Volatile private var lastWindowScanDiagAt: Long = 0L
    private val elementDiagLogCount = AtomicLong(0)

    /**
     * Dedicated unlock capability (H4): created only inside [withUnlockInjection] and accepted only
     * by the explicit unlock input methods. Ordinary capture/actions never honor it.
     */
    class UnlockSession internal constructor(internal val id: Long) {
        @Volatile internal var boundWindow: LockWindowBinding? = null
        /** Credential kind being injected ("pin" | "pattern"), validated on every injection (H9). */
        @Volatile internal var credentialKind: String? = null
    }
    private val unlockSessionCounter = AtomicLong(0)
    @Volatile private var activeUnlockSession: UnlockSession? = null

    /**
     * Cached three-state sensitive-field scan keyed by BOTH window-change and content-change
     * versions (M12/H4). UNKNOWN results are never cached so uncertainty cannot stick indefinitely.
     */
    private val scanCache = SensitiveScanCache()

    /** Set by recorder; kept nullable so the service can run independently. */
    @Volatile var eventListener: ((AccessibilityEvent, DroidCueAccessibilityService) -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        instance = this
        _connected.value = true
        userInteractionTracker.startTracking()
        val info = serviceInfo
        info?.flags = info?.flags ?: 0
        runCatching {
            serviceInfo = info?.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventPackage = event.packageName?.toString()
        // DroidCue's own confirmation dialog / accessibility overlay events must not invalidate the
        // approved target screen's versions or sensitive-scan cache.
        val ownEvent = !eventPackage.isNullOrBlank() && eventPackage == packageName
        if (!ownEvent) {
            recordEventDiag(eventPackage, event)
            val now = nowElapsed()
            val windowChangeEvent = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            val contentEventType = event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            val foregroundPkg = lastPackage
            // Background package noise (status bar clock/network speed, IME, launcher behind the
            // foreground app) must not invalidate the foreground app's observation/scan versions.
            val fromForeground = foregroundPkg == null || eventPackage == null || eventPackage == foregroundPkg
            if (windowChangeEvent) {
                rawContentEventCounter.incrementAndGet()
                contentChangeCounter.incrementAndGet()
                windowChangeCounter.incrementAndGet()
                contentEventNoisePolicy.onEvent(eventPackage, event.eventType, event.contentChangeTypes, now)
            } else if (contentEventType && fromForeground) {
                rawContentEventCounter.incrementAndGet()
                val decision = contentEventNoisePolicy.onEvent(
                    eventPackage, event.eventType, event.contentChangeTypes, now,
                )
                if (decision.bumpContentVersion) {
                    contentChangeCounter.incrementAndGet()
                }
            }
            eventPackage?.let { pkg ->
                if (windowChangeEvent || lastPackage == null) {
                    lastPackage = pkg
                    foregroundHistory.record(pkg, packageName)
                }
            }
        }
        if (!ownEvent) {
            userInteractionTracker.onAccessibilityEvent(
                ownPackage = false,
                userInteractionType = isUserInteractionEventType(event.eventType),
                eventPackage = eventPackage,
                eventType = event.eventType,
            )
        }
        eventListener?.invoke(event, this)
    }

    private fun recordEventDiag(eventPackage: String?, event: AccessibilityEvent) {
        val key = "${eventPackage ?: "<null>"}|${eventTypeName(event.eventType)}|c=${event.contentChangeTypes}"
        eventDiagCounts.getOrPut(key) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
        val now = nowElapsed()
        if (now - eventDiagFlushAt < EVENT_DIAG_FLUSH_MS) return
        eventDiagFlushAt = now
        val snapshot = synchronized(eventDiagCounts) {
            val copy = eventDiagCounts.entries.map { it.key to it.value.get() }
            eventDiagCounts.clear()
            copy
        }
        if (snapshot.isNotEmpty()) {
            val summary = snapshot.sortedByDescending { it.second }.take(12)
                .joinToString(", ") { "${it.first}=${it.second}" }
            DroidCueDiag.log("events ${EVENT_DIAG_FLUSH_MS}ms total=${snapshot.sumOf { it.second }}: $summary")
        }
    }

    private fun pageTextOrEmptyHash(elements: List<ScreenElement>): Int =
        elements.flatMap { listOf(it.label, it.text, it.description, it.hint, it.labelHint) }
            .filter { it.isNotBlank() }.distinct().joinToString("\n").hashCode()

    private fun eventTypeName(eventType: Int): String = when (eventType) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WINDOW_STATE"
        AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "WINDOWS_CHANGED"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "CONTENT"
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> "SCROLLED"
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "TEXT"
        AccessibilityEvent.TYPE_VIEW_CLICKED -> "CLICKED"
        AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "LONG_CLICKED"
        AccessibilityEvent.TYPE_VIEW_SELECTED -> "SELECTED"
        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> "NOTIFICATION"
        AccessibilityEvent.TYPE_VIEW_FOCUSED -> "FOCUSED"
        else -> "T$eventType"
    }

    /**
     * 用户交互类无障碍事件白名单（供空闲约束判定）。
     * 明确排除 TYPE_WINDOW_CONTENT_CHANGED / TYPE_WINDOWS_CHANGED 这类会被动画或自动刷新触发的事件。
     */
    private fun isUserInteractionEventType(eventType: Int): Boolean = when (eventType) {
        AccessibilityEvent.TYPE_VIEW_CLICKED,
        AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
        AccessibilityEvent.TYPE_VIEW_SCROLLED,
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_SELECTED,
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        -> true
        else -> false
    }

    /**
     * 记录 DroidCue 自身自动化派发：关联目标窗口包名与允许的事件类型，供空闲追踪仅忽略可归属
     * 的连带事件（无法归属的交互保守按真实用户交互处理）。
     */
    private fun noteAutomationDispatch(
        targetPackage: String? = null,
        eventTypes: Set<Int>? = null,
    ) {
        val pkg = targetPackage?.takeIf { it.isNotBlank() }
            ?: lastPackage?.takeIf { it.isNotBlank() && it != packageName }
            ?: runCatching { rootInActiveWindow?.packageName?.toString() }
                .getOrNull()?.takeIf { it.isNotBlank() && it != packageName }
        userInteractionTracker.noteAutomationDispatch(pkg, eventTypes)
    }

    fun interactionTrackingSnapshot(): InteractionTrackingSnapshot =
        userInteractionTracker.snapshot(available = connected)

    /** Monotonic counter bumped when a window state/package change is seen (frame race guard). */
    fun windowChangeVersion(): Long = windowChangeCounter.get()

    /** Monotonic counter bumped on content/window changes (poll wakeup). */
    fun screenChangeVersion(): Long = contentChangeCounter.get()

    /** Monotonic content/text version used to bind snapshots and sensitive-scan cache entries. */
    fun contentChangeVersion(): Long = contentChangeCounter.get()

    /** Re-reads lock/window/sensitive state on the main thread right before a frame is uploaded. */
    suspend fun liveFrameSafetyState(): LiveFrameSafetyState = withContext(Dispatchers.Main.immediate) {
        val (scan, contentVersion) = scanCurrentSensitive()
        LiveFrameSafetyState(
            deviceLocked = isDeviceLocked(),
            activePackage = runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault(""),
            windowPackages = visibleWindowPackages(),
            windowChangeVersion = windowChangeCounter.get(),
            sensitiveFieldDetected = scan == FieldScanState.SENSITIVE,
            sensitiveScanIncomplete = scan == FieldScanState.UNKNOWN,
            contentVersion = contentVersion,
        )
    }

    /**
     * M10: unknown lock state fails closed (treated as locked). An unavailable/broken
     * KeyguardManager must never let capture or automation proceed as if the device were unlocked.
     */
    open fun isDeviceLocked(): Boolean {
        val km = runCatching { getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager }.getOrNull()
            ?: return true
        return runCatching { km.isKeyguardLocked || km.isDeviceLocked }.getOrDefault(true)
    }

    /**
     * Only [dev.droidcue.app.execution.UnlockExecutor] (local scheduled workflow with explicit
     * allow_locked_run) enters this scope. It yields a capability token accepted only by the
     * dedicated unlock input methods, which re-validate that the device is locked and the active
     * window is a system keyguard UI before every injected input. Screenshots and regular actions
     * are never exempted (H4).
     */
    open suspend fun <T> withUnlockInjection(block: suspend (UnlockSession) -> T): T =
        withContext(Dispatchers.Main.immediate) {
            val session = UnlockSession(unlockSessionCounter.incrementAndGet())
            activeUnlockSession = session
            try {
                block(session)
            } finally {
                if (activeUnlockSession === session) activeUnlockSession = null
            }
        }

    private fun isValidUnlockSession(session: UnlockSession?): Boolean =
        session != null && activeUnlockSession === session

    /** Current foreground keyguard window with package-manager system-identity evidence. */
    private fun currentLockWindowIdentity(): LockWindowIdentity? = runCatching {
        val list = windows ?: return null
        val active = list.firstOrNull { it.isActive } ?: list.firstOrNull { it.isFocused } ?: return null
        val root = active.root ?: return null
        val pkg = root.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return null
        val info = packageManager.getApplicationInfo(pkg, 0)
        val systemApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val platformSigned = runCatching {
            packageManager.checkSignatures(pkg, "android") == PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
        val evidence = collectCredentialEvidence(root)
        LockWindowIdentity(
            packageName = pkg,
            windowId = active.id,
            uid = info.uid,
            isSystemApp = systemApp,
            platformSigned = platformSigned,
            className = root.className?.toString(),
            credentialControlClasses = evidence.classes,
            credentialViewIds = evidence.ids,
            simCredentialDetected = evidence.simDetected,
            credentialSubtreeCount = evidence.subtreeCount,
        )
    }.getOrNull()

    private data class CredentialEvidence(
        val classes: Set<String>,
        val ids: Set<String>,
        val simDetected: Boolean,
        val subtreeCount: Int,
    )

    /**
     * H9: collects VISIBLE keyguard evidence only, excludes SIM PIN/PUK screens entirely and counts
     * top-most device credential input subtrees so injection requires one unique trusted subtree.
     */
    private fun collectCredentialEvidence(root: AccessibilityNodeInfo): CredentialEvidence {
        val classes = linkedSetOf<String>()
        val ids = linkedSetOf<String>()
        var simDetected = false
        var subtreeCount = 0
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, ancestorCredential: Boolean) {
            if (visited >= 260) return
            visited++
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            val cls = node.className?.toString().orEmpty()
            val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (visible) {
                if (UnlockWindowPolicy.isSimCredentialEvidence(cls, viewId, text, desc)) {
                    simDetected = true
                }
                val credential = UnlockWindowPolicy.isDeviceCredentialControl(cls, viewId)
                if (credential) {
                    if (!ancestorCredential) subtreeCount++
                    // Record nested credential classes/ids too so type-specific evidence (PIN vs
                    // pattern) is not lost when a matching container wraps the input view; the
                    // uniqueness count still only counts top-most subtrees.
                    cls.takeIf { it.isNotBlank() }?.let { classes += it }
                    viewId.takeIf { it.isNotBlank() }?.let { ids += it }
                    val count = runCatching { node.childCount }.getOrDefault(0)
                    for (i in 0 until minOf(count, 20)) {
                        runCatching { node.getChild(i) }.getOrNull()?.let { walk(it, true) }
                    }
                    return
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until minOf(count, 20)) {
                runCatching { node.getChild(i) }.getOrNull()?.let { walk(it, ancestorCredential) }
            }
        }
        walk(root, false)
        return CredentialEvidence(classes, ids, simDetected, subtreeCount)
    }

    private fun isExpectedUnlockWindow(session: UnlockSession?): Boolean {
        if (!isValidUnlockSession(session)) return false
        val locked = isDeviceLocked()
        val window = currentLockWindowIdentity() ?: return false
        if (!locked) return false
        var binding = session!!.boundWindow
        if (binding == null) {
            if (!UnlockWindowPolicy.isExpectedLockScreen(true, packageName, window, null)) return false
            binding = UnlockWindowPolicy.bindingOf(window)
            session.boundWindow = binding
        }
        return UnlockWindowPolicy.isExpectedLockScreen(
            deviceLocked = true,
            ownPackage = packageName,
            window = window,
            expectedBinding = binding,
        )
    }

    /** Proves both the trusted keyguard window AND an explicit credential input surface. */
    private fun isExpectedCredentialUnlockWindow(session: UnlockSession?, kind: String? = null): Boolean {
        if (!isValidUnlockSession(session)) return false
        if (!isDeviceLocked()) return false
        val window = currentLockWindowIdentity() ?: return false
        val wantedKind = kind ?: session!!.credentialKind
        var binding = session!!.boundWindow
        if (binding == null) {
            if (!UnlockWindowPolicy.isExpectedLockScreen(
                    true, packageName, window, null, requireCredentialInput = true, credentialKind = wantedKind,
                )
            ) return false
            binding = UnlockWindowPolicy.bindingOf(window)
            session.boundWindow = binding
        }
        return UnlockWindowPolicy.isExpectedLockScreen(
            deviceLocked = true,
            ownPackage = packageName,
            window = window,
            expectedBinding = binding,
            requireCredentialInput = true,
            credentialKind = wantedKind,
        )
    }

    /** UnlockExecutor gate: abort automatic unlock when the keyguard window cannot be trusted. */
    open fun hasTrustedLockWindow(session: UnlockSession): Boolean = isExpectedUnlockWindow(session)

    /** Stricter gate for PIN/pattern entry: the keyguard must show the matching credential surface. */
    open fun hasTrustedCredentialLockWindow(session: UnlockSession, kind: String? = null): Boolean {
        if (kind != null) session.credentialKind = kind
        return isExpectedCredentialUnlockWindow(session, kind)
    }

    /**
     * Re-validates the current foreground window from scratch and binds this unlock session to it.
     * Used only after a controlled reveal swipe on a verified keyguard window whose window id
     * changes (e.g. Huawei notification shade -> bouncer): [requireCredentialInput] = true demands
     * a visible device credential surface matching [kind], false accepts only another verified
     * system keyguard window for a bounded follow-up swipe. A normal app or untrusted window is
     * always rejected; the session must already hold a binding from [hasTrustedLockWindow].
     */
    open fun rebindTrustedUnlockWindow(
        session: UnlockSession,
        kind: String? = null,
        requireCredentialInput: Boolean = false,
    ): Boolean {
        if (!isValidUnlockSession(session)) return false
        if (session.boundWindow == null) return false
        if (!isDeviceLocked()) return false
        val window = currentLockWindowIdentity() ?: return false
        val wantedKind = kind ?: session.credentialKind
        if (requireCredentialInput && wantedKind == null) return false
        if (!UnlockWindowPolicy.isExpectedLockScreen(
                deviceLocked = true,
                ownPackage = packageName,
                window = window,
                expectedBinding = null,
                requireCredentialInput = requireCredentialInput,
                credentialKind = wantedKind,
            )
        ) return false
        session.boundWindow = UnlockWindowPolicy.bindingOf(window)
        if (wantedKind != null) session.credentialKind = wantedKind
        return true
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        runCatching { tapMarker.release() }
        userInteractionTracker.stopTracking()
        connected = false
        if (instance === this) {
            instance = null
            _connected.value = false
        }
        super.onDestroy()
    }

    open fun isConnected(): Boolean = connected

    /**
     * Packages of interactive windows. Reads only window/package metadata, never text.
     * Called before every tree read or screenshot to enforce FR-P11 / FR-D15.
     */
    internal data class VisibleWindowsSnapshot(
        val packages: List<String>,
        val infos: List<ScreenshotWindowInfo>,
        /** H5-06: false when the real accessibility window list could not be read completely. */
        val readOk: Boolean = true,
    )

    /** H5-06: per-window metadata probe so exception paths are testable without real IBinder calls. */
    internal data class VisibleWindowProbe(
        val type: () -> Int,
        val rootPackage: () -> String?,
        val active: () -> Boolean = { true },
        val focused: () -> Boolean = { false },
    )

    private fun visibleWindowsSnapshot(): VisibleWindowsSnapshot {
        // H5-06: NEVER pre-add lastPackage as a synthetic window entry and never swallow a window
        // read failure as an empty list: callers must know whether the list was actually read.
        val windowList = try {
            windows
        } catch (_: Throwable) {
            return VisibleWindowsSnapshot(emptyList(), emptyList(), readOk = false)
        } ?: return VisibleWindowsSnapshot(emptyList(), emptyList(), readOk = false)
        val probes = windowList.map { window ->
            VisibleWindowProbe(
                type = { window.type },
                rootPackage = { window.root?.packageName?.toString() },
                active = { window.isActive },
                focused = { window.isFocused },
            )
        }
        return readVisibleWindows(probes)
    }

    /**
     * H5-06: any normal (non-overlay) window whose type/root/package cannot be read completely
     * marks this observation incomplete (`readOk=false`); callers must not update chooser state or
     * release take-over from a partial window list.
     */
    internal fun readVisibleWindows(probes: List<VisibleWindowProbe>): VisibleWindowsSnapshot {
        val result = linkedSetOf<String>()
        val infos = mutableListOf<ScreenshotWindowInfo>()
        var readOk = true
        var readableWindows = 0
        var rootlessBackgroundWindows = 0
        for (probe in probes) {
            val type = try {
                probe.type()
            } catch (_: Throwable) {
                readOk = false
                continue
            }
            if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val active = try {
                probe.active()
            } catch (_: Throwable) {
                readOk = false
                continue
            }
            val focused = try {
                probe.focused()
            } catch (_: Throwable) {
                readOk = false
                continue
            }
            val pkg = try {
                probe.rootPackage()?.trim().orEmpty()
            } catch (_: Throwable) {
                if (UnreadableWindowPolicy.rootlessForegroundIsFatal(active, focused)) {
                    readOk = false
                } else {
                    rootlessBackgroundWindows++
                }
                continue
            }
            if (pkg.isEmpty()) {
                // A rootless inactive background window is a platform ghost, not a readable
                // interactive window. Active/focused blank windows still fail closed.
                if (UnreadableWindowPolicy.rootlessForegroundIsFatal(active, focused)) {
                    readOk = false
                } else {
                    rootlessBackgroundWindows++
                }
                continue
            }
            result += pkg
            infos += ScreenshotWindowInfo(pkg, type)
            readableWindows++
        }
        if (UnreadableWindowPolicy.rootlessBackgroundIsFatal(readableWindows, rootlessBackgroundWindows)) {
            readOk = false
        }
        return VisibleWindowsSnapshot(result.toList(), infos.toList(), readOk = readOk)
    }

    open fun visibleWindowPackages(): List<String> = visibleWindowsSnapshot().packages

    /**
     * H5-06: explicit window-list read result for Live take-over. [VisibleWindowPackages.readOk]
     * is false on any list read failure; packages never include the synthetic lastPackage value.
     */
    open fun readVisibleWindowPackages(): VisibleWindowPackages {
        val snap = visibleWindowsSnapshot()
        return VisibleWindowPackages(snap.readOk, snap.packages)
    }

    /** Returns protected package if any visible window (or last foreground event) belongs to it. */
    open fun protectedVisiblePackage(): String? {
        val packages = visibleWindowPackages()
        return packages.firstOrNull { ProtectedApps.isHardProtected(it) }
    }

    open fun sensitiveVisiblePackage(): String? {
        val packages = visibleWindowPackages()
        return packages.firstOrNull { ProtectedApps.isSensitive(it) }
    }

    open suspend fun captureSnapshot(
        includeScreenshot: Boolean = false,
        skipScreenshot: Boolean = false,
        screenshotMaxSide: Int = 1024,
        blockSelfPackage: String? = null,
        /** H-02: absolute monotonic deadline (SystemClock.elapsedRealtime) bounding the screenshot wait. */
        deadlineElapsedMs: Long? = null,
    ): CaptureResult {
        if (!includeScreenshot || skipScreenshot) {
            return captureSnapshotOnce(
                includeScreenshot, skipScreenshot, screenshotMaxSide, blockSelfPackage, deadlineElapsedMs,
            )
        }
        // A screenshot read is discarded whenever any window/content version changed while it was
        // being captured. On real devices, system UI notification/status-bar updates (including
        // DroidCue's own foreground-service progress notification) can bump the content counter
        // during the async screenshot, failing every capture with REASON_VERSION_CHANGED even
        // though the app screen is stable. Retry a fresh, fully re-validated capture a small
        // bounded number of times; every attempt still discards inconsistent frames fail-closed.
        val retryStart = nowElapsed()
        var result: CaptureResult = CaptureResult.Error(CaptureConsistencyPolicy.REASON_VERSION_CHANGED)
        for (attempt in 0 until SCREENSHOT_CONSISTENCY_ATTEMPTS) {
            if (deadlineElapsedMs != null && nowElapsed() >= deadlineElapsedMs) {
                return CaptureResult.Error("任务剩余时间不足")
            }
            result = captureSnapshotOnce(
                includeScreenshot, skipScreenshot, screenshotMaxSide, blockSelfPackage, deadlineElapsedMs,
            )
            val error = result as? CaptureResult.Error ?: break
            DroidCueDiag.log(
                "capture_retry attempt=${attempt + 1}/$SCREENSHOT_CONSISTENCY_ATTEMPTS " +
                    "err=${DroidCueDiag.briefText(error.message, 40)} elapsedMs=${nowElapsed() - retryStart}",
            )
            if (error.message != CaptureConsistencyPolicy.REASON_VERSION_CHANGED) break
            if (attempt == SCREENSHOT_CONSISTENCY_ATTEMPTS - 1) break
            delay(SCREENSHOT_CONSISTENCY_RETRY_DELAY_MS)
        }
        return result
    }

    private suspend fun captureSnapshotOnce(
        includeScreenshot: Boolean = false,
        skipScreenshot: Boolean = false,
        screenshotMaxSide: Int = 1024,
        blockSelfPackage: String? = null,
        /** H-02: absolute monotonic deadline (SystemClock.elapsedRealtime) bounding the screenshot wait. */
        deadlineElapsedMs: Long? = null,
    ): CaptureResult = withContext(Dispatchers.Main.immediate) {
        if (!connected) return@withContext CaptureResult.Error("无障碍服务未连接，请到系统设置开启 DroidCue 屏幕操作")
        if (nowElapsed() >= (deadlineElapsedMs ?: Long.MAX_VALUE)) {
            return@withContext CaptureResult.Error("任务剩余时间不足")
        }
        // Ordinary screenshots are never exempted from the lock-screen guard (H4).
        if (isDeviceLocked()) {
            return@withContext CaptureResult.Blocked(
                lastPackage.orEmpty(),
                ScreenAccessPolicy.CODE_DEVICE_LOCKED,
                ScreenAccessPolicy.blockReason(true, "", emptyList())!!.message,
            )
        }
        val timingStart = nowElapsed()
        // Window list is expensive (window.root IPC); read it once and reuse for safety checks + snapshot.
        val visibleWindows = visibleWindowsSnapshot()
        val timingWindows = nowElapsed()
        val windowPackages = visibleWindows.packages
        val multiWindow = ScreenshotWindowPolicy.isMultiWindow(visibleWindows.infos)
        // DroidCue's own UI is readable and operable like any other app; only secret/key controls
        // are filtered out during collection and refused at dispatch (SelfAppSafetyPolicy).
        ScreenAccessPolicy.blockReason(false, "", windowPackages)?.let { block ->
            return@withContext CaptureResult.Blocked(block.packageName, block.code, block.message)
        }
        val root = rootInActiveWindow
            ?: return@withContext CaptureResult.Error("当前没有可读取的窗口")
        val pkg = root.packageName?.toString() ?: lastPackage ?: ""
        val ownUi = pkg == packageName
        val burstAtCaptureStart = contentEventNoisePolicy.isBurstActive(pkg, nowElapsed())
        val recentNoiseAtCaptureStart = contentEventNoisePolicy.isRecentlyActive(pkg, nowElapsed())
        val rawContentAtStart = rawContentEventCounter.get()
        if (ProtectedApps.isHardProtected(pkg)) {
            return@withContext CaptureResult.Blocked(pkg, "protected_app", "微信（$pkg）在硬保护名单中，不读取、不截图、不操作")
        }
        if (ProtectedApps.isSensitive(pkg)) {
            return@withContext CaptureResult.Blocked(pkg, "sensitive_app", "${ProtectedApps.displayName(pkg)} 属于敏感 App，默认禁止自动读取与操作")
        }
        // Freeze the window/content versions and foreground package before reading the tree; the
        // async screenshot must still correspond to exactly this observation.
        val startWindowVersion = windowChangeCounter.get()
        val startContentVersion = contentChangeCounter.get()
        val windowIdentity = currentWindowIdentity(pkg, root).orEmpty()
        val elements = mutableListOf<ScreenElement>()
        var hasSensitive = false
        var selfSecretControls = false
        val timingTreeStart = nowElapsed()
        val treeVisited = intArrayOf(0)
        var treeIncompleteReason: String? = null
        val treeComplete = collectElements(
            root,
            0,
            false,
            elements,
            hasSensitive = { hasSensitive = true },
            0,
            treeVisited,
            windowIdentity,
            incomplete = { if (treeIncompleteReason == null) treeIncompleteReason = it },
            ownUi = ownUi,
            onSelfSecret = { selfSecretControls = true },
        )
        if (ownUi && selfSecretControls) {
            // Generic reveal/copy/refresh buttons only exist next to secrets in DroidCue's own UI;
            // drop them from the snapshot together with the secret fields/labels already omitted.
            elements.removeAll { element ->
                SelfAppSafetyPolicy.isSecretActionLabel(element.label) ||
                    SelfAppSafetyPolicy.isSecretActionLabel(element.text) ||
                    SelfAppSafetyPolicy.isSecretActionLabel(element.description)
            }
        }
        if (elements.size > 120) {
            elements.subList(120, elements.size).clear()
        }
        val timingTree = nowElapsed()
        // H4 three-state scan: sensitive / clean / unknown. Unreadable app windows, exhausted
        // budgets or truncated traversal are treated as UNKNOWN and fail closed (no screenshot,
        // no summary upload, no automatic execution).
        var scanState: FieldScanState
        var scannedContentVersion: Long
        if (hasSensitive) {
            scanState = FieldScanState.SENSITIVE
            scannedContentVersion = contentChangeCounter.get()
        } else if (!treeComplete) {
            scanState = FieldScanState.UNKNOWN
            scannedContentVersion = contentChangeCounter.get()
        } else {
            val scanned = scanCurrentSensitive()
            scanState = scanned.first
            scannedContentVersion = scanned.second
        }
        val timingScan = nowElapsed()
        if (scanState == FieldScanState.SENSITIVE) hasSensitive = true
        var scanIncomplete = scanState == FieldScanState.UNKNOWN
        val treeReasonText = if (!treeComplete) " treeReason=${treeIncompleteReason ?: "unknown"}" else ""
        DroidCueDiag.log(
            "capture_timing winMs=${timingWindows - timingStart} treeMs=${timingTree - timingTreeStart} " +
                "scanMs=${timingScan - timingTree} visited=${treeVisited[0]} elems=${elements.size} " +
                "treeComplete=$treeComplete scanState=$scanState fp=${fingerprintOf(pkg, elements)} " +
                "pageHash=${Integer.toHexString(pageTextOrEmptyHash(elements))} " +
                "winVer=$startWindowVersion contentVer=$startContentVersion nowContent=${contentChangeCounter.get()}$treeReasonText",
        )
        if (elementDiagLogCount.getAndIncrement() < 6) {
            elements.filter { it.editable || it.className.contains("EditText", ignoreCase = true) }.take(3).forEach { e ->
                DroidCueDiag.log(
                    "edit_desc id=${e.id} cls=${e.className} vid=${e.viewId} bounds=${e.boundsText} " +
                        "textLen=${e.text.length} textHash=${e.text.hashCode()} descLen=${e.description.length} " +
                        "descHash=${e.description.hashCode()} hintLen=${e.hint.length} hintHash=${e.hint.hashCode()} " +
                        "label=\"${e.label.take(30)}\" rawLen=${e.inputRawText?.length ?: -1} " +
                        "formHash=${e.formContext.hashCode()}",
                )
            }
        }
        val metrics = screenSize()
        // N-03: page text keeps non-label secondary fields (description/hint/labelHint) too so
        // text-only/snapshot consumers see the same element content as element-aware checks.
        val pageText = elements.flatMap { element ->
            listOf(element.label, element.text, element.description, element.hint, element.labelHint)
                .filter { it.isNotBlank() }
                .distinct()
        }.joinToString("\n")
        val busy = SnapshotStabilityPolicy.isBusyElements(elements)
        if (busy || scanIncomplete || elements.isEmpty()) {
            DroidCueDiag.log(
                "capture pkg=$pkg busy=$busy scanState=$scanState scanIncomplete=$scanIncomplete " +
                    "treeComplete=$treeComplete elems=${elements.size} pageLen=${pageText.length} " +
                    "pageHash=${Integer.toHexString(pageText.hashCode())} widHash=${windowIdentity.hashCode()} " +
                    "winVer=$startWindowVersion contentVer=$startContentVersion",
            )
        }
        var imageBase64: String? = null
        var imageW = 0
        var imageH = 0
        var secureBlocked = false
        var secureProbed = false
        if (includeScreenshot && !skipScreenshot && !hasSensitive && !scanIncomplete) {
            if (nowElapsed() >= (deadlineElapsedMs ?: Long.MAX_VALUE)) {
                return@withContext CaptureResult.Error("任务剩余时间不足")
            }
            // The approved tree/fingerprint must still correspond to the frozen versions before
            // any screenshot is attempted; otherwise discard instead of mixing observations.
            if (CaptureConsistencyPolicy.verify(
                    expectedPackage = pkg,
                    expectedWindowVersion = startWindowVersion,
                    expectedContentVersion = startContentVersion,
                    afterPackage = runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault(""),
                    afterWindowVersion = windowChangeCounter.get(),
                    afterContentVersion = scannedContentVersion,
                ) != null || contentChangeCounter.get() != startContentVersion
            ) {
                return@withContext CaptureResult.Error(CaptureConsistencyPolicy.REASON_VERSION_CHANGED)
            }
            val shotStart = nowElapsed()
            val effectiveMaxSide = CanvasTapPolicy.resolveScreenshotMaxSide(
                requestedMaxSide = screenshotMaxSide,
                elements = elements,
                screenWidth = metrics.first,
                screenHeight = metrics.second,
            )
            val shot = takeScreenshotSafe(effectiveMaxSide, deadlineElapsedMs)
            DroidCueDiag.log(
                "shot_result kind=${shot::class.simpleName} waitMs=${nowElapsed() - shotStart} " +
                    "pkg=$pkg elems=${elements.size} maxSide=$effectiveMaxSide",
            )
            when (shot) {
                is ScreenshotOutcome.Ok -> {
                    val suspicious = ScreenshotPolicy.secureStateForSuccess(
                        shot.stats,
                        elements.isNotEmpty() || pageText.isNotBlank(),
                        multiWindow = multiWindow,
                    ) != SecureScreenState.ALLOWED
                    if (!suspicious) {
                        imageBase64 = shot.base64
                        imageW = shot.width
                        imageH = shot.height
                    }
                    // Re-validate after the async screenshot: screen switch, lock screen,
                    // protected/sensitive app or a newly focused password/OTP field discards it.
                    val afterShotStart = nowElapsed()
                    if (isDeviceLocked()) {
                        return@withContext CaptureResult.Blocked(
                            lastPackage.orEmpty(),
                            ScreenAccessPolicy.CODE_DEVICE_LOCKED,
                            ScreenAccessPolicy.blockReason(true, "", emptyList())!!.message,
                        )
                    }
                    ScreenAccessPolicy.blockReason(false, "", visibleWindowPackages())?.let { block ->
                        return@withContext CaptureResult.Blocked(block.packageName, block.code, block.message)
                    }
                    val afterPkg = runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
                    // H16: DroidCue's own UI appearing in any visible window during the async
                    // screenshot (split-screen / non-active window) discards the frame.
                    val afterWindows = visibleWindowPackages()
                    val afterWindowsMs = nowElapsed() - afterShotStart
                    val scanStart = nowElapsed()
                    val (afterScan, afterContentVersion) = scanCurrentSensitive()
                    DroidCueDiag.log(
                        "after_shot winMs=$afterWindowsMs scanMs=${nowElapsed() - scanStart} scan=$afterScan " +
                            "startVer=$startContentVersion afterVer=$afterContentVersion " +
                            "afterPkg=$afterPkg winVer=${windowChangeCounter.get()}/$startWindowVersion",
                    )
                    if (afterScan == FieldScanState.SENSITIVE) {
                        hasSensitive = true
                        scanIncomplete = false
                        imageBase64 = null
                        imageW = 0
                        imageH = 0
                        scannedContentVersion = afterContentVersion
                    } else if (afterScan == FieldScanState.UNKNOWN) {
                        scanIncomplete = true
                        imageBase64 = null
                        imageW = 0
                        imageH = 0
                        scannedContentVersion = afterContentVersion
                    } else {
                        // Shared version guard: package + window version + content version must all
                        // still match the values frozen before the screenshot.
                        val mismatch = CaptureConsistencyPolicy.verify(
                            expectedPackage = pkg,
                            expectedWindowVersion = startWindowVersion,
                            expectedContentVersion = startContentVersion,
                            afterPackage = afterPkg,
                            afterWindowVersion = windowChangeCounter.get(),
                            afterContentVersion = afterContentVersion,
                        )
                        if (mismatch != null || contentChangeCounter.get() != startContentVersion) {
                            return@withContext CaptureResult.Error(mismatch ?: CaptureConsistencyPolicy.REASON_VERSION_CHANGED)
                        }
                        scannedContentVersion = afterContentVersion
                    }
                    // H1: a suspicious (near-all-black / empty) successful frame proves nothing about
                    // the target window; keep UNPROBED so coordinate actions fail closed.
                    secureProbed = !suspicious
                    secureBlocked = false
                }
                is ScreenshotOutcome.SecureBlocked -> {
                    secureBlocked = true
                    secureProbed = true
                }
                is ScreenshotOutcome.ApiFailed -> {
                    // A non-security takeScreenshot failure is NOT FLAG_SECURE. Leave the capability
                    // unprobed so coordinate actions stay fail-closed without claiming a secure page.
                    secureBlocked = false
                    secureProbed = false
                }
                is ScreenshotOutcome.EncodeFailed -> {
                    // H15: encoding failed, so the capture outcome is unknown; keep the capability
                    // unprobed (coordinate actions stay conservatively blocked) instead of
                    // declaring the page allowed.
                    secureBlocked = false
                    secureProbed = false
                }
            }
        }
        val id = "A" + (snapshotCounter.incrementAndGet() and 0xFFFFFF).toString(16).uppercase().padStart(6, '0')
        val (snapshotWidth, snapshotHeight) = orientSnapshotSize(metrics.first, metrics.second, imageW, imageH)
        val animationObservedDuringCapture = rawContentEventCounter.get() - rawContentAtStart >= 3
        val contentChangedDuringCapture = rawContentEventCounter.get() != rawContentAtStart
        val windowChangedDuringCapture = windowChangeCounter.get() != startWindowVersion
        val dynamicContent = burstAtCaptureStart ||
            contentEventNoisePolicy.isBurstActive(pkg, nowElapsed()) ||
            (animationObservedDuringCapture && !windowChangedDuringCapture)
        val motionObserved = dynamicContent ||
            recentNoiseAtCaptureStart ||
            contentChangedDuringCapture ||
            windowChangedDuringCapture
        if (dynamicContent) {
            for (index in elements.indices) {
                val item = elements[index]
                val searchOrInput = item.className.contains("EditText", ignoreCase = true) ||
                    item.viewId.contains("search", ignoreCase = true) ||
                    item.labelHint.contains("搜索")
                if (searchOrInput) {
                    elements[index] = item.copy(volatileObservedText = true)
                }
            }
        }
        val pageFingerprint = fingerprintOf(pkg, elements)
        lastPageFingerprint = pageFingerprint
        CaptureResult.Ok(
            UiSnapshot(
                id = id,
                packageName = pkg,
                windowPackages = windowPackages,
                width = snapshotWidth,
                height = snapshotHeight,
                rotation = runCatching { (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.rotation }.getOrDefault(0),
                timestamp = System.currentTimeMillis(),
                elements = elements,
                pageText = pageText,
                fingerprint = pageFingerprint,
                busy = busy,
                hasSensitiveField = hasSensitive,
                screenshotBase64 = imageBase64,
                screenshotWidth = imageW,
                screenshotHeight = imageH,
                secureBlocked = secureBlocked,
                sensitiveScanIncomplete = scanIncomplete,
                // Freeze the versions the tree observation actually corresponds to: if the screen
                // changed during tree read, dispatch/readback guards will see the mismatch instead
                // of claiming the newer version for an older tree.
                windowVersion = startWindowVersion,
                contentVersion = startContentVersion,
                secureProbed = secureProbed,
                windowIdentity = windowIdentity,
                windowsReadOk = visibleWindows.readOk,
                dynamicContent = dynamicContent,
                unsettled = motionObserved,
                hasSecretControls = selfSecretControls,
            )
        )
    }

    /**
     * Whether the engine should do one short bounded micro-probe after this capture. Only a
     * one-off unsettled observation qualifies; sustained dynamic pages never settle and keep
     * their existing structural dispatch policy. Fake services in tests can override to false.
     */
    open fun shouldProbeMotion(snapshot: UiSnapshot): Boolean =
        SnapshotMotionPolicy.needsProbe(snapshot)

    /**
     * H6 (fourth review): reads the CURRENT live window identity for [expectedPackage] right at
     * the execution/dispatch boundary. Never reuses an old snapshot: it prefers the active root
     * when it belongs to [expectedPackage], otherwise scans the live interactive window list for
     * that package (active/focused preferred, a single unambiguous match accepted, multiple
     * matching windows without an active/focused one are rejected as unreadable).
     */
    open fun observeLiveWindowIdentity(expectedPackage: String): LiveWindowObservation? {
        val pkg = expectedPackage.trim()
        if (pkg.isEmpty()) return null
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null) {
            val rootPkg = runCatching { activeRoot.packageName?.toString().orEmpty() }.getOrDefault("")
            if (rootPkg.trim() == pkg) {
                val windowId = runCatching { activeRoot.windowId }.getOrDefault(-1)
                val title = runCatching { windowList.firstOrNull { it.id == windowId }?.title?.toString() }.getOrNull()
                val className = runCatching { activeRoot.className?.toString().orEmpty() }.getOrDefault("")
                if (windowId >= 0 || !title.isNullOrBlank() || className.isNotBlank()) {
                    return LiveWindowObservation(
                        packageName = pkg,
                        windowIdentity = NavigationWindowPolicy.formatWindowIdentity(windowId, title, className),
                    )
                }
            }
        }
        val matching = windowList.mapNotNull { window ->
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return@mapNotNull null
            val root = runCatching { window.root }.getOrNull() ?: return@mapNotNull null
            val rootPkg = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("").trim()
            if (rootPkg != pkg) return@mapNotNull null
            val className = runCatching { root.className?.toString().orEmpty() }.getOrDefault("")
            Triple(window, root, className)
        }
        val chosen = matching.firstOrNull { it.first.isActive }
            ?: matching.firstOrNull { it.first.isFocused }
            ?: matching.singleOrNull()
            ?: return null
        val (window, _, className) = chosen
        return LiveWindowObservation(
            packageName = pkg,
            windowIdentity = NavigationWindowPolicy.formatWindowIdentity(
                window.id,
                runCatching { window.title?.toString() }.getOrNull(),
                className,
            ),
        )
    }

    /** Stable window identity (window id/title/root class) for POST_DISPATCH binding (B3). */
    private fun currentWindowIdentity(activePackage: String, root: AccessibilityNodeInfo? = rootInActiveWindow): String? {
        val node = root ?: return null
        val pkg = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault("")
        if (pkg.isBlank() || (activePackage.isNotBlank() && pkg != activePackage)) return null
        val windowId = runCatching { node.windowId }.getOrDefault(-1)
        val title = runCatching {
            windows?.firstOrNull { it.id == windowId }?.title?.toString()
        }.getOrNull().orEmpty()
        val className = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
        if (windowId < 0 && title.isBlank() && className.isBlank()) return null
        return "id=$windowId|title=$title|class=$className"
    }

    /**
     * Resolves [selector] against the SAME full node scan (`collectNodes`, up to MAX_NODE_SCAN) that
     * execution uses, returning every visible node as a [ScreenElement] so Workflow risk assessment
     * and approval binding can see targets past the 120-element snapshot cap (B2/H7).
     */
    open suspend fun resolveLiveTargetScope(selector: Selector?): LiveTargetScope = withContext(Dispatchers.Main.immediate) {
        val startWindowVersion = windowChangeCounter.get()
        val startContentVersion = contentChangeCounter.get()
        val root = rootInActiveWindow ?: return@withContext LiveTargetScope(
            TargetLookupStatus.NO_WINDOW, null, emptyList(), "", startWindowVersion, startContentVersion,
        )
        val pkg = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        val windowIdentity = currentWindowIdentity(pkg, root).orEmpty()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        if (!collectNodes(root, nodes, 0)) {
            return@withContext LiveTargetScope(
                TargetLookupStatus.INCOMPLETE, null, emptyList(), pkg, startWindowVersion, startContentVersion,
                windowIdentity,
            )
        }
        val elements = ArrayList<ScreenElement>(nodes.size)
        val candidates = ArrayList<SelectorCandidate>(nodes.size)
        nodes.forEach { node ->
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return@forEach
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            val bounds = rect.takeIf { it.width() > 0 && it.height() > 0 }
            val rawText = node.text?.toString().orEmpty()
            val text = rawText.trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty().trim() else ""
            val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
            val className = node.className?.toString()?.substringAfterLast('.') ?: "View"
            val packageName = node.packageName?.toString().orEmpty()
            val clickable = runCatching { node.isClickable }.getOrDefault(false)
            val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
            val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
            val editable = runCatching { node.isEditable }.getOrDefault(false)
            val checkable = runCatching { node.isCheckable }.getOrDefault(false)
            val checked = runCatching { node.isChecked }.getOrDefault(false)
            val enabled = runCatching { node.isEnabled }.getOrDefault(true)
            val actionable = clickable || longClickable || scrollable || editable || checkable
            val ownLabel = text.ifBlank { desc }.ifBlank { hint }
            val labelHint = if (ownLabel.isBlank() && actionable) {
                inferredLabelForNode(node, ownLabel, actionable, checkable)
            } else {
                ""
            }
            val id = elements.size
            elements += ScreenElement(
                id = id,
                text = text,
                description = desc,
                hint = hint,
                viewId = viewId,
                className = className,
                bounds = bounds,
                clickable = clickable,
                longClickable = longClickable,
                scrollable = scrollable,
                editable = editable,
                checkable = checkable,
                checked = checked,
                enabled = enabled,
                packageName = packageName,
                source = "tree",
                labelHint = labelHint,
                windowIdentity = windowIdentity,
                formContext = if (editable) formContextForNode(node) else "",
                inputRawText = rawText,
            )
            candidates += SelectorCandidate(
                bounds = bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) },
                viewId = viewId,
                text = text,
                description = desc,
                label = ownLabel,
                className = className,
                packageName = packageName,
                clickable = clickable,
                longClickable = longClickable,
                scrollable = scrollable,
                editable = editable,
                checkable = checkable,
                checked = checked,
                enabled = enabled,
                visible = true,
            )
        }
        val result = if (selector == null || selector.isEmpty) null else {
            SelectorTargetResolver.resolve(selector, candidates)
        }
        val status = when (result) {
            null -> TargetLookupStatus.NOT_FOUND
            is ElementResolveResult.Unique -> TargetLookupStatus.FOUND
            ElementResolveResult.NotFound -> TargetLookupStatus.NOT_FOUND
            ElementResolveResult.Ambiguous -> TargetLookupStatus.AMBIGUOUS
        }
        val target = (result as? ElementResolveResult.Unique)?.let { elements.getOrNull(it.index) }
        LiveTargetScope(status, target, elements, pkg, startWindowVersion, startContentVersion, windowIdentity)
    }

    /**
     * Captures only the screenshot for an already-read tree snapshot (M12): reuses the same-round
     * tree/sensitive scan, re-verifies lock/window/protected/sensitive state before and after the
     * async screenshot, and discards the image on any switch or uncertainty.
     */
    suspend fun captureScreenshotForSnapshot(
        base: UiSnapshot,
        maxSide: Int,
        blockSelfPackage: String? = null,
        deadlineElapsedMs: Long? = null,
    ): CaptureResult = withContext(Dispatchers.Main.immediate) {
            if (!connected) return@withContext CaptureResult.Error("无障碍服务未连接，请到系统设置开启 DroidCue 屏幕操作")
            if (nowElapsed() >= (deadlineElapsedMs ?: Long.MAX_VALUE)) {
                return@withContext CaptureResult.Error("任务剩余时间不足")
            }
            if (isDeviceLocked()) {
                return@withContext CaptureResult.Blocked(
                    base.packageName,
                    ScreenAccessPolicy.CODE_DEVICE_LOCKED,
                    ScreenAccessPolicy.blockReason(true, "", emptyList())!!.message,
                )
            }
            val visibleWindows = visibleWindowsSnapshot()
            val windowPackages = visibleWindows.packages
            val multiWindow = ScreenshotWindowPolicy.isMultiWindow(visibleWindows.infos)
            ScreenAccessPolicy.blockReason(false, base.packageName, windowPackages)?.let { block ->
                return@withContext CaptureResult.Blocked(block.packageName, block.code, block.message)
            }
            if (windowChangeCounter.get() != base.windowVersion) {
                return@withContext CaptureResult.Error("界面已切换，已丢弃本次截图")
            }
            if (contentChangeCounter.get() != base.contentVersion) {
                return@withContext CaptureResult.Error("界面已更新，已丢弃本次截图")
            }
            val root = rootInActiveWindow ?: return@withContext CaptureResult.Error("当前没有可读取的窗口")
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg != base.packageName) {
                return@withContext CaptureResult.Error("界面已切换，已丢弃本次截图")
            }
            if (base.hasSensitiveField || base.sensitiveScanIncomplete) return@withContext CaptureResult.Ok(base)
            val (preScan, preContent) = scanCurrentSensitive()
            if (preContent != base.contentVersion) {
                return@withContext CaptureResult.Error("界面已更新，已丢弃本次截图")
            }
            if (preScan == FieldScanState.SENSITIVE) {
                return@withContext CaptureResult.Ok(
                    base.copy(hasSensitiveField = true, screenshotBase64 = null, screenshotWidth = 0, screenshotHeight = 0),
                )
            }
            if (preScan == FieldScanState.UNKNOWN) {
                return@withContext CaptureResult.Ok(
                    base.copy(sensitiveScanIncomplete = true, screenshotBase64 = null, screenshotWidth = 0, screenshotHeight = 0),
                )
            }
            if (nowElapsed() >= (deadlineElapsedMs ?: Long.MAX_VALUE)) {
                return@withContext CaptureResult.Error("任务剩余时间不足")
            }
            when (val shot = takeScreenshotSafe(maxSide, deadlineElapsedMs)) {
                is ScreenshotOutcome.Ok -> {
                    val suspicious = ScreenshotPolicy.secureStateForSuccess(
                        shot.stats,
                        base.elements.isNotEmpty() || base.pageText.isNotBlank(),
                        multiWindow = multiWindow,
                    ) != SecureScreenState.ALLOWED
                    if (isDeviceLocked()) {
                        return@withContext CaptureResult.Blocked(
                            base.packageName,
                            ScreenAccessPolicy.CODE_DEVICE_LOCKED,
                            ScreenAccessPolicy.blockReason(true, "", emptyList())!!.message,
                        )
                    }
                    ScreenAccessPolicy.blockReason(false, "", visibleWindowPackages())?.let { block ->
                        return@withContext CaptureResult.Blocked(block.packageName, block.code, block.message)
                    }
                    val afterPkg = runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
                    val (afterScan, afterContent) = scanCurrentSensitive()
                    val mismatch = CaptureConsistencyPolicy.verify(
                        expectedPackage = pkg,
                        expectedWindowVersion = base.windowVersion,
                        expectedContentVersion = base.contentVersion,
                        afterPackage = afterPkg,
                        afterWindowVersion = windowChangeCounter.get(),
                        afterContentVersion = afterContent,
                    )
                    if (mismatch != null || contentChangeCounter.get() != base.contentVersion) {
                        return@withContext CaptureResult.Error(mismatch ?: CaptureConsistencyPolicy.REASON_VERSION_CHANGED)
                    }
                    when (afterScan) {
                        FieldScanState.SENSITIVE -> CaptureResult.Ok(
                            base.copy(
                                hasSensitiveField = true,
                                screenshotBase64 = null,
                                screenshotWidth = 0,
                                screenshotHeight = 0,
                                secureBlocked = false,
                                secureProbed = !suspicious,
                                contentVersion = afterContent,
                            ),
                        )
                        FieldScanState.UNKNOWN -> CaptureResult.Ok(
                            base.copy(
                                sensitiveScanIncomplete = true,
                                screenshotBase64 = null,
                                screenshotWidth = 0,
                                screenshotHeight = 0,
                                secureBlocked = false,
                                secureProbed = !suspicious,
                                contentVersion = afterContent,
                            ),
                        )
                        FieldScanState.CLEAN -> CaptureResult.Ok(
                            base.copy(
                                screenshotBase64 = if (suspicious) null else shot.base64,
                                screenshotWidth = if (suspicious) 0 else shot.width,
                                screenshotHeight = if (suspicious) 0 else shot.height,
                                secureBlocked = false,
                                secureProbed = !suspicious,
                                contentVersion = afterContent,
                            ),
                        )
                    }
                }
                is ScreenshotOutcome.SecureBlocked -> CaptureResult.Ok(base.copy(secureBlocked = true, secureProbed = true))
                is ScreenshotOutcome.ApiFailed -> CaptureResult.Ok(base.copy(secureBlocked = false, secureProbed = false))
                is ScreenshotOutcome.EncodeFailed -> CaptureResult.Ok(base.copy(secureBlocked = false, secureProbed = false))
            }
        }

    /** Returns true when the whole active-window subtree was traversed within budget. */
    internal fun collectElements(
        node: AccessibilityNodeInfo,
        depth: Int,
        suppressText: Boolean,
        out: MutableList<ScreenElement>,
        hasSensitive: () -> Unit,
        inheritedDepth: Int,
        visited: IntArray,
        windowIdentity: String = "",
        incomplete: ((String) -> Unit)? = null,
        /** DroidCue's own UI: secret fields/labels are omitted without blocking the whole page. */
        ownUi: Boolean = false,
        onSelfSecret: (() -> Unit)? = null,
    ): Boolean {
        val definitelyInvisible = runCatching { node.isVisibleToUser }.getOrNull() == false
        // Traverse the full tree for sensitive-field detection (up to a separate budget) even after
        // the 120-element summary cap is reached, so password/OTP fields cannot hide past the cap.
        if (depth > 80 || visited[0] >= MAX_TREE_SCAN_NODES) {
            incomplete?.invoke("depth=$depth visited=${visited[0]}")
            return false
        }
        visited[0]++
        val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
        // M10: unreadable security attributes make the tree incomplete (fail closed) instead of
        // being treated as non-password/non-editable nodes.
        val editableResult = runCatching { node.isEditable }
        val editable = editableResult.getOrNull()
            ?: return incompleteNodeReason(
                node, incomplete,
                "isEditable_failed(${editableResult.exceptionOrNull()?.javaClass?.simpleName ?: "null"})",
            )
        val passwordResult = runCatching { node.isPassword }
        val password = passwordResult.getOrNull()
            ?: return incompleteNodeReason(
                node, incomplete,
                "isPassword_failed(${passwordResult.exceptionOrNull()?.javaClass?.simpleName ?: "null"})",
            )
        var preReadBounds: Rect? = null
        fun childList(): Int = runCatching { node.childCount }.getOrNull() ?: -1
        if (!visible && depth > 0 && !editable && !password) {
            // Invisible containers make up most of large WebView/feed trees (browser home ~320
            // nodes for ~45 visible elements). Skipping their attribute extraction (while still
            // traversing children and checking editable/password flags) keeps snapshot collection
            // fast without weakening sensitive-field coverage. OEM-visible-but-flagged-invisible
            // leaf controls with real on-screen bounds are kept as before.
            val childCount = childList()
            if (childCount < 0) return incompleteNodeReason(node, incomplete, "childCount_failed")
            if (childCount == 0) {
                val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
                val dm = resources.displayMetrics
                val onScreen = rect.width() > 0 && rect.height() > 0 &&
                    rect.right > 0 && rect.bottom > 0 &&
                    rect.left < dm.widthPixels && rect.top < dm.heightPixels
                if (!onScreen) return true
                preReadBounds = rect
            } else {
                var complete = true
                var readableChildren = 0
                var missingChildren = 0
                var firstMissing = -1
                for (i in 0 until childCount) {
                    if (depth >= 80 || visited[0] >= MAX_TREE_SCAN_NODES) {
                        complete = false
                        break
                    }
                    val child = childAfterRefresh(node, i)
                    if (child == null) {
                        if (!definitelyInvisible) {
                            missingChildren++
                            if (firstMissing < 0) firstMissing = i
                        }
                        continue
                    }
                    readableChildren++
                    if (!collectElements(
                            child, depth + 1, suppressText, out, hasSensitive,
                            inheritedDepth + 1, visited, windowIdentity, incomplete, ownUi, onSelfSecret,
                        )
                    ) {
                        complete = false
                    }
                }
                if (!definitelyInvisible && missingChildren > 0 && readableChildren == 0) {
                    return incompleteNodeReason(node, incomplete, "children_unreadable@$firstMissing n=$childCount")
                }
                return complete
            }
        }
        val rawText = node.text?.toString().orEmpty()
        val text = rawText.trim()
        val desc = node.contentDescription?.toString().orEmpty().trim()
        val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty().trim() else ""
        // getViewIdResourceName() returns null for nodes without a resource id (not a failure).
        // Keep unreadable (throwing) view ids fail-closed for editable/password fields, but map a
        // legitimate null id to "" instead of letting a platform-type null reach the non-null
        // isSensitiveField parameter (crashed captureSnapshot on Android 12).
        val viewId = try {
            node.viewIdResourceName.orEmpty()
        } catch (_: Throwable) {
            if (editable || password) return incompleteNodeReason(node, incomplete, "viewId_failed")
            ""
        }
        if (ScreenAccessPolicy.isSensitiveField(password, editable, hint, text, desc, viewId)) {
            if (ownUi) {
                // Own key/credential fields are omitted from the snapshot instead of freezing the
                // whole page; dispatch paths refuse operations on them (SelfAppSafetyPolicy).
                onSelfSecret?.invoke()
                return true
            }
            hasSensitive()
            // Do not add password/OTP fields or their text to snapshot.
            return true
        }
        if (ownUi && SelfAppSafetyPolicy.isSecretElement(text, desc, hint, null, viewId, null)) {
            // API Key / Bearer Token / access-code labels and raw secret values never enter the
            // snapshot; the page itself stays readable and operable.
            onSelfSecret?.invoke()
            return true
        }
        val clickable = runCatching { node.isClickable }.getOrNull()
            ?: return incompleteNodeReason(node, incomplete, "isClickable_failed")
        val longClickable = runCatching { node.isLongClickable }.getOrNull()
            ?: return incompleteNodeReason(node, incomplete, "isLongClickable_failed")
        val scrollable = runCatching { node.isScrollable }.getOrNull()
            ?: return incompleteNodeReason(node, incomplete, "isScrollable_failed")
        val checkable = runCatching { node.isCheckable }.getOrNull()
            ?: return incompleteNodeReason(node, incomplete, "isCheckable_failed")
        val checked = runCatching { node.isChecked }.getOrDefault(false)
        val enabled = runCatching { node.isEnabled }.getOrNull()
            ?: return incompleteNodeReason(node, incomplete, "isEnabled_failed")
        val actionable = clickable || longClickable || scrollable || editable || checkable
        val bounds = preReadBounds ?: Rect().also { runCatching { node.getBoundsInScreen(it) } }
        val className = node.className?.toString()?.substringAfterLast('.') ?: "View"
        val packageName = node.packageName?.toString().orEmpty()
        val ownLabel = text.ifBlank { desc }.ifBlank { hint }
        var label = ownLabel
        var labelHint = ""
        if (isFakeSearchEntryNode(node, viewId, className, clickable, editable)) {
            // OEM browser home pages expose a clickable non-editable EditText whose observed
            // description is a rotating hot-search placeholder (e.g. Huawei Browser). Give it the
            // stable semantic alias "搜索" so deterministic search planning/risk labeling can use
            // it instead of falling back to vision or a changing placeholder string.
            label = "搜索"
            labelHint = "搜索"
        } else if (label.isBlank() && actionable) {
            // Huawei Settings nests row titles 3-5 levels below clickable containers
            // (card_area -> title_frame -> TextView), so fold deep non-actionable descendants.
            val inferred = inferredLabelForNode(node, ownLabel, actionable, checkable)
            if (inferred.isNotBlank()) {
                label = inferred
                labelHint = inferred
            }
        }
        // Keep a real input/search field even when a clickable row ancestor suppressed its text
        // (e.g. AppGallery's clickable search bar container suppresses the visible EditText child).
        val keepSuppressedInput = className.contains("EditText", ignoreCase = true) ||
            viewId.contains("search", ignoreCase = true)
        val shouldAdd = actionable || (label.isNotBlank() && (!suppressText || keepSuppressedInput))
        if (shouldAdd && out.size < MAX_SNAPSHOT_ELEMENTS) {
            val id = out.size
            out += ScreenElement(
                id = id,
                text = text,
                description = desc,
                hint = hint,
                viewId = viewId,
                className = className,
                bounds = bounds.takeIf { it.width() > 0 && it.height() > 0 },
                clickable = clickable,
                longClickable = longClickable,
                scrollable = scrollable,
                editable = editable,
                checkable = checkable,
                checked = checked,
                enabled = enabled,
                packageName = packageName,
                labelHint = labelHint,
                windowIdentity = windowIdentity,
                formContext = if (editable) formContextForNode(node) else "",
                inputRawText = rawText,
            )
        }
        val childSuppress = actionable && label.isNotBlank() && !editable
        val childCount = childList()
        if (childCount < 0) return incompleteNodeReason(node, incomplete, "childCount_failed")
        var complete = true
        var readableChildren = 0
        var missingChildren = 0
        var firstMissing = -1
        for (i in 0 until childCount) {
            if (depth >= 80 || visited[0] >= MAX_TREE_SCAN_NODES) {
                complete = false
                break
            }
            val child = childAfterRefresh(node, i)
            if (child == null) {
                // Android/OEM views (e.g. Huawei Contacts contact_list_content) keep GONE/ViewStub
                // slots in childCount while AccessibilityNodeInfo returns null for those slots.
                // Skip a null slot when readable siblings exist; a visible parent with no readable
                // children at all stays fail-closed. Attribute/read exceptions and budget truncation
                // remain fatal earlier in this function.
                if (!definitelyInvisible) {
                    missingChildren++
                    if (firstMissing < 0) firstMissing = i
                }
                continue
            }
            readableChildren++
            if (!collectElements(
                    child, depth + 1, childSuppress || suppressText, out, hasSensitive,
                    inheritedDepth + 1, visited, windowIdentity, incomplete,
                )
            ) {
                complete = false
            }
        }
        if (!definitelyInvisible && missingChildren > 0 && readableChildren == 0) {
            return incompleteNodeReason(node, incomplete, "children_unreadable@$firstMissing n=$childCount")
        }
        return complete
    }

    private fun incompleteNodeReason(
        node: AccessibilityNodeInfo,
        incomplete: ((String) -> Unit)?,
        tag: String,
    ): Boolean {
        val cls = runCatching { node.className?.toString()?.substringAfterLast('.') }.getOrNull().orEmpty()
        val vid = runCatching { node.viewIdResourceName }.getOrNull().orEmpty().substringAfterLast('/')
        val pkg = runCatching { node.packageName?.toString() }.getOrNull().orEmpty()
        val vis = runCatching { node.isVisibleToUser }.getOrNull()
        val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
        incomplete?.invoke("$tag(parent=$cls#$vid pkg=$pkg vis=$vis bounds=${rect.left},${rect.top},${rect.right},${rect.bottom})")
        return false
    }

    /**
     * B-02/H-02: stable form/location context for an editable receiver: ancestor path
     * (class/viewId/bounds/package/editable+scrollable flags) plus the receiver's own bounds.
     * Two same-package/same-id fields in different forms/windows produce different contexts.
     */
    private fun formContextForNode(node: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>(8)
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            val current = cur
            val rect = Rect().also { runCatching { current.getBoundsInScreen(it) } }
            val viewId = runCatching { current.viewIdResourceName }.getOrNull().orEmpty()
            val cls = current.className?.toString()?.substringAfterLast('.') ?: ""
            val pkg = current.packageName?.toString().orEmpty()
            val flags = buildString {
                if (runCatching { current.isEditable }.getOrDefault(false)) append('E')
                if (runCatching { current.isScrollable }.getOrDefault(false)) append('S')
                if (depth == 0) append('0')
            }
            parts += "$cls#$viewId@${rect.left},${rect.top},${rect.right},${rect.bottom}#$pkg#$flags"
            cur = runCatching { current.parent }.getOrNull()
            depth++
        }
        return parts.joinToString("/")
    }

    /**
     * True for the clickable non-editable EditText search entry used by some OEM browser home
     * pages, identified through its own or immediate ancestor search-scoped resource id.
     */
    private fun isFakeSearchEntryNode(
        node: AccessibilityNodeInfo,
        viewId: String,
        className: String,
        clickable: Boolean,
        editable: Boolean,
    ): Boolean {
        if (editable || !clickable || !className.contains("EditText", ignoreCase = true)) return false
        if (viewId.contains("search", ignoreCase = true)) return true
        var parent = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (parent != null && depth < 3) {
            val parentViewId = runCatching { parent.viewIdResourceName }.getOrNull().orEmpty()
            if (parentViewId.contains("search", ignoreCase = true)) return true
            parent = runCatching { parent.parent }.getOrNull()
            depth++
        }
        return false
    }

    /** Shared inferred-label helper used by snapshot collection and strict live-node resolution. */
    private fun inferredLabelForNode(
        node: AccessibilityNodeInfo,
        ownLabel: String,
        actionable: Boolean,
        checkable: Boolean,
    ): String {
        if (ownLabel.isNotBlank() || !actionable) return ""
        var inferred = foldDescendantLabel(node)?.primary.orEmpty()
        if (inferred.isBlank() && checkable) {
            inferred = foldSurroundingLabel(node)?.primary.orEmpty()
        }
        return inferred
    }

    /**
     * Three-state scan of every visible application window for password/OTP fields (H4/H5).
     * Unreadable app windows, exhausted traversal budgets and truncated/failed child reads return
     * [FieldScanState.UNKNOWN] (fail closed). Results are cached only for a CLEAN/SENSITIVE scan
     * matching BOTH the window-change and content-change versions; UNKNOWN is never cached.
     */
    private fun scanWindowsForSensitiveField(): FieldScanState {
        val windowVersion = windowChangeCounter.get()
        val rawContentVersion = rawContentEventCounter.get()
        scanCache.get(windowVersion, rawContentVersion)?.let { return it }
        val own = packageName
        val windowList = runCatching { windows }.getOrNull() ?: return FieldScanState.UNKNOWN
        val diag = mutableListOf<String>()
        var appWindows = 0
        var readableNonOwnWindows = 0
        var rootlessBackgroundWindows = 0
        var unknown = windowList.isEmpty()
        for (window in windowList) {
            val type = runCatching { window.type }.getOrNull()
            if (type == null) {
                unknown = true
                diag += "type_err"
                continue
            }
            if (type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            appWindows++
            val windowId = runCatching { window.id }.getOrDefault(-1)
            val active = runCatching { window.isActive }.getOrDefault(false)
            val focused = runCatching { window.isFocused }.getOrDefault(false)
            val layer = runCatching { window.layer }.getOrDefault(-1)
            val root = runCatching { window.root }.getOrNull()
            if (root == null) {
                if (UnreadableWindowPolicy.rootlessForegroundIsFatal(active, focused)) {
                    unknown = true
                    diag += "w$windowId:root=null:a=$active:f=$focused:l=$layer"
                } else {
                    rootlessBackgroundWindows++
                    diag += "w$windowId:root=null(bg):a=$active:f=$focused:l=$layer"
                }
                continue
            }
            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
            if (pkg == null) {
                unknown = true
                diag += "w$windowId:$own?:rootPkg=null:a=$active:f=$focused:l=$layer"
                continue
            }
            if (pkg == own) {
                diag += "w$windowId:own:a=$active:f=$focused:l=$layer"
                continue
            }
            readableNonOwnWindows++
            val outcome = containsSensitiveFieldDetailed(root, 0, intArrayOf(0))
            diag += "w$windowId:$pkg:a=$active:f=$focused:l=$layer:${outcome.state}(${outcome.reason})"
            when (outcome.state) {
                FieldScanState.SENSITIVE -> {
                    logWindowScanDiag(
                        "scan SENSITIVE appWins=$appWindows totalWins=${windowList.size} " +
                            "winVer=$windowVersion rawVer=$rawContentVersion contentVer=${contentChangeCounter.get()}",
                        diag,
                        force = true,
                    )
                    if (windowChangeCounter.get() == windowVersion &&
                        rawContentEventCounter.get() == rawContentVersion
                    ) {
                        scanCache.put(windowVersion, rawContentVersion, FieldScanState.SENSITIVE)
                    }
                    return FieldScanState.SENSITIVE
                }
                FieldScanState.UNKNOWN -> unknown = true
                FieldScanState.CLEAN -> Unit
            }
        }
        val rootlessBackgroundFatal = UnreadableWindowPolicy.rootlessBackgroundIsFatal(
            readableNonOwnWindows, rootlessBackgroundWindows,
        )
        if (rootlessBackgroundFatal) diag += "rootless_bg_without_readable=$rootlessBackgroundWindows"
        val result = if (unknown || rootlessBackgroundFatal) FieldScanState.UNKNOWN else FieldScanState.CLEAN
        if (result != FieldScanState.UNKNOWN &&
            windowChangeCounter.get() == windowVersion &&
            rawContentEventCounter.get() == rawContentVersion
        ) {
            scanCache.put(windowVersion, rawContentVersion, result)
        }
        logWindowScanDiag(
            "scan $result appWins=$appWindows totalWins=${windowList.size} " +
                "winVer=$windowVersion rawVer=$rawContentVersion contentVer=${contentChangeCounter.get()}",
            diag,
            force = result == FieldScanState.UNKNOWN,
        )
        return result
    }

    private fun logWindowScanDiag(header: String, windows: List<String>, force: Boolean) {
        val now = nowElapsed()
        if (!force && now - lastWindowScanDiagAt < WINDOW_SCAN_DIAG_THROTTLE_MS) return
        lastWindowScanDiagAt = now
        DroidCueDiag.log("$header windows=[${windows.joinToString("; ")}]")
    }

    /**
     * Repeats the scan until its result is stable for the frozen (window, content) version.
     * Transient UNKNOWN results (e.g. a child window/node mid-update in the target process) get a
     * short bounded retry; UNKNOWN is never cached, and a persistently unreadable screen still
     * fails closed as UNKNOWN.
     */
    private fun scanCurrentSensitive(): Pair<FieldScanState, Long> {
        repeat(SENSITIVE_SCAN_ATTEMPTS) { attempt ->
            val windowVersion = windowChangeCounter.get()
            val contentVersion = contentChangeCounter.get()
            val state = scanWindowsForSensitiveField()
            // Stability uses the semantic content version (animation noise bursts do not invalidate
            // a scan) plus window identity; raw-event freshness invalidates the scan cache so a
            // newly added field is observed by the next scan/tree read.
            val stable = windowChangeCounter.get() == windowVersion && contentChangeCounter.get() == contentVersion
            if (stable && state != FieldScanState.UNKNOWN) return state to contentVersion
            DroidCueDiag.log(
                "scan_retry attempt=${attempt + 1}/$SENSITIVE_SCAN_ATTEMPTS state=$state stable=$stable " +
                    "winVer=$windowVersion contentVer=$contentVersion nowContent=${contentChangeCounter.get()}",
            )
            if (attempt < SENSITIVE_SCAN_ATTEMPTS - 1) {
                val delayMs = when (attempt) {
                    0 -> SENSITIVE_SCAN_RETRY_FAST_MS
                    1 -> SENSITIVE_SCAN_RETRY_MEDIUM_MS
                    else -> SENSITIVE_SCAN_RETRY_DELAY_MS
                }
                runCatching { Thread.sleep(delayMs) }
            }
        }
        return FieldScanState.UNKNOWN to contentChangeCounter.get()
    }

    private data class FieldScanOutcome(val state: FieldScanState, val reason: String = "")

    internal fun containsSensitiveField(node: AccessibilityNodeInfo, depth: Int, visited: IntArray): FieldScanState =
        containsSensitiveFieldDetailed(node, depth, visited).state

    private fun childAfterRefresh(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? {
        var child = runCatching { node.getChild(index) }.getOrNull()
        if (child == null) {
            runCatching { node.refresh() }
            child = runCatching { node.getChild(index) }.getOrNull()
        }
        return child
    }

    private fun containsSensitiveFieldDetailed(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: IntArray,
    ): FieldScanOutcome {
        if (depth > 80) return FieldScanOutcome(FieldScanState.UNKNOWN, "depth>80")
        if (visited[0] >= MAX_SENSITIVE_SCAN_NODES) {
            return FieldScanOutcome(FieldScanState.UNKNOWN, "visited>=$MAX_SENSITIVE_SCAN_NODES")
        }
        visited[0]++
        val password = runCatching { node.isPassword }.getOrElse {
            return FieldScanOutcome(FieldScanState.UNKNOWN, "isPassword_threw")
        }
        val editable = runCatching { node.isEditable }.getOrElse {
            return FieldScanOutcome(FieldScanState.UNKNOWN, "isEditable_threw")
        }
        if (password || editable) {
            val text = runCatching { node.text?.toString().orEmpty().trim() }.getOrElse {
                return FieldScanOutcome(FieldScanState.UNKNOWN, "text_threw")
            }
            val desc = runCatching { node.contentDescription?.toString().orEmpty().trim() }.getOrElse {
                return FieldScanOutcome(FieldScanState.UNKNOWN, "desc_threw")
            }
            val hint = if (Build.VERSION.SDK_INT >= 26) {
                runCatching { node.hintText?.toString().orEmpty().trim() }.getOrElse {
                    return FieldScanOutcome(FieldScanState.UNKNOWN, "hint_threw")
                }
            } else ""
            val viewId = try {
                node.viewIdResourceName.orEmpty()
            } catch (_: Throwable) {
                return FieldScanOutcome(FieldScanState.UNKNOWN, "viewId_threw")
            }
            if (ScreenAccessPolicy.isSensitiveField(password, editable, hint, text, desc, viewId)) {
                return FieldScanOutcome(FieldScanState.SENSITIVE, "field")
            }
        }
        val count = runCatching { node.childCount }.getOrElse {
            return FieldScanOutcome(FieldScanState.UNKNOWN, "childCount_threw")
        }
        // Android/WebView trees can keep an off-screen or hidden container whose recycled child
        // handle is permanently null (Huawei Browser home news_content_layout). Huawei Contacts
        // contact_list_content similarly keeps GONE/ViewStub slots in childCount while the
        // framework returns null for those slots. Missing children under definitively invisible
        // parents or among readable visible siblings are skipped; a visible parent whose children
        // are all unreadable stays UNKNOWN, as do read exceptions and truncated budgets.
        val definitelyInvisible = runCatching { node.isVisibleToUser }.getOrNull() == false
        var childUnknownReason: String? = null
        var readableChildren = 0
        var missingChildren = 0
        var firstMissing = -1
        val limit = minOf(count, MAX_SCAN_CHILDREN)
        for (i in 0 until limit) {
            if (visited[0] >= MAX_SENSITIVE_SCAN_NODES) {
                return FieldScanOutcome(FieldScanState.UNKNOWN, "visited>=$MAX_SENSITIVE_SCAN_NODES")
            }
            val child = childAfterRefresh(node, i)
            if (child == null) {
                if (!definitelyInvisible) {
                    missingChildren++
                    if (firstMissing < 0) firstMissing = i
                }
                continue
            }
            readableChildren++
            when (val childOutcome = containsSensitiveFieldDetailed(child, depth + 1, visited)) {
                is FieldScanOutcome -> when (childOutcome.state) {
                    FieldScanState.SENSITIVE -> return childOutcome
                    FieldScanState.UNKNOWN -> if (childUnknownReason == null) {
                        childUnknownReason = "child[$i]:${childOutcome.reason}"
                    }
                    FieldScanState.CLEAN -> Unit
                }
            }
        }
        if (count > limit) return FieldScanOutcome(FieldScanState.UNKNOWN, "count>cap($count>$limit)")
        if (childUnknownReason != null) {
            return FieldScanOutcome(FieldScanState.UNKNOWN, childUnknownReason!!)
        }
        if (!definitelyInvisible && missingChildren > 0 && readableChildren == 0) {
            val cls = runCatching { node.className?.toString()?.substringAfterLast('.') }.getOrNull().orEmpty()
            val vid = runCatching { node.viewIdResourceName }.getOrNull().orEmpty().substringAfterLast('/')
            val vis = runCatching { node.isVisibleToUser }.getOrDefault(false)
            return FieldScanOutcome(
                FieldScanState.UNKNOWN,
                "children_unreadable@$firstMissing(parent=$cls#$vid n=$count vis=$vis d=$depth v=${visited[0]})",
            )
        }
        return FieldScanOutcome(FieldScanState.CLEAN, "ok")
    }

    private data class FoldedLabel(val primary: String, val joined: String)

    private fun normalizeLabel(raw: String?): String =
        raw?.replace('\u00A0', ' ')?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

    private fun isTitleId(viewId: String): Boolean =
        viewId.endsWith(":id/title") || viewId.endsWith("/title") ||
            viewId.endsWith(":id/switch_text") || viewId.endsWith("/switch_text")

    private fun isHeaderTitleId(viewId: String): Boolean =
        viewId.endsWith("action_bar_title") || viewId.contains("toolbar", ignoreCase = true)

    private fun screenLabelCandidate(node: AccessibilityNodeInfo): Pair<Int, String>? {
        val text = normalizeLabel(node.text?.toString()).ifBlank { normalizeLabel(node.contentDescription?.toString()) }
        if (text.isBlank() || text.length > 80) return null
        val id = node.viewIdResourceName.orEmpty()
        if (isHeaderTitleId(id)) return null
        return (if (isTitleId(id)) 0 else 1) to text
    }

    private fun buildFoldedLabel(texts: List<Pair<Int, String>>): FoldedLabel? {
        if (texts.isEmpty()) return null
        val distinct = texts.distinctBy { it.second }
        val primary = distinct.minByOrNull { it.first }?.second.orEmpty()
        val joined = distinct.take(4).joinToString(" ") { it.second }.take(100)
        return FoldedLabel(primary, joined)
    }

    private fun collectNonActionableTexts(
        root: AccessibilityNodeInfo,
        depth: Int,
        out: MutableList<Pair<Int, String>>,
        visited: IntArray,
    ) {
        if (visited[0] >= 28 || depth > 6 || out.size >= 4) return
        val clickable = runCatching { root.isClickable }.getOrDefault(false)
        val checkable = runCatching { root.isCheckable }.getOrDefault(false)
        if (clickable || checkable) return
        visited[0]++
        screenLabelCandidate(root)?.let { candidate ->
            if (out.none { it.second.equals(candidate.second, ignoreCase = true) }) out += candidate
        }
        val count = runCatching { root.childCount }.getOrDefault(0)
        for (i in 0 until minOf(count, 8)) {
            if (visited[0] >= 28 || out.size >= 4) break
            val child = runCatching { root.getChild(i) }.getOrNull() ?: continue
            collectNonActionableTexts(child, depth + 1, out, visited)
        }
    }

    private fun foldDescendantLabel(node: AccessibilityNodeInfo): FoldedLabel? {
        val texts = mutableListOf<Pair<Int, String>>()
        val visited = intArrayOf(0)
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(count, 8)) {
            if (visited[0] >= 28 || texts.size >= 4) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectNonActionableTexts(child, 1, texts, visited)
        }
        return buildFoldedLabel(texts)
    }

    private fun foldSurroundingLabel(node: AccessibilityNodeInfo): FoldedLabel? {
        var pathChild: AccessibilityNodeInfo = node
        var parent = runCatching { node.parent }.getOrNull()
        var levels = 0
        while (parent != null && levels < 6) {
            val ancestor = parent
            val texts = mutableListOf<Pair<Int, String>>()
            val visited = intArrayOf(0)
            screenLabelCandidate(ancestor)?.let { texts += it }
            val count = runCatching { ancestor.childCount }.getOrDefault(0)
            for (i in 0 until minOf(count, 8)) {
                if (visited[0] >= 28 || texts.size >= 4) break
                val child = runCatching { ancestor.getChild(i) }.getOrNull() ?: continue
                if (sameNode(child, pathChild)) continue
                collectNonActionableTexts(child, 1, texts, visited)
            }
            buildFoldedLabel(texts)?.let { return it }
            pathChild = ancestor
            parent = runCatching { ancestor.parent }.getOrNull()
            levels++
        }
        return null
    }

    private fun sameNode(a: AccessibilityNodeInfo, b: AccessibilityNodeInfo): Boolean {
        if (a == b) return true
        runCatching { a.refresh(); b.refresh() }
        val ra = Rect().also { runCatching { a.getBoundsInScreen(it) } }
        val rb = Rect().also { runCatching { b.getBoundsInScreen(it) } }
        return ra == rb && a.viewIdResourceName == b.viewIdResourceName &&
            a.className == b.className && a.text == b.text
    }

    private fun screenSize(): Pair<Int, Int> {
        return runCatching {
            // The real physical display is the coordinate space used by takeScreenshot and
            // dispatchGesture, regardless of whether the foreground app is fullscreen, letterboxed
            // by a display cutout, or inset by status/navigation bars. WindowMetrics can report the
            // narrower app window (e.g. 2280x1080 instead of 2388x1080), which would compress
            // normalized visual-tap coordinates and make right-edge buttons miss.
            val display = (getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY)
            val real = android.graphics.Point()
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealSize(real)
                if (real.x > 0 && real.y > 0) return@runCatching real.x to real.y
            }
            val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            val max = wm.maximumWindowMetrics.bounds
            if (max.width() > 0 && max.height() > 0) {
                max.width() to max.height()
            } else {
                val current = wm.currentWindowMetrics.bounds
                current.width() to current.height()
            }
        }.getOrElse {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private sealed class ScreenshotOutcome {
        data class Ok(
            val base64: String,
            val width: Int,
            val height: Int,
            val stats: CaptureFrameStats? = null,
        ) : ScreenshotOutcome()
        /** The system proved the window is secure (FLAG_SECURE / secure window). */
        data object SecureBlocked : ScreenshotOutcome()
        /** takeScreenshot failed for a non-security reason (interval/display/internal/timeout). */
        data class ApiFailed(val errorCode: Int?) : ScreenshotOutcome()
        /** The bitmap was captured but hardware conversion / scaling / JPEG encoding failed. */
        data class EncodeFailed(val detail: String) : ScreenshotOutcome()
    }

    private sealed class ScreenshotRaw {
        class Ok(val buffer: android.hardware.HardwareBuffer, val colorSpace: android.graphics.ColorSpace?) : ScreenshotRaw()
        data object SecureBlocked : ScreenshotRaw()
        data class ApiFailed(val errorCode: Int?) : ScreenshotRaw()
    }

    /**
     * The screenshot callback runs on the main thread; only hand the HardwareBuffer across and do the
     * software copy, downscale, JPEG compression and Base64 encoding on Dispatchers.Default so screen
     * capture does not block the accessibility main thread. Ownership of the HardwareBuffer is
     * tracked in [pendingBuffer] so a timeout/cancellation between the callback and the encode
     * coroutine can never leak it.
     */
    private suspend fun takeScreenshotSafe(maxSide: Int, deadlineElapsedMs: Long? = null): ScreenshotOutcome {
        if (deadlineElapsedMs != null && nowElapsed() >= deadlineElapsedMs) {
            return ScreenshotOutcome.ApiFailed(null)
        }
        val contentArea = screenshotContentAreaRatio()
        // H-02: window/resource preparation may consume the budget; recompute the screenshot wait
        // from the CURRENT time and never start takeScreenshot once nothing remains.
        val waitMs = ScreenshotPolicy.screenshotWaitMs(deadlineElapsedMs, nowElapsed())
        if (waitMs <= 0L) return ScreenshotOutcome.ApiFailed(null)
        val pendingBuffer = java.util.concurrent.atomic.AtomicReference<android.hardware.HardwareBuffer?>(null)
        val apiStart = nowElapsed()
        val raw: ScreenshotRaw? = try {
            withTimeoutOrNull(waitMs) {
                suspendCancellableCoroutine<ScreenshotRaw> { cont ->
                    runCatching {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            mainExecutor,
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    val buffer = screenshot.hardwareBuffer
                                    if (!cont.isActive) {
                                        runCatching { buffer.close() }
                                        return
                                    }
                                    pendingBuffer.set(buffer)
                                    try {
                                        cont.resume(ScreenshotRaw.Ok(buffer, screenshot.colorSpace))
                                    } catch (_: Throwable) {
                                        if (pendingBuffer.compareAndSet(buffer, null)) runCatching { buffer.close() }
                                    }
                                }

                                override fun onFailure(errorCode: Int) {
                                    if (!cont.isActive) return
                                    val rawOutcome = when (ScreenshotPolicy.classifyFailure(errorCode)) {
                                        ScreenshotFailureKind.SECURE_BLOCKED -> ScreenshotRaw.SecureBlocked
                                        else -> ScreenshotRaw.ApiFailed(errorCode)
                                    }
                                    cont.resume(rawOutcome)
                                }
                            },
                        )
                    }.onFailure {
                        if (cont.isActive) cont.resume(ScreenshotRaw.ApiFailed(null))
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // L4: cancellation between the callback and resumption must still release the buffer.
            pendingBuffer.getAndSet(null)?.let { runCatching { it.close() } }
            throw e
        }
        val apiMs = nowElapsed() - apiStart
        DroidCueDiag.log(
            "screenshot_api waitBudgetMs=$waitMs apiMs=$apiMs raw=${raw?.let { it::class.simpleName } ?: "TIMEOUT"}",
        )
        if (raw == null) {
            pendingBuffer.getAndSet(null)?.let { runCatching { it.close() } }
            return ScreenshotOutcome.ApiFailed(null)
        }
        return when (raw) {
            is ScreenshotRaw.SecureBlocked -> {
                pendingBuffer.getAndSet(null)?.let { runCatching { it.close() } }
                ScreenshotOutcome.SecureBlocked
            }
            is ScreenshotRaw.ApiFailed -> {
                pendingBuffer.getAndSet(null)?.let { runCatching { it.close() } }
                ScreenshotOutcome.ApiFailed(raw.errorCode)
            }
            is ScreenshotRaw.Ok -> {
                pendingBuffer.set(null)
                // L4: single ownership cleanup branch. encodeScreenshot owns and closes the buffer
                // once its Default block starts; otherwise this finally closes it exactly once.
                var ownedByUs = true
                try {
                    val encodeStart = nowElapsed()
                    val encoded = withContext(Dispatchers.Default) {
                        ownedByUs = false
                        encodeScreenshot(raw.buffer, raw.colorSpace, maxSide, contentArea, deadlineElapsedMs)
                    }
                    DroidCueDiag.log(
                        "screenshot_encode ms=${nowElapsed() - encodeStart} kind=${encoded::class.simpleName}",
                    )
                    encoded
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    ScreenshotOutcome.EncodeFailed(t.message ?: t.javaClass.simpleName)
                } finally {
                    if (ownedByUs) runCatching { raw.buffer.close() }
                }
            }
        }
    }

    private fun encodeScreenshot(
        buffer: android.hardware.HardwareBuffer,
        colorSpace: android.graphics.ColorSpace?,
        maxSide: Int,
        contentArea: ContentAreaRatio = ScreenshotContentPolicy.FALLBACK,
        deadlineElapsedMs: Long? = null,
    ): ScreenshotOutcome {
        var source: Bitmap? = null
        var software: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            // H-02: encoding/compression can cross the absolute deadline; check before starting and
            // before returning a finished frame so late captures are discarded as UNPROBED.
            if (deadlineElapsedMs != null && nowElapsed() >= deadlineElapsedMs) {
                return ScreenshotOutcome.ApiFailed(null)
            }
            source = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                ?: return ScreenshotOutcome.EncodeFailed("Bitmap.wrapHardwareBuffer 返回空")
            val w = source.width
            val h = source.height
            val target = ScreenshotPolicy.scaledSize(w, h, maxSide)
                ?: return ScreenshotOutcome.EncodeFailed("截图尺寸无效")
            // B1 regression fix: Bitmap.wrapHardwareBuffer() yields Config.HARDWARE, which a software
            // Canvas/createScaledBitmap path cannot operate on safely. Copy to ARGB_8888 first.
            val softwareBitmap = if (ScreenshotPolicy.requiresSoftwareCopy(source.config?.name) ||
                source.config == Bitmap.Config.HARDWARE
            ) {
                source.copy(Bitmap.Config.ARGB_8888, false)
                    ?: return ScreenshotOutcome.EncodeFailed("硬件位图无法复制到软件位图")
            } else {
                source
            }
            software = softwareBitmap
            val outBitmap = if (softwareBitmap.width == target.first && softwareBitmap.height == target.second) {
                softwareBitmap
            } else {
                Bitmap.createScaledBitmap(softwareBitmap, target.first, target.second, true).also { scaled = it }
            }
            val out = ByteArrayOutputStream()
            if (!outBitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)) {
                return ScreenshotOutcome.EncodeFailed("JPEG 编码失败")
            }
            val b64 = android.util.Base64.encodeToString(
                out.toByteArray(),
                android.util.Base64.NO_WRAP,
            )
            if (deadlineElapsedMs != null && nowElapsed() >= deadlineElapsedMs) {
                return ScreenshotOutcome.ApiFailed(null)
            }
            return ScreenshotOutcome.Ok(b64, outBitmap.width, outBitmap.height, captureFrameStats(outBitmap, contentArea))
        } catch (t: Throwable) {
            return ScreenshotOutcome.EncodeFailed(t.message ?: t.javaClass.simpleName)
        } finally {
            if (scaled != null && scaled !== software && scaled !== source) runCatching { scaled.recycle() }
            if (software != null && software !== source) runCatching { software.recycle() }
            if (source != null) runCatching { source.recycle() }
            runCatching { buffer.close() }
        }
    }

    /** Real system-bar insets (window bounds / system dimens) with a conservative fallback. */
    private fun screenshotContentAreaRatio(): ContentAreaRatio {
        val (_, displayHeight) = screenSize()
        if (displayHeight <= 0) return ScreenshotContentPolicy.FALLBACK
        var statusBarPx: Int? = null
        var navigationBarPx: Int? = null
        runCatching {
            windows?.forEach { window ->
                val type = runCatching { window.type }.getOrNull() ?: return@forEach
                if (type != AccessibilityWindowInfo.TYPE_SYSTEM) return@forEach
                val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull().orEmpty()
                if (!ScreenshotWindowPolicy.isSystemUiPackage(pkg)) return@forEach
                val rect = Rect()
                runCatching { window.getBoundsInScreen(rect) }.getOrNull() ?: return@forEach
                if (rect.width() <= 0 || rect.height() <= 0) return@forEach
                if (rect.top <= 0 && rect.height() < displayHeight * 0.12f) {
                    statusBarPx = maxOf(statusBarPx ?: 0, rect.height())
                }
                if (rect.bottom >= displayHeight && rect.height() < displayHeight * 0.15f) {
                    navigationBarPx = maxOf(navigationBarPx ?: 0, rect.height())
                }
            }
        }
        if (statusBarPx == null) statusBarPx = systemDimenPx("status_bar_height")
        if (navigationBarPx == null) navigationBarPx = systemDimenPx("navigation_bar_height")
        return ScreenshotContentPolicy.ratioFromInsets(statusBarPx, navigationBarPx, displayHeight)
    }

    private fun systemDimenPx(name: String): Int? = runCatching {
        val id = resources.getIdentifier(name, "dimen", "android")
        if (id > 0) resources.getDimensionPixelSize(id) else null
    }.getOrNull()

    /** Samples a small grid (plus the central region) for conservative black-frame detection. */
    private fun captureFrameStats(
        bitmap: Bitmap,
        contentArea: ContentAreaRatio = ScreenshotContentPolicy.FALLBACK,
    ): CaptureFrameStats {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return CaptureFrameStats(width, height, 0, 0, 0, 0, 0)
        }
        val stepX = maxOf(1, width / 48)
        val stepY = maxOf(1, height / 48)
        val left = (width * 0.2f).toInt()
        val right = (width * 0.8f).toInt()
        val top = (height * 0.15f).toInt()
        val bottom = (height * 0.85f).toInt()
        var sampled = 0
        var dark = 0
        var pureBlack = 0
        var centerSampled = 0
        var centerDark = 0
        var centerPureBlack = 0
        var maxChannel = 0
        // H-01: target/content region excluding measured system bar bands; edge bands capture
        // sparse dark-theme text/icons while the center remains pure black.
        val contentTop = (height * contentArea.contentTopRatio).toInt().coerceIn(0, (height - 1).coerceAtLeast(0))
        val contentBottom = (height * contentArea.contentBottomRatio).toInt().coerceIn(contentTop, (height - 1).coerceAtLeast(0))
        val contentHeight = (contentBottom - contentTop).coerceAtLeast(1)
        val edgeX = (width * 0.20f).toInt().coerceAtLeast(1)
        val edgeTop = contentTop + (contentHeight * 0.20f).toInt()
        val edgeBottom = contentBottom - (contentHeight * 0.20f).toInt()
        var contentSampled = 0
        var contentDark = 0
        var contentPureBlack = 0
        var contentEdgeBright = 0
        var contentInteriorBright = 0
        var contentInteriorHighBright = 0
        var contentMaxChannel = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val channel = maxOf(r, g, b)
                if (channel > maxChannel) maxChannel = channel
                val pure = channel == 0
                val nearBlack = channel <= 8
                sampled++
                if (nearBlack) dark++
                if (pure) pureBlack++
                if (x in left..right && y in top..bottom) {
                    centerSampled++
                    if (nearBlack) centerDark++
                    if (pure) centerPureBlack++
                }
                if (y in contentTop..contentBottom) {
                    contentSampled++
                    if (nearBlack) contentDark++
                    if (pure) contentPureBlack++
                    val inEdgeBand = x <= edgeX || x >= width - edgeX ||
                        y <= edgeTop || y >= edgeBottom
                    if (!inEdgeBand) {
                        // H5-01: brightness evidence is interior-only; edge pixels never raise the
                        // content max channel or the high-brightness count.
                        if (channel > contentMaxChannel) contentMaxChannel = channel
                        if (channel >= ScreenshotPolicy.SPARSE_TRUE_BLACK_MIN_TEXT_BRIGHTNESS) {
                            contentInteriorHighBright++
                        }
                    }
                    if (!nearBlack) {
                        if (inEdgeBand) {
                            contentEdgeBright++
                        } else {
                            contentInteriorBright++
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }
        return CaptureFrameStats(
            width = width,
            height = height,
            sampledPixels = sampled,
            nearBlackPixels = dark,
            centerSampledPixels = centerSampled,
            centerNearBlackPixels = centerDark,
            maxChannelValue = maxChannel,
            contentSampledPixels = contentSampled,
            contentNearBlackPixels = contentDark,
            pureBlackPixels = pureBlack,
            contentPureBlackPixels = contentPureBlack,
            centerPureBlackPixels = centerPureBlack,
            contentEdgeBrightPixels = contentEdgeBright,
            contentInteriorBrightPixels = contentInteriorBright,
            contentInteriorHighBrightPixels = contentInteriorHighBright,
            contentMaxChannelValue = contentMaxChannel,
        )
    }

    suspend fun currentSnapshotForCheck(): UiSnapshot? = when (val r = captureSnapshot(includeScreenshot = false)) {
        is CaptureResult.Ok -> r.snapshot
        else -> null
    }

    /**
     * B3: full-range page-context evidence for the approved observation, independent of the
     * 120-element snapshot summary cap. Uses the same collectNodes/MAX_NODE_SCAN range and element
     * extraction as the dispatch-time re-check ([currentPageContextEvidence]). The evidence is
     * marked incomplete when the scan was truncated, so follow-up side effects fail closed.
     */
    open suspend fun observePageContextEvidence(
        expectedPackage: String,
        target: ElementTargetSpec? = null,
    ): PageContextEvidence? = withContext(Dispatchers.Main.immediate) {
        collectFullRangePageContextEvidence(expectedPackage, target)
    }

    open suspend fun currentProtectedOrSensitive(): Pair<String, String>? = withContext(Dispatchers.Main.immediate) {
        protectedVisiblePackage()?.let { return@withContext it to "protected_app" }
        sensitiveVisiblePackage()?.let { return@withContext it to "sensitive_app" }
        null
    }

    /**
     * Self-UI secret guard: when the foreground is DroidCue's own UI, any control/element related to
     * API keys, tokens, access codes or lock credentials is refused outright (never confirmed).
     */
    private fun selfUiSecretElementDenied(
        label: String? = null,
        text: String? = null,
        description: String? = null,
        hint: String? = null,
        viewId: String? = null,
        className: String? = null,
    ): ActionResult? {
        if (!SelfAppSafetyPolicy.isSecretElement(text, description, hint, label, viewId, className)) return null
        return ActionResult.Blocked(
            packageName,
            SelfAppSafetyPolicy.CODE_SECRET_OPERATION,
            SelfAppSafetyPolicy.SECRET_FIELD_MESSAGE,
        )
    }

    private fun selfUiSecretNodeDenied(node: AccessibilityNodeInfo, fallbackLabel: String? = null): ActionResult? {
        val pkg = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault("")
        if (pkg != packageName) return null
        val text = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
        val desc = runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault("")
        val hint = if (Build.VERSION.SDK_INT >= 26) {
            runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
        } else ""
        val viewId = try { node.viewIdResourceName.orEmpty() } catch (_: Throwable) { "" }
        val cls = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
        selfUiSecretElementDenied(fallbackLabel, text, desc, hint, viewId, cls)?.let { return it }
        // Ancestors/descendants may hold the "显示"/"复制" label of a secret action.
        var cur = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (cur != null && depth < 3) {
            val curText = runCatching { cur.text?.toString().orEmpty() }.getOrDefault("")
            val curDesc = runCatching { cur.contentDescription?.toString().orEmpty() }.getOrDefault("")
            selfUiSecretElementDenied(null, curText, curDesc, null, null, null)?.let { return it }
            cur = runCatching { cur.parent }.getOrNull()
            depth++
        }
        return null
    }

    private fun selfUiSecretPointDenied(x: Float, y: Float, kind: PointActionKind): ActionResult? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val pkg = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        if (pkg != packageName) return null
        val intent = livePointIntent(x, y, kind) ?: return null
        val label = intent.target?.label.orEmpty()
        if (SelfAppSafetyPolicy.isSecretText(label) ||
            SelfAppSafetyPolicy.isSecretText(intent.riskText) ||
            SelfAppSafetyPolicy.isSecretActionLabel(label) ||
            SelfAppSafetyPolicy.referencesSecretAction(intent.riskText)
        ) {
            return ActionResult.Blocked(
                packageName,
                SelfAppSafetyPolicy.CODE_SECRET_OPERATION,
                SelfAppSafetyPolicy.SECRET_FIELD_MESSAGE,
            )
        }
        return null
    }

    open suspend fun performTapElement(
        selector: Selector,
        expectedFingerprint: String? = null,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
        gestureApproved: Boolean = false,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            guardForeground()?.let { return@withContext it }
            checkDispatchGuard(guard)?.let { return@withContext it }
            if (approvedTargets.isEmpty()) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：未找到经风险评估的批准目标，未执行动作", stale = true,
                )
            }
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val node = when (val lookup = resolveSelectorNode(root, selector)) {
                is NodeLookup.Found -> lookup.node
                // With an approved target set the target was already assessed over the full live
                // range: disappearance is a page change (stale re-observe), never a fallback signal.
                NodeLookup.NotFound -> return@withContext if (approvedTargets.isNotEmpty()) {
                    ActionResult.Failure("snapshot_stale：批准的目标元素不存在或已变化，未执行动作", stale = true)
                } else {
                    ActionResult.Failure("目标元素不存在或已消失", notFound = true)
                }
                NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                    "snapshot_stale：目标元素无法唯一确定，未执行动作", stale = true,
                )
                NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                    "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
                )
            }
            selfUiSecretNodeDenied(node, selector.text ?: selector.contentDescription)?.let { return@withContext it }
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect.width() <= 0 || rect.height() <= 0) {
                return@withContext ActionResult.Failure("目标元素没有可点击区域", stale = true)
            }
            if (ApprovedTargetPolicy.approvedActionableIndices(
                    nodeChain(node).specs, approvedTargets, longPress = false,
                ).isEmpty()
            ) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：目标控件与批准对象不一致，未执行动作", stale = true,
                )
            }
            if (secureState == SecureScreenState.ALLOWED) {
                tapMarker.show(rect.exactCenterX(), rect.exactCenterY())
            }
            checkDispatchGuard(guard)?.let { return@withContext it }
            nodeThenGesture(
                secureState = secureState,
                nodeAvailable = true,
                nodeAction = { clickNodeOrAncestor(node, approvedTargets).also { if (it) notifyDispatched(guard, AUTOMATION_CLICK_EVENTS) } },
                nodeSuccessMessage = "已点击 ${selector.display}",
                gestureSuccessMessage = "已点击 ${selector.display}",
                gestureAction = {
                    val tapKind = if (runCatching { node.isCheckable }.getOrDefault(false)) {
                        PointActionKind.TOGGLE
                    } else {
                        PointActionKind.TAP
                    }
                    if (!gestureApproved ||
                        !pointMatchesApproved(rect.exactCenterX(), rect.exactCenterY(), approvedTargets, tapKind)
                    ) {
                        ActionResult.Failure("snapshot_stale：坐标落点控件与批准对象不一致，未执行动作", stale = true)
                    } else {
                        val pointGuard = guard?.withPointConstraint(
                            PointDispatchConstraint(
                                rect.exactCenterX(), rect.exactCenterY(), approvedTargets, false, tapKind,
                            ),
                        )
                        dispatchTapGuarded(rect.exactCenterX(), rect.exactCenterY(), pointGuard)
                    }
                },
            )
        }

    /**
     * Snapshot-element tap with strict unique target resolution (B1/H6):
     * - the live node must uniquely match the snapshot element's bounds/attributes; ambiguous or
     *   missing targets return snapshot_stale instead of falling back to the first same-id node;
     * - [preferGesture] is only honored when coordinate gestures are allowed;
     * - on FLAG_SECURE pages ([allowCoordinateFallback] = false) only node actions may run.
     */
    open suspend fun performTapElement(
        element: ScreenElement,
        preferGesture: Boolean = false,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
        gestureApproved: Boolean = false,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            guardForeground()?.let { return@withContext it }
            checkDispatchGuard(guard)?.let { return@withContext it }
            if (approvedTargets.isEmpty()) {
                DroidCueDiag.log(
                    "tap_rejected approvedTargets=empty element=${DroidCueDiag.describeElement(element)}",
                )
                val reason = if (element.bounds == null) {
                    "目标元素「${element.readableName.take(20)}」没有可点击区域（bounds 为空）"
                } else {
                    "未找到经风险评估的批准目标"
                }
                return@withContext ActionResult.Failure(
                    "snapshot_stale：$reason，未执行动作。请选择有可见区域的元素，或用截图坐标点击。",
                    stale = true,
                )
            }
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val allowMovedTarget = guard?.allowMovedTarget == true
            val node = when (
                val lookup = resolveWithSpec(
                    root,
                    ElementTargetResolver.specOf(element),
                    allowBoundsChange = allowMovedTarget,
                )
            ) {
                is NodeLookup.Found -> lookup.node
                NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                    "snapshot_stale：目标元素不存在或已变化，未执行动作", stale = true,
                )
                NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                    "snapshot_stale：目标元素无法唯一确定，未执行动作", stale = true,
                )
                NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                    "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
                )
            }
            selfUiSecretNodeDenied(node, element.readableName)?.let { return@withContext it }
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect.width() <= 0 || rect.height() <= 0) {
                return@withContext ActionResult.Failure("snapshot_stale：目标元素没有可点击区域", stale = true)
            }
            // Ordinary fast-dispatch from an unsettled/animated observation may follow the SAME
            // semantic node to its live rectangle; all approval/gesture point constraints are
            // rebased to that live rectangle. Ambiguous/missing semantic matches keep old bounds
            // and fail closed below.
            val approvalTargets = if (allowMovedTarget) {
                ApprovedTargetPolicy.rebaseApprovedToLive(
                    nodeChain(node).specs,
                    approvedTargets,
                )
            } else {
                approvedTargets
            }
            // Some OEM launchers (e.g. vivo/Origin) report ACTION_CLICK success on app icons but do
            // not launch the activity. A real touch at the element center launches correctly.
            val launcherIconTap = secureState == SecureScreenState.ALLOWED &&
                element.clickable && element.label.isNotBlank() &&
                isHomeLauncherPackage(element.packageName)
            if (!preferGesture && !launcherIconTap && ApprovedTargetPolicy.approvedActionableIndices(
                    nodeChain(node).specs, approvalTargets, longPress = false,
                ).isEmpty() && !(gestureApproved && secureState == SecureScreenState.ALLOWED)
            ) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：目标控件与批准对象不一致，未执行动作", stale = true,
                )
            }
            if (preferGesture || launcherIconTap) {
                if (secureState != SecureScreenState.ALLOWED) {
                    return@withContext ActionResult.Failure(
                        if (secureState == SecureScreenState.SECURE_BLOCKED) "FLAG_SECURE 页面禁止坐标手势，未执行动作"
                        else "尚未确认页面是否禁止截屏，禁止坐标手势，未执行动作",
                    )
                }
                val tapKind = if (element.checkable) PointActionKind.TOGGLE else PointActionKind.TAP
                if ((!gestureApproved && !launcherIconTap) ||
                    !pointMatchesApproved(rect.exactCenterX(), rect.exactCenterY(), approvalTargets, tapKind)
                ) {
                    return@withContext ActionResult.Failure(
                        "snapshot_stale：坐标落点控件与批准对象不一致，未执行动作", stale = true,
                    )
                }
                val pointGuard = guard?.withPointConstraint(
                    PointDispatchConstraint(
                        rect.exactCenterX(), rect.exactCenterY(), approvalTargets, false, tapKind,
                    ),
                )
                when (val tap = dispatchTapGuarded(rect.exactCenterX(), rect.exactCenterY(), pointGuard)) {
                    is ActionResult.Success -> return@withContext ActionResult.Success("已点击 ${element.readableName}", dispatched = tap.dispatched)
                    is ActionResult.Blocked -> return@withContext tap
                    is ActionResult.Failure -> if (tap.cancelled || tap.stale || tap.uncertain) return@withContext tap
                    is ActionResult.TakeOver -> return@withContext tap
                }
            } else if (secureState == SecureScreenState.ALLOWED) {
                tapMarker.show(rect.exactCenterX(), rect.exactCenterY())
            }
            checkDispatchGuard(guard)?.let { return@withContext it }
            val result = nodeThenGesture(
                secureState = secureState,
                nodeAvailable = true,
                nodeAction = { clickNodeOrAncestor(node, approvalTargets).also { if (it) notifyDispatched(guard, AUTOMATION_CLICK_EVENTS) } },
                nodeSuccessMessage = "已点击 ${element.readableName}",
                gestureSuccessMessage = "已点击 ${element.readableName}",
                gestureAction = {
                    val tapKind = if (element.checkable) PointActionKind.TOGGLE else PointActionKind.TAP
                    if (!gestureApproved ||
                        !pointMatchesApproved(rect.exactCenterX(), rect.exactCenterY(), approvalTargets, tapKind)
                    ) {
                        ActionResult.Failure(
                            "snapshot_stale：坐标落点控件与批准对象不一致，未执行动作", stale = true,
                        )
                    } else {
                        val pointGuard = guard?.withPointConstraint(
                            PointDispatchConstraint(
                                rect.exactCenterX(), rect.exactCenterY(), approvalTargets, false, tapKind,
                            ),
                        )
                        dispatchTapGuarded(rect.exactCenterX(), rect.exactCenterY(), pointGuard)
                    }
                },
            )
            result
        }

    /**
     * Sets a switch to [expectedChecked] and verifies by re-reading its checked state from the live
     * tree (snapshot fallback). Every click/gesture retry re-checks cancellation, connection and
     * foreground safety at the dispatch boundary; [allowGestureFallback]=false (FLAG_SECURE) forbids
     * coordinate fallback. Returns Failure("postcheck_failed：...") if the target state is not observed.
     */
    open suspend fun performSetToggle(
        element: ScreenElement,
        expectedChecked: Boolean,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
        gestureApproved: Boolean = false,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            guardForeground()?.let { return@withContext it }
            checkDispatchGuard(guard)?.let { return@withContext it }
            if (approvedTargets.isEmpty()) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：未找到经风险评估的批准开关对象，未执行动作", stale = true,
                )
            }
            val name = element.readableName
            val targetState = stateName(expectedChecked)
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val node = when (val lookup = resolveNodeForElement(root, element)) {
                is NodeLookup.Found -> lookup.node
                NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                    "snapshot_stale：目标开关「$name」不存在或已变化", stale = true,
                )
                NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                    "snapshot_stale：目标开关「$name」无法唯一确定", stale = true,
                )
                NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                    "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
                )
            }
            selfUiSecretNodeDenied(node, element.readableName)?.let { return@withContext it }
            val initial = readNodeChecked(node) ?: readToggleChecked(element)
                ?: return@withContext ActionResult.Failure("postcheck_failed：无法读取开关「$name」当前状态")
            if (initial == expectedChecked) {
                return@withContext ActionResult.Success("「$name」已是${targetState}状态", dispatched = false, noOp = true)
            }
            var lastKnown = initial
            var dispatched = false
            for (candidate in toggleClickCandidates(node, approvedTargets)) {
                // Nothing was dispatched yet while candidates are tried, so this is a first side
                // effect bound strictly to the approved snapshot/target chain.
                val denied = checkDispatchGuard(guard, DispatchPhase.PRE_DISPATCH)
                if (denied != null) return@withContext denied
                val performed = runCatching { candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                if (!performed) continue
                dispatched = true
                notifyDispatched(guard, AUTOMATION_CLICK_EVENTS)
                // H8: once a click was accepted, a failed/unchanged readback must NOT try another
                // candidate or click again (that can flip a switch twice). Re-observe instead.
                when (val wait = awaitToggleState(element, expectedChecked, initial, guard, dispatched)) {
                    ToggleWait.Reached -> return@withContext ActionResult.Success(
                        "已${if (expectedChecked) "打开" else "关闭"}「$name」",
                        dispatched = true,
                    )
                    is ToggleWait.Unchanged -> return@withContext ActionResult.Failure(
                        "postcheck_failed：点击「$name」后开关仍为${stateName(wait.actual)}，请重新观察后再决定，未重复点击",
                        dispatched = true,
                    )
                    is ToggleWait.ChangedOther -> return@withContext ActionResult.Failure(
                        "postcheck_failed：点击「$name」后状态变为${stateName(wait.actual)}，期望${targetState}，请重新观察后再决定",
                        dispatched = true,
                    )
                    ToggleWait.Unknown -> return@withContext ActionResult.Failure(
                        "postcheck_failed：点击「$name」后无法回读开关状态，请重新观察后再决定",
                        dispatched = true,
                    )
                    is ToggleWait.Aborted -> return@withContext toggleAbortResult(wait.reason, dispatched)
                }
            }
            if (secureState != SecureScreenState.ALLOWED) {
                val label = if (secureState == SecureScreenState.SECURE_BLOCKED) "FLAG_SECURE 页面" else "尚未确认是否禁止截屏的页面"
                return@withContext ActionResult.Failure("${label}节点动作失败，禁止坐标手势")
            }
            val switchRect = element.bounds?.takeIf { it.width() > 0 && it.height() > 0 }
                ?: Rect().also { runCatching { node.getBoundsInScreen(it) } }
            val rowRect = clickableAncestorRect(node)
            val gesturePoints = buildList {
                if (switchRect.width() > 0 && switchRect.height() > 0) {
                    add(switchRect.exactCenterX() to switchRect.exactCenterY())
                }
                if (rowRect != null) add(rowRect.exactCenterX() to rowRect.exactCenterY())
            }.distinctBy { (x, y) -> "${x.toInt()},${y.toInt()}" }
            var attemptedGesture = false
            for ((x, y) in gesturePoints) {
                if (!gestureApproved || !pointMatchesApproved(x, y, approvedTargets, PointActionKind.TOGGLE)) continue
                checkDispatchGuard(guard, DispatchPhase.PRE_DISPATCH)?.let { denied -> return@withContext denied }
                attemptedGesture = true
                val pointGuard = guard?.withPointConstraint(
                    PointDispatchConstraint(x, y, approvedTargets, false, PointActionKind.TOGGLE),
                )
                val tap = dispatchTapGuarded(x, y, pointGuard)
                if (tap is ActionResult.Blocked) return@withContext tap
                if (tap is ActionResult.Failure && tap.sideEffectStarted) return@withContext tap
                if (tap is ActionResult.Failure && (tap.cancelled || tap.stale)) return@withContext tap
                if (tap !is ActionResult.Success) continue
                dispatched = true
                when (val wait = awaitToggleState(element, expectedChecked, lastKnown, guard, dispatched)) {
                    ToggleWait.Reached -> return@withContext ActionResult.Success(
                        "已${if (expectedChecked) "打开" else "关闭"}「$name」",
                        dispatched = true,
                    )
                    is ToggleWait.Unchanged -> return@withContext ActionResult.Failure(
                        "postcheck_failed：点击「$name」后开关仍为${stateName(wait.actual)}，请重新观察后再决定，未重复点击",
                        dispatched = true,
                    )
                    is ToggleWait.ChangedOther -> return@withContext ActionResult.Failure(
                        "postcheck_failed：点击「$name」后状态变为${stateName(wait.actual)}，期望${targetState}，请重新观察后再决定",
                        dispatched = true,
                    )
                    ToggleWait.Unknown -> return@withContext ActionResult.Failure(
                        "postcheck_failed：点击「$name」后无法回读开关状态，请重新观察后再决定",
                        dispatched = true,
                    )
                    is ToggleWait.Aborted -> return@withContext toggleAbortResult(wait.reason, dispatched)
                }
            }
            if (gesturePoints.isNotEmpty() && !attemptedGesture) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：开关实际执行对象与批准范围不一致，请重新观察后确认", stale = true,
                )
            }
            ActionResult.Failure(
                "postcheck_failed：点击「$name」后开关仍为${stateName(lastKnown)}，期望${targetState}",
                dispatched = dispatched,
            )
        }

    /** Preserves the real safety block/cancellation result while keeping the dispatch fact. */
    private fun toggleAbortResult(reason: ActionResult, dispatched: Boolean): ActionResult {
        val withFact = DispatchOutcomePolicy.withDispatchFact(reason, dispatched)
        return when (withFact) {
            is ActionResult.Blocked -> withFact
            is ActionResult.Failure -> withFact
            else -> ActionResult.Failure(
                "postcheck_failed：动作已派发但后续验证被中断，开关状态未确认",
                dispatched = dispatched,
            )
        }
    }

    private fun stateName(checked: Boolean): String = if (checked) "开启" else "关闭"

    private sealed class ToggleWait {
        data object Reached : ToggleWait()
        data class Unchanged(val actual: Boolean) : ToggleWait()
        data class ChangedOther(val actual: Boolean) : ToggleWait()
        data object Unknown : ToggleWait()
        data class Aborted(val reason: ActionResult) : ToggleWait()
    }

    private suspend fun awaitToggleState(
        element: ScreenElement,
        expected: Boolean,
        initial: Boolean,
        guard: ActionDispatchGuard? = null,
        dispatched: Boolean = false,
    ): ToggleWait {
        // H-06: fixed readback polling is clipped by the absolute remaining budget.
        val now = nowElapsed()
        val deadline = listOfNotNull(now + TOGGLE_VERIFY_MS, guard?.deadlineElapsedMs).minOrNull() ?: Long.MAX_VALUE
        var lastKnown: Boolean? = null
        while (true) {
            // Read-only verification after the action: safety gates + package only.
            checkDispatchGuard(guard, if (dispatched) DispatchPhase.POST_VERIFY else DispatchPhase.PRE_DISPATCH)?.let {
                return ToggleWait.Aborted(it)
            }
            val current = readToggleChecked(element, guard?.deadlineElapsedMs)
            if (current != null) {
                if (current == expected) return ToggleWait.Reached
                lastKnown = current
                if (current != initial) return ToggleWait.ChangedOther(current)
            }
            val remaining = deadline - nowElapsed()
            if (remaining <= 0L) break
            delay(minOf(120L, remaining))
        }
        return when {
            lastKnown == null -> ToggleWait.Unknown
            lastKnown == initial -> ToggleWait.Unchanged(lastKnown)
            else -> ToggleWait.ChangedOther(lastKnown)
        }
    }

    private suspend fun readToggleChecked(element: ScreenElement, deadlineElapsedMs: Long? = null): Boolean? {
        val root = rootInActiveWindow
        if (root != null) {
            val node = (resolveNodeForElement(root, element) as? NodeLookup.Found)?.node
            if (node != null) readNodeChecked(node)?.let { return it }
        }
        val captured = captureSnapshot(includeScreenshot = false, deadlineElapsedMs = deadlineElapsedMs)
        if (captured is CaptureResult.Ok) {
            // H8: switch readback uses the same strict unique selector resolver, never heuristics
            // that could read a different row's switch after a toggle.
            val hit = captured.snapshot.find(element.selector)
            return hit?.takeIf { it.checkable }?.checked
        }
        return null
    }

    private fun readNodeChecked(node: AccessibilityNodeInfo): Boolean? {
        runCatching { node.refresh() }
        if (runCatching { node.isCheckable }.getOrDefault(false)) {
            return runCatching { node.isChecked }.getOrNull()
        }
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(node, nodes, 0)
        val descendant = nodes.firstOrNull {
            runCatching { it.isCheckable && it.isVisibleToUser }.getOrDefault(false)
        } ?: return null
        runCatching { descendant.refresh() }
        return runCatching { descendant.isChecked }.getOrNull()
    }

    private sealed class NodeLookup {
        data class Found(val node: AccessibilityNodeInfo) : NodeLookup()
        data object NotFound : NodeLookup()
        data object Ambiguous : NodeLookup()
        /** The tree traversal hit its node/depth budget: uniqueness cannot be proven. */
        data object Incomplete : NodeLookup()
    }

    /**
     * Strict unique resolution of a snapshot element in the live tree (B1). Only visible nodes are
     * considered; bounds + full semantic attributes must match and ambiguous matches are refused.
     * There is no fallback to the first node sharing the resource id or to any editable field.
     * Candidate specs are only constructed for nodes that can match the target bounds, keeping the
     * main-thread scan bounded.
     */
    private fun resolveNodeForElement(root: AccessibilityNodeInfo, element: ScreenElement): NodeLookup =
        resolveWithSpec(root, ElementTargetResolver.specOf(element))

    private fun resolveWithSpec(
        root: AccessibilityNodeInfo,
        target: ElementTargetSpec,
        allowBoundsChange: Boolean = false,
    ): NodeLookup {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val complete = collectNodes(root, nodes, 0)
        if (!complete) return NodeLookup.Incomplete
        val targetBounds = target.bounds
        val ignoreBounds = allowBoundsChange && targetBounds != null
        val needLabelHint = target.labelHint.isNotBlank()
        val visibleNodes = mutableListOf<AccessibilityNodeInfo>()
        val specs = mutableListOf<ElementTargetSpec>()
        val windowIdentity = currentWindowIdentity(runCatching { root.packageName?.toString().orEmpty() }.getOrDefault(""), root).orEmpty()
        nodes.forEach { node ->
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return@forEach
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            val bounds = rect.takeIf { it.width() > 0 && it.height() > 0 }
            if (targetBounds != null && !ignoreBounds) {
                val candidateBounds = bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) }
                if (!ElementTargetResolver.boundsMatchForLookup(targetBounds, candidateBounds, allowBoundsChange)) {
                    return@forEach
                }
            }
            val text = node.text?.toString().orEmpty().trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty().trim() else ""
            val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
            if (targetBounds == null && !needLabelHint) {
                val anchorMatch = (target.viewId.isNotBlank() && viewId == target.viewId) ||
                    (target.text.isNotBlank() && text == target.text.trim()) ||
                    (target.description.isNotBlank() && desc == target.description.trim())
                if (!anchorMatch) return@forEach
            }
            val className = node.className?.toString()?.substringAfterLast('.') ?: "View"
            val checkable = runCatching { node.isCheckable }.getOrDefault(false)
            val checked = runCatching { node.isChecked }.getOrDefault(false)
            val clickable = runCatching { node.isClickable }.getOrDefault(false)
            val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
            val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
            val editable = runCatching { node.isEditable }.getOrDefault(false)
            val enabled = runCatching { node.isEnabled }.getOrDefault(true)
            val actionable = clickable || longClickable || scrollable || editable || checkable
            val ownLabel = text.ifBlank { desc }.ifBlank { hint }
            val labelHint = if (needLabelHint) inferredLabelForNode(node, ownLabel, actionable, checkable) else ""
            val spec = ElementTargetResolver.specOfNode(
                bounds = bounds?.let { ElementBounds(it.left, it.top, it.right, it.bottom) },
                viewId = viewId,
                text = text,
                description = desc,
                hint = hint,
                className = className,
                checkable = checkable,
                checked = checked,
                clickable = clickable,
                longClickable = longClickable,
                scrollable = scrollable,
                editable = editable,
                enabled = enabled,
                packageName = node.packageName?.toString().orEmpty(),
                labelHint = labelHint,
                windowIdentity = windowIdentity,
                formContext = if (editable) formContextForNode(node) else "",
            )
            visibleNodes += node
            specs += spec
        }
        val result = ElementTargetResolver.resolve(target, specs, allowBoundsChange)
        if (result is ElementResolveResult.NotFound && (target.editable == true || target.viewId.contains("search", ignoreCase = true))) {
            DroidCueDiag.log(
                "resolve_miss target=" + target.viewId.take(48) + "/" + target.className.take(20) +
                    " bounds=${target.bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "null"}" +
                    " hintLen=${target.hint.length} formHash=${target.formContext.hashCode()} allowBounds=$allowBoundsChange" +
                    " rootPkg=${runCatching { root.packageName?.toString() }.getOrNull()}" +
                    " rootCls=${runCatching { root.className?.toString() }.getOrNull()}" +
                    " rootWin=${runCatching { root.windowId }.getOrNull()}" +
                    " nodes=${nodes.size} visible=${specs.size} candidates=" +
                    specs.filter { it.editable == true || (target.viewId.isNotBlank() && it.viewId == target.viewId) }
                        .joinToString(" || ") { c ->
                            "cls=${c.className.take(20)} vid=${c.viewId.take(48)} " +
                                "bounds=${c.bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "null"}" +
                                " hintLen=${c.hint.length} formHash=${c.formContext.hashCode()} " +
                                "click=${c.clickable} edit=${c.editable} win=${c.windowIdentity.hashCode()}"
                        },
            )
        }
        return when (result) {
            is ElementResolveResult.Unique -> NodeLookup.Found(visibleNodes[result.index])
            ElementResolveResult.NotFound -> NodeLookup.NotFound
            ElementResolveResult.Ambiguous -> NodeLookup.Ambiguous
        }
    }

    /** Strict multi-field selector resolution: all provided fields must match one unique node. */
    private fun resolveSelectorNode(root: AccessibilityNodeInfo, selector: Selector): NodeLookup {
        if (selector.isEmpty) return NodeLookup.NotFound
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val complete = collectNodes(root, nodes, 0)
        if (!complete) return NodeLookup.Incomplete
        val candidates = nodes.map { node ->
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            val bounds = rect.takeIf { it.width() > 0 && it.height() > 0 }
                ?.let { ElementBounds(it.left, it.top, it.right, it.bottom) }
            val text = node.text?.toString().orEmpty().trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty().trim() else ""
            SelectorCandidate(
                bounds = bounds,
                viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty(),
                text = text,
                description = desc,
                label = text.ifBlank { desc }.ifBlank { hint },
                className = node.className?.toString()?.substringAfterLast('.') ?: "View",
                packageName = node.packageName?.toString().orEmpty(),
                clickable = runCatching { node.isClickable }.getOrDefault(false),
                longClickable = runCatching { node.isLongClickable }.getOrDefault(false),
                scrollable = runCatching { node.isScrollable }.getOrDefault(false),
                editable = runCatching { node.isEditable }.getOrDefault(false),
                checkable = runCatching { node.isCheckable }.getOrDefault(false),
                checked = runCatching { node.isChecked }.getOrDefault(false),
                enabled = runCatching { node.isEnabled }.getOrDefault(true),
                visible = runCatching { node.isVisibleToUser }.getOrDefault(false),
            )
        }
        return when (val result = SelectorTargetResolver.resolve(selector, candidates)) {
            is ElementResolveResult.Unique -> NodeLookup.Found(nodes[result.index])
            ElementResolveResult.NotFound -> NodeLookup.NotFound
            ElementResolveResult.Ambiguous -> NodeLookup.Ambiguous
        }
    }

    /** Builds a strict identity spec from a live node (used by legacy selector-based input paths). */
    private fun specOfLiveNode(node: AccessibilityNodeInfo): ElementTargetSpec {
        val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
        val bounds = rect.takeIf { it.width() > 0 && it.height() > 0 }
            ?.let { ElementBounds(it.left, it.top, it.right, it.bottom) }
        val text = node.text?.toString().orEmpty().trim()
        val desc = node.contentDescription?.toString().orEmpty().trim()
        val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty().trim() else ""
        val clickable = runCatching { node.isClickable }.getOrDefault(false)
        val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        val editable = runCatching { node.isEditable }.getOrDefault(false)
        val checkable = runCatching { node.isCheckable }.getOrDefault(false)
        val checked = runCatching { node.isChecked }.getOrDefault(false)
        val enabled = runCatching { node.isEnabled }.getOrDefault(true)
        val actionable = clickable || longClickable || scrollable || editable || checkable
        val ownLabel = text.ifBlank { desc }.ifBlank { hint }
        val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
        val className = node.className?.toString()?.substringAfterLast('.') ?: "View"
        val labelHint = if (isFakeSearchEntryNode(node, viewId, className, clickable, editable)) {
            "搜索"
        } else {
            inferredLabelForNode(node, ownLabel, actionable, checkable)
        }
        val pkg = node.packageName?.toString().orEmpty()
        return ElementTargetResolver.specOfNode(
            bounds = bounds,
            viewId = viewId,
            text = text,
            description = desc,
            hint = hint,
            className = className,
            checkable = checkable,
            checked = checked,
            clickable = clickable,
            longClickable = longClickable,
            scrollable = scrollable,
            editable = editable,
            enabled = enabled,
            packageName = pkg,
            labelHint = labelHint,
            windowIdentity = currentWindowIdentity(pkg, rootInActiveWindow).orEmpty(),
            formContext = if (editable) formContextForNode(node) else "",
        )
    }

    private fun specLabel(spec: ElementTargetSpec): String =
        spec.text.trim().ifBlank { spec.description.trim() }.ifBlank { spec.hint.trim() }.ifBlank { spec.labelHint.trim() }

    /** Same semantic name as ScreenElement.semanticLabel (placeholder hint excluded). */
    private fun specSemanticLabel(spec: ElementTargetSpec): String =
        spec.labelHint.trim().ifBlank {
            RiskTextPolicy.join(spec.text, spec.description)
        }.ifBlank { specLabel(spec) }

    private data class NodeChain(
        val nodes: List<AccessibilityNodeInfo>,
        val specs: List<ElementTargetSpec>,
    )

    private fun nodeChain(node: AccessibilityNodeInfo, maxDepth: Int = 4): NodeChain {
        val nodes = ArrayList<AccessibilityNodeInfo>(maxDepth + 1)
        val specs = ArrayList<ElementTargetSpec>(maxDepth + 1)
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth <= maxDepth) {
            val current = cur
            nodes += current
            specs += specOfLiveNode(current)
            cur = runCatching { current.parent }.getOrNull()
            depth++
        }
        return NodeChain(nodes, specs)
    }

    private fun nodeMatchesApproved(node: AccessibilityNodeInfo, approvedTargets: List<ElementTargetSpec>): Boolean =
        ApprovedTargetPolicy.allows(specOfLiveNode(node), approvedTargets)

    /**
     * B2 constraint: an empty approved set never clicks anything; a non-empty set allows only
     * nodes whose full identity is part of the approved effective-target chain (ancestor/toggle
     * fallbacks can never click an unassessed high-risk parent).
     */
    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo, approvedTargets: List<ElementTargetSpec> = emptyList()): Boolean {
        if (approvedTargets.isEmpty()) return false
        val chain = nodeChain(node)
        val indices = ApprovedTargetPolicy.approvedActionableIndices(chain.specs, approvedTargets, longPress = false)
        for (index in indices) {
            if (runCatching { chain.nodes[index].performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    private fun toggleClickCandidates(
        node: AccessibilityNodeInfo,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
    ): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        fun addIfActionable(candidate: AccessibilityNodeInfo) {
            if (!runCatching { candidate.isClickable || candidate.isCheckable }.getOrDefault(false)) return
            if (!nodeMatchesApproved(candidate, approvedTargets)) return
            if (result.none { sameNode(it, candidate) }) result += candidate
        }
        addIfActionable(node)
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(childCount, 8)) {
            runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it to 1) }
        }
        var visited = 0
        while (queue.isNotEmpty() && visited < 20) {
            visited++
            val (child, depth) = queue.removeFirst()
            if (runCatching { child.isClickable || child.isCheckable }.getOrDefault(false)) {
                addIfActionable(child)
                continue
            }
            if (depth < 2) {
                val count = runCatching { child.childCount }.getOrDefault(0)
                for (i in 0 until minOf(count, 8)) {
                    runCatching { child.getChild(i) }.getOrNull()?.let { queue.add(it to depth + 1) }
                }
            }
        }
        var cur = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (cur != null && depth < 4) {
            val current = cur
            addIfActionable(current)
            cur = runCatching { current.parent }.getOrNull()
            depth++
        }
        return result
    }

    /** Live full-range point targets/screen size, null when the scan is incomplete/unavailable. */
    private fun livePointTargets(): Pair<List<RiskTarget>, Pair<Int, Int>>? {
        val root = rootInActiveWindow ?: return null
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        if (!collectNodes(root, nodes, 0)) return null
        val targets = nodes.mapIndexedNotNull { index, node ->
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return@mapIndexedNotNull null
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect.width() <= 0 || rect.height() <= 0) return@mapIndexedNotNull null
            val spec = specOfLiveNode(node)
            RiskTarget(
                id = index,
                label = specLabel(spec),
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                checkable = spec.checkable == true,
                source = "tree",
                clickable = spec.clickable == true,
                longClickable = spec.longClickable == true,
                semanticLabel = specSemanticLabel(spec),
            )
        }
        val (width, height) = screenSize()
        if (width <= 0 || height <= 0) return null
        return targets to (width to height)
    }

    /** Live full-range point classification with the action-kind rules, null when incomplete. */
    private fun livePointIntent(
        x: Float,
        y: Float,
        kind: PointActionKind = PointActionKind.TAP,
    ): TapIntent? {
        val (targets, size) = livePointTargets() ?: return null
        val (width, height) = size
        val xNorm = x.toDouble() / width * 1000.0
        val yNorm = y.toDouble() / height * 1000.0
        return ActionRiskPolicy.classifyPoint(targets, xNorm, yNorm, width, height, kind)
    }

    /**
     * B2/H7: dispatch-time point constraint uses the SAME action-kind candidate rules as the
     * risk assessment (long_press resolves long-clickable children first).
     */
    private fun pointMatchesApproved(
        x: Float,
        y: Float,
        approvedTargets: List<ElementTargetSpec>,
        kind: PointActionKind = PointActionKind.TAP,
    ): Boolean {
        if (approvedTargets.isEmpty()) return false
        val (targets, size) = livePointTargets() ?: return false
        return ApprovedTargetPolicy.pointMatchesApproved(
            x, y, size.first, size.second, targets, approvedTargets, kind,
        )
    }

    private fun pointIsUnidentified(
        x: Float,
        y: Float,
        kind: PointActionKind = PointActionKind.TAP,
    ): Boolean {
        val intent = livePointIntent(x, y, kind) ?: return false
        return intent.target == null
    }

    /**
     * Execution-side point constraint for Workflow coordinate/OCR fallbacks (B2/H7). Legacy
     * Agent/Live coordinate taps pass null and keep their unconstrained semantics; Workflow passes
     * either the exact approved point target or requires the point to stay unidentified.
     */
    private fun checkPointConstraint(
        x: Float,
        y: Float,
        approvedTargets: List<ElementTargetSpec>?,
        requireUnidentifiedPoint: Boolean,
        kind: PointActionKind = PointActionKind.TAP,
    ): ActionResult? {
        if (requireUnidentifiedPoint) {
            return if (pointIsUnidentified(x, y, kind)) null else ActionResult.Failure(
                "snapshot_stale：坐标落点出现未评估控件或无法确认，未执行动作", stale = true,
            )
        }
        if (approvedTargets == null) return null
        if (approvedTargets.isEmpty()) {
            return ActionResult.Failure("snapshot_stale：未找到经评估的批准对象，未执行动作", stale = true)
        }
        if (!pointMatchesApproved(x, y, approvedTargets, kind)) {
            return ActionResult.Failure("snapshot_stale：坐标落点控件与批准对象不一致，未执行动作", stale = true)
        }
        return null
    }

    private fun clickableAncestorRect(node: AccessibilityNodeInfo): Rect? {
        var cur = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (cur != null && depth < 4) {
            val current = cur
            if (runCatching { current.isClickable }.getOrDefault(false)) {
                val rect = Rect().also { runCatching { current.getBoundsInScreen(it) } }
                if (rect.width() > 0 && rect.height() > 0) return rect
            }
            cur = runCatching { current.parent }.getOrNull()
            depth++
        }
        return null
    }

    open suspend fun performTapAt(
        x: Float,
        y: Float,
        guard: ActionDispatchGuard? = null,
        approvedTargets: List<ElementTargetSpec>? = null,
        requireUnidentifiedPoint: Boolean = false,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        selfUiSecretPointDenied(x, y, PointActionKind.TAP)?.let { return@withContext it }
        secureGestureDenied(secureState)?.let { return@withContext it }
        checkPointConstraint(
            x, y, approvedTargets, requireUnidentifiedPoint, PointActionKind.TAP,
        )?.let { return@withContext it }
        // B-03: the same point constraint is re-evaluated after overlay settle right before dispatch.
        val pointGuard = guard?.withPointConstraint(
            if (requireUnidentifiedPoint || approvedTargets != null) {
                PointDispatchConstraint(x, y, approvedTargets, requireUnidentifiedPoint, PointActionKind.TAP)
            } else {
                null
            },
        )
        val tap = dispatchTapGuarded(x, y, pointGuard)
        when (tap) {
            is ActionResult.Success -> ActionResult.Success("已点击坐标 (${x.toInt()},${y.toInt()})", dispatched = tap.dispatched)
            else -> tap
        }
    }

    open suspend fun performLongPress(
        selector: Selector,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
        gestureApproved: Boolean = false,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        if (approvedTargets.isEmpty()) {
            return@withContext ActionResult.Failure(
                "snapshot_stale：未找到经风险评估的批准目标，未执行动作", stale = true,
            )
        }
        val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
        val node = when (val lookup = resolveSelectorNode(root, selector)) {
            is NodeLookup.Found -> lookup.node
            NodeLookup.NotFound -> return@withContext if (approvedTargets.isNotEmpty()) {
                ActionResult.Failure("snapshot_stale：批准的目标元素不存在或已变化，未执行动作", stale = true)
            } else {
                ActionResult.Failure("目标元素不存在或已消失", notFound = true)
            }
            NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                "snapshot_stale：目标元素无法唯一确定，未执行动作", stale = true,
            )
            NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
            )
        }
        selfUiSecretNodeDenied(node, selector.text ?: selector.contentDescription)?.let { return@withContext it }
        val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
        if (rect.width() <= 0 || rect.height() <= 0) {
            return@withContext ActionResult.Failure("目标元素没有可长按区域", stale = true)
        }
        if (ApprovedTargetPolicy.approvedActionableIndices(
                nodeChain(node).specs, approvedTargets, longPress = true,
            ).isEmpty()
        ) {
            return@withContext ActionResult.Failure(
                "snapshot_stale：目标控件与批准对象不一致，未执行动作", stale = true,
            )
        }
        nodeThenGesture(
            secureState = secureState,
            nodeAvailable = true,
            nodeAction = { longClickNodeOrAncestor(node, approvedTargets).also { if (it) notifyDispatched(guard, AUTOMATION_LONG_CLICK_EVENTS) } },
            nodeSuccessMessage = "已长按 ${selector.display}",
            gestureSuccessMessage = "已长按 ${selector.display}",
            gestureAction = {
                    if (!gestureApproved ||
                        !pointMatchesApproved(
                            rect.exactCenterX(), rect.exactCenterY(), approvedTargets, PointActionKind.LONG_PRESS,
                        )
                    ) {
                        ActionResult.Failure("snapshot_stale：坐标落点控件与批准对象不一致，未执行动作", stale = true)
                    } else {
                        val pointGuard = guard?.withPointConstraint(
                            PointDispatchConstraint(
                                rect.exactCenterX(), rect.exactCenterY(), approvedTargets, false, PointActionKind.LONG_PRESS,
                            ),
                        )
                        dispatchLongPressGuarded(rect.exactCenterX(), rect.exactCenterY(), pointGuard)
                    }
            },
        )
    }

    /**
     * Snapshot-element long press: prefers ACTION_LONG_CLICK on the resolved node/ancestor; a
     * coordinate gesture fallback is only allowed when [allowCoordinateFallback] is true (never on
     * FLAG_SECURE pages, H6).
     */
    open suspend fun performLongPress(
        element: ScreenElement,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        preferGesture: Boolean = false,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
        gestureApproved: Boolean = false,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        if (approvedTargets.isEmpty()) {
            return@withContext ActionResult.Failure(
                "snapshot_stale：未找到经风险评估的批准目标，未执行动作", stale = true,
            )
        }
        val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
        val node = when (val lookup = resolveNodeForElement(root, element)) {
            is NodeLookup.Found -> lookup.node
            NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                "snapshot_stale：目标元素不存在或已变化，未执行动作", stale = true,
            )
            NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                "snapshot_stale：目标元素无法唯一确定，未执行动作", stale = true,
            )
            NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
            )
        }
        selfUiSecretNodeDenied(node, element.readableName)?.let { return@withContext it }
        val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
        val bounds = rect.takeIf { it.width() > 0 && it.height() > 0 }
        val center = bounds?.let { it.exactCenterX() to it.exactCenterY() }
            ?: element.bounds?.takeIf { it.width() > 0 && it.height() > 0 }?.let { it.exactCenterX() to it.exactCenterY() }
        if (!preferGesture) {
            checkDispatchGuard(guard)?.let { return@withContext it }
            if (ApprovedTargetPolicy.approvedActionableIndices(
                    nodeChain(node).specs, approvedTargets, longPress = true,
                ).isEmpty()
            ) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：目标控件与批准对象不一致，未执行动作", stale = true,
                )
            }
            if (longClickNodeOrAncestor(node, approvedTargets)) {
                notifyDispatched(guard, AUTOMATION_LONG_CLICK_EVENTS)
                return@withContext ActionResult.Success("已长按 ${element.readableName}", dispatched = true)
            }
        }
        if (center == null) return@withContext ActionResult.Failure("snapshot_stale：目标元素没有可长按区域", stale = true)
        nodeThenGesture(
            secureState = secureState,
            nodeAvailable = true,
            nodeAction = { false },
            nodeSuccessMessage = "已长按 ${element.readableName}",
            gestureSuccessMessage = "已长按 ${element.readableName}",
            gestureAction = {
                    if (!gestureApproved ||
                        !pointMatchesApproved(
                            center.first, center.second, approvedTargets, PointActionKind.LONG_PRESS,
                        )
                    ) {
                        ActionResult.Failure("snapshot_stale：坐标落点控件与批准对象不一致，未执行动作", stale = true)
                    } else {
                        val pointGuard = guard?.withPointConstraint(
                            PointDispatchConstraint(
                                center.first, center.second, approvedTargets, false, PointActionKind.LONG_PRESS,
                            ),
                        )
                        dispatchLongPressGuarded(center.first, center.second, pointGuard)
                    }
            },
        )
    }

    private fun longClickNodeOrAncestor(
        node: AccessibilityNodeInfo,
        approvedTargets: List<ElementTargetSpec> = emptyList(),
    ): Boolean {
        if (approvedTargets.isEmpty()) return false
        val chain = nodeChain(node)
        val indices = ApprovedTargetPolicy.approvedActionableIndices(chain.specs, approvedTargets, longPress = true)
        for (index in indices) {
            if (runCatching { chain.nodes[index].performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    open suspend fun performLongPressAt(
        x: Float,
        y: Float,
        guard: ActionDispatchGuard? = null,
        approvedTargets: List<ElementTargetSpec>? = null,
        requireUnidentifiedPoint: Boolean = false,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        selfUiSecretPointDenied(x, y, PointActionKind.LONG_PRESS)?.let { return@withContext it }
        secureGestureDenied(secureState)?.let { return@withContext it }
        checkPointConstraint(
            x, y, approvedTargets, requireUnidentifiedPoint, PointActionKind.LONG_PRESS,
        )?.let { return@withContext it }
        val pointGuard = guard?.withPointConstraint(
            if (requireUnidentifiedPoint || approvedTargets != null) {
                PointDispatchConstraint(x, y, approvedTargets, requireUnidentifiedPoint, PointActionKind.LONG_PRESS)
            } else {
                null
            },
        )
        val press = dispatchLongPressGuarded(x, y, pointGuard)
        if (press is ActionResult.Success) ActionResult.Success("已长按坐标 (${x.toInt()},${y.toInt()})", dispatched = press.dispatched) else press
    }

    open suspend fun performSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        /** B3: repair swipe must keep the exact evaluated touched-control set at dispatch. */
        expectedSwipeTargets: List<SwipeTargetIdentity>? = null,
        requireUnidentifiedPath: Boolean = false,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        secureGestureDenied(secureState)?.let { return@withContext it }
        if (expectedSwipeTargets != null || requireUnidentifiedPath) {
            val live = liveSwipeTargets(x1, y1, x2, y2)
                ?: return@withContext ActionResult.Failure(
                    "snapshot_stale：无法完整枚举滑动路径控件，未执行动作", stale = true,
                )
            val ok = if (requireUnidentifiedPath) {
                live.isEmpty()
            } else {
                SwipePathPolicy.matches(expectedSwipeTargets.orEmpty(), live)
            }
            if (!ok) {
                return@withContext ActionResult.Failure(
                    "snapshot_stale：滑动路径触达控件与批准评估不一致，未执行动作", stale = true,
                )
            }
        }
        // B-03: re-check the touched-target set after overlay settle right before dispatchGesture.
        val swipeGuard = guard?.withSwipeConstraint(
            if (expectedSwipeTargets != null || requireUnidentifiedPath) {
                SwipePathConstraint(x1, y1, x2, y2, expectedSwipeTargets, requireUnidentifiedPath)
            } else {
                null
            },
        )
        val swipe = dispatchSwipeGuarded(x1, y1, x2, y2, durationMs, swipeGuard)
        if (swipe is ActionResult.Success) ActionResult.Success("已滑动", dispatched = swipe.dispatched) else swipe
    }

    /** Resolves touches along a swipe path over the SAME full-range live scan used by risk eval. */
    private fun liveSwipeTargets(x1: Float, y1: Float, x2: Float, y2: Float): List<RiskTarget>? {
        val root = rootInActiveWindow ?: return null
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        if (!collectNodes(root, nodes, 0)) return null
        val targets = nodes.mapIndexedNotNull { index, node ->
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return@mapIndexedNotNull null
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect.width() <= 0 || rect.height() <= 0) return@mapIndexedNotNull null
            val spec = specOfLiveNode(node)
            RiskTarget(
                id = index,
                // Same joined risk label as ScreenElement.riskLabel used by the evaluator.
                label = RiskTextPolicy.join(spec.text, spec.description, spec.hint, spec.labelHint),
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                checkable = spec.checkable == true,
                source = "tree",
                clickable = spec.clickable == true,
                longClickable = spec.longClickable == true,
                semanticLabel = specSemanticLabel(spec),
            )
        }
        val (width, height) = screenSize()
        if (width <= 0 || height <= 0) return null
        return ActionRiskPolicy.resolveSwipeTargets(
            targets = targets,
            x1 = x1.toDouble() / width * 1000.0,
            y1 = y1.toDouble() / height * 1000.0,
            x2 = x2.toDouble() / width * 1000.0,
            y2 = y2.toDouble() / height * 1000.0,
            screenWidth = width,
            screenHeight = height,
        )
    }

    /** H1 final protection: coordinate gestures require a positively proven ALLOWED screen state. */
    private fun secureGestureDenied(secureState: SecureScreenState): ActionResult? = when (secureState) {
        SecureScreenState.ALLOWED -> null
        SecureScreenState.SECURE_BLOCKED -> ActionResult.Failure("FLAG_SECURE 页面禁止坐标手势，未执行动作")
        SecureScreenState.UNPROBED -> ActionResult.Failure("尚未确认页面是否禁止截屏，禁止坐标手势，未执行动作")
    }

    /**
     * Scrolls the page or a specific element. When [element] is provided it is resolved strictly and
     * its node action is the only path allowed on FLAG_SECURE pages ([allowCoordinateFallback]=false);
     * a failed/missing node action must never degrade to a coordinate swipe there (H6).
     */
    open suspend fun performScroll(
        direction: String,
        selector: Selector? = null,
        element: ScreenElement? = null,
        guard: ActionDispatchGuard? = null,
        secureState: SecureScreenState = SecureScreenState.ALLOWED,
        /** B3: coordinate fallback must still match the evaluated touched-control path. */
        expectedSwipeTargets: List<SwipeTargetIdentity>? = null,
        requireUnidentifiedPath: Boolean = false,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            guardForeground()?.let { return@withContext it }
            checkDispatchGuard(guard)?.let { return@withContext it }
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val targeted = element != null || (selector != null && !selector.isEmpty)
            val target: AccessibilityNodeInfo? = if (element != null) {
                when (val lookup = resolveNodeForElement(root, element)) {
                    is NodeLookup.Found -> lookup.node
                    NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                        "snapshot_stale：目标滚动元素不存在或已变化，未执行动作", stale = true,
                    )
                    NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                        "snapshot_stale：目标滚动元素无法唯一确定，未执行动作", stale = true,
                    )
                    NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                        "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
                    )
                }
            } else {
                if (selector != null && !selector.isEmpty) {
                    when (val lookup = resolveSelectorNode(root, selector)) {
                        is NodeLookup.Found -> lookup.node
                        NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                            "snapshot_stale：目标滚动元素不存在或已消失，未执行动作", stale = true,
                        )
                        NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                            "snapshot_stale：目标滚动元素无法唯一确定，未执行动作", stale = true,
                        )
                        NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                            "snapshot_stale：无法完整枚举界面节点，未执行动作", stale = true,
                        )
                    }
                } else {
                    // H13: never guess the first scrollable list. Only a unique visible scrollable
                    // container may receive the node action; otherwise fall through to the shared
                    // coordinate gesture (evaluated with the exact same trajectory/duration).
                    findUniqueScrollable(root)
                }
            }
            val action = if (direction == "up" || direction == "back") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            var nodePerformed = false
            if (target != null) {
                checkDispatchGuard(guard)?.let { return@withContext it }
                nodePerformed = runCatching { target.performAction(action) }.getOrDefault(false)
                if (nodePerformed) {
                    notifyDispatched(guard, AUTOMATION_SCROLL_EVENTS)
                    return@withContext ActionResult.Success("已滚动 $direction", dispatched = true)
                }
            }
            if (!ScrollExecutionPolicy.allowsScreenGestureFallback(targeted)) {
                // H13/高危5: targeted scroll must not degrade to a screen-center/full-screen gesture
                // (which could scroll a different list than the assessed/stored container).
                return@withContext ActionResult.Failure(
                    "snapshot_stale：目标滚动容器无法滚动，未执行全屏手势，请重新观察",
                    stale = true,
                )
            }
            val metrics = screenSize()
            val gesture = ScrollGesturePolicy.gesture(direction)
            val x = (gesture.x1Norm / 1000.0 * metrics.first).toFloat()
            val y1 = (gesture.y1Norm / 1000.0 * metrics.second).toFloat()
            val y2 = (gesture.y2Norm / 1000.0 * metrics.second).toFloat()
            if (expectedSwipeTargets != null || requireUnidentifiedPath) {
                val live = liveSwipeTargets(x, y1, x, y2)
                    ?: return@withContext ActionResult.Failure(
                        "snapshot_stale：无法完整枚举滚动路径控件，未执行动作", stale = true,
                    )
                val ok = if (requireUnidentifiedPath) {
                    live.isEmpty()
                } else {
                    SwipePathPolicy.matches(expectedSwipeTargets.orEmpty(), live)
                }
                if (!ok) {
                    return@withContext ActionResult.Failure(
                        "snapshot_stale：滚动路径触达控件与批准评估不一致，未执行动作", stale = true,
                    )
                }
            }
            val scrollGuard = guard?.withSwipeConstraint(
                if (expectedSwipeTargets != null || requireUnidentifiedPath) {
                    SwipePathConstraint(x, y1, x, y2, expectedSwipeTargets, requireUnidentifiedPath)
                } else {
                    null
                },
            )
            nodeThenGesture(
                secureState = secureState,
                nodeAvailable = target != null,
                nodeAction = { false },
                nodeSuccessMessage = "已滚动 $direction",
                gestureSuccessMessage = "已滚动 $direction",
                gestureAction = {
                    dispatchSwipeGuarded(x, y1, x, y2, gesture.durationMs, scrollGuard)
                },
            )
        }

    /** Unique visible scrollable container; multiple/none are never guessed (returns null). */
    private fun findUniqueScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        if (!collectNodes(root, nodes, 0)) return null
        val scrollables = nodes.filter {
            runCatching { it.isScrollable && it.isVisibleToUser }.getOrDefault(false)
        }
        val index = ScrollExecutionPolicy.uniqueScrollableIndex(scrollables.size) ?: return null
        return scrollables[index]
    }

    /** Runs a node-level action first and only falls back to a gesture when the tri-state policy allows it. */
    private suspend fun nodeThenGesture(
        secureState: SecureScreenState,
        nodeAvailable: Boolean,
        nodeAction: () -> Boolean,
        nodeSuccessMessage: String,
        gestureSuccessMessage: String?,
        gestureAction: suspend () -> ActionResult,
    ): ActionResult {
        var gestureActionResult: ActionResult? = null
        val executor = dev.droidcue.app.execution.ElementGestureExecutor(
            nodeAction = nodeAction,
            gestureAction = {
                val result = gestureAction()
                gestureActionResult = result
                when (result) {
                    is ActionResult.Success -> GestureDispatchState.COMPLETED
                    is ActionResult.Failure -> result.gestureState
                        ?: if (result.uncertain) GestureDispatchState.UNKNOWN else GestureDispatchState.NOT_ACCEPTED
                    else -> GestureDispatchState.UNKNOWN
                }
            },
        )
        return when (val outcome = executor.execute(secureState, nodeAvailable)) {
            ElementGestureExecutor.Result.NodeCompleted -> ActionResult.Success(nodeSuccessMessage, dispatched = true)
            is ElementGestureExecutor.Result.GestureAttempted -> {
                when (val result = gestureActionResult) {
                    is ActionResult.Success ->
                        if (gestureSuccessMessage != null) {
                            ActionResult.Success(gestureSuccessMessage, dispatched = result.dispatched)
                        } else {
                            result
                        }
                    null -> ActionResult.Failure("手势未执行")
                    else -> result
                }
            }
            is ElementGestureExecutor.Result.Failed -> ActionResult.Failure(outcome.message)
        }
    }

    private fun isHomeLauncherPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return runCatching {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName == pkg
        }.getOrDefault(false)
    }

    private fun insideWebView(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 15) {
            if ((cur.className?.toString() ?: "").contains("WebView", ignoreCase = true)) return true
            cur = runCatching { cur?.parent }.getOrNull()
            depth++
        }
        return false
    }

    private fun clipboardText(clip: ClipData?): String? =
        clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.let { item ->
            item.text?.toString() ?: item.htmlText
        }

    /** Android ClipboardManager adapter for the pure [ClipboardTransaction] (H15/B4). */
    private inner class AndroidClipboardPort(private val clip: ClipboardManager) : ClipboardPort {
        override fun current(): ClipboardSnapshot? {
            // H13: unreadable clipboard (exception) is distinct from an empty clipboard.
            val current = try {
                clip.primaryClip
            } catch (_: Throwable) {
                return null
            }
            if (current == null) return ClipboardSnapshot(false, null, null, false, 0L, null)
            val desc = runCatching { clip.primaryClipDescription }.getOrNull() ?: current.description
            val present = current.itemCount > 0
            val isText = desc != null && (
                desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                    desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) ||
                    (0 until desc.mimeTypeCount).any { desc.getMimeType(it).startsWith("text/") }
                ) || (desc == null && clipboardText(current) != null)
            val label = current.description?.label?.toString() ?: desc?.label?.toString()
            val timestamp = runCatching { desc?.timestamp ?: 0L }.getOrDefault(0L)
            return ClipboardSnapshot(
                present = present,
                label = label,
                text = if (isText) clipboardText(current) else null,
                isText = isText,
                timestamp = timestamp,
                payload = current,
            )
        }

        override fun setText(label: String, text: String): Boolean =
            runCatching { clip.setPrimaryClip(ClipData.newPlainText(label, text)) }.isSuccess

        override fun clear() {
            runCatching { clip.clearPrimaryClip() }
        }

        override fun restore(snapshot: ClipboardSnapshot): Boolean {
            val payload = snapshot.payload as? ClipData ?: return false
            return runCatching { clip.setPrimaryClip(payload); true }.getOrDefault(false)
        }
    }

    private sealed class TargetRead {
        data class Ok(val text: String) : TargetRead()
        data class Failed(val result: ActionResult) : TargetRead()
    }

    /** H14: distinguishes refresh failure / read exception from a legitimate empty string. */
    private fun readTargetText(node: AccessibilityNodeInfo): TargetRead {
        val refreshed = runCatching { node.refresh() }.getOrDefault(false)
        if (!refreshed) return TargetRead.Failed(ActionResult.Failure("输入框已失效，无法读取内容", stale = true))
        val text = runCatching { node.text?.toString().orEmpty() }.getOrElse {
            return TargetRead.Failed(ActionResult.Failure("无法读取目标输入框内容", stale = true))
        }
        return TargetRead.Ok(text)
    }

    private sealed class CutOutcome {
        data class Done(val cutText: String, val cutPerformed: Boolean = true) : CutOutcome()
        data class Failed(val result: ActionResult) : CutOutcome()
    }

    private fun inputIdentitySpec(full: ElementTargetSpec): ElementTargetSpec =
        InputActionPolicy.inputIdentitySpec(full)

    /**
     * Re-resolves the exact approved input target after every suspension and validates guard,
     * editability and password status. Never falls back to any focused/first editable node.
     */
    private fun resolveInputNode(
        spec: ElementTargetSpec,
        guard: ActionDispatchGuard?,
        errorAction: String,
        phase: DispatchPhase = DispatchPhase.PRE_DISPATCH,
        allowBoundsChange: Boolean = phase != DispatchPhase.PRE_DISPATCH,
    ): Pair<AccessibilityNodeInfo?, ActionResult?> {
        checkDispatchGuard(guard, phase)?.let { return null to it }
        val root = rootInActiveWindow ?: return null to ActionResult.Failure("当前没有可操作窗口")
        val node = when (val lookup = resolveWithSpec(root, spec, allowBoundsChange)) {
            is NodeLookup.Found -> lookup.node
            NodeLookup.NotFound -> return null to ActionResult.Failure(
                "snapshot_stale：输入框不存在或已变化，未执行$errorAction", stale = true,
            )
            NodeLookup.Ambiguous -> return null to ActionResult.Failure(
                "snapshot_stale：输入框无法唯一确定，未执行$errorAction", stale = true,
            )
            NodeLookup.Incomplete -> return null to ActionResult.Failure(
                "snapshot_stale：无法完整枚举界面节点，未执行$errorAction", stale = true,
            )
        }
        if (!runCatching { node.refresh() }.getOrDefault(false)) {
            return null to ActionResult.Failure("snapshot_stale：输入框已失效，未执行$errorAction", stale = true)
        }
        if (runCatching { node.isPassword }.getOrDefault(false)) {
            return null to ActionResult.Blocked("", "password_field", "密码输入框不允许自动$errorAction")
        }
        if (!runCatching { node.isEditable }.getOrDefault(false)) {
            return null to ActionResult.Failure("目标元素不是可编辑输入框，未执行$errorAction", stale = true)
        }
        return node to null
    }

    private suspend fun awaitTargetText(
        spec: ElementTargetSpec,
        guard: ActionDispatchGuard?,
        errorAction: String,
        delayMs: Long,
        phase: DispatchPhase = DispatchPhase.PRE_DISPATCH,
        allowBoundsChange: Boolean = phase != DispatchPhase.PRE_DISPATCH,
    ): TargetRead {
        // H-06: readback delay is clipped by the absolute remaining budget.
        if (delayMs > 0 && !boundedDelay(guard, delayMs)) {
            return TargetRead.Failed(ActionResult.Failure("任务剩余时间不足，输入回读等待已终止", cancelled = true))
        }
        val (node, err) = resolveInputNode(spec, guard, errorAction, phase, allowBoundsChange)
        if (node == null) return TargetRead.Failed(err ?: ActionResult.Failure("输入框不存在或已变化", stale = true))
        return readTargetText(node)
    }

    /**
     * Selects all text in the exact target WebView editable and cuts it. Selection failure, target
     * drift or a guard denial forbids ACTION_CUT; the actual cut content is recorded in [clipboard]
     * so the original clipboard can be restored safely afterwards.
     */
    private suspend fun cutAllWebEditable(
        spec: ElementTargetSpec,
        expectedWeb: Boolean,
        guard: ActionDispatchGuard?,
        clipboard: ClipboardTransaction?,
        initialPhase: DispatchPhase = DispatchPhase.PRE_DISPATCH,
    ): CutOutcome {
        val (initial, initialErr) = resolveInputNode(spec, guard, "剪切", initialPhase)
        if (initial == null) return CutOutcome.Failed(initialErr!!)
        if (insideWebView(initial) != expectedWeb) {
            return CutOutcome.Failed(ActionResult.Failure("snapshot_stale：输入控件类型已变化，未执行剪切", stale = true))
        }
        val beforeRead = readTargetText(initial)
        if (beforeRead is TargetRead.Failed) return CutOutcome.Failed(beforeRead.result)
        val before = (beforeRead as TargetRead.Ok).text
        if (before.isBlank()) return CutOutcome.Done("", cutPerformed = false)
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, before.length)
        }
        checkDispatchGuard(guard, initialPhase)?.let { return CutOutcome.Failed(it) }
        val (selTarget, selErr) = resolveInputNode(spec, guard, "剪切", initialPhase)
        if (selTarget == null) return CutOutcome.Failed(selErr!!)
        if (insideWebView(selTarget) != expectedWeb) {
            return CutOutcome.Failed(ActionResult.Failure("snapshot_stale：输入控件类型已变化，未执行剪切", stale = true))
        }
        val selOk = runCatching { selTarget.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel) }.getOrDefault(false)
        if (!selOk) return CutOutcome.Failed(ActionResult.Failure("选择文本失败，未剪切"))
        // Selection is an accepted side effect: the following cut is a NEW side effect that must
        // re-verify window/package/safety, page context and the input target (B3).
        val cutPhase = DispatchPhase.POST_DISPATCH
        if (!boundedDelay(guard, 150)) {
            return CutOutcome.Failed(ActionResult.Failure("任务剩余时间不足，剪切等待已终止", cancelled = true))
        }
        checkDispatchGuard(guard, cutPhase)?.let { return CutOutcome.Failed(it) }
        val (cutTarget, cutErr) = resolveInputNode(spec, guard, "剪切", cutPhase, allowBoundsChange = true)
        if (cutTarget == null) return CutOutcome.Failed(cutErr!!)
        if (insideWebView(cutTarget) != expectedWeb) {
            return CutOutcome.Failed(ActionResult.Failure("snapshot_stale：输入控件类型已变化，未执行剪切", stale = true))
        }
        val currentRead = readTargetText(cutTarget)
        if (currentRead is TargetRead.Failed) return CutOutcome.Failed(currentRead.result)
        val current = (currentRead as TargetRead.Ok).text
        if (current != before) {
            return CutOutcome.Failed(ActionResult.Failure("snapshot_stale：目标输入框内容在选择后已变化，未剪切", stale = true))
        }
        if (!InputActionPolicy.canPerformCut(
                guardAllowed = true,
                selectionSucceeded = selOk,
                targetUniquelyResolved = true,
                targetEditable = runCatching { cutTarget.isEditable }.getOrDefault(false),
                targetPassword = runCatching { cutTarget.isPassword }.getOrDefault(false),
            )
        ) {
            return CutOutcome.Failed(ActionResult.Failure("目标输入框不可剪切或已变化，未剪切", stale = true))
        }
        // H13: capture the pre-cut clipboard immediately before ACTION_CUT, then verify the
        // expected cut text and an actual clip change before attributing the cut to this transaction.
        val beforeCut = clipboard?.snapshotBeforeCut()
        val cutOk = runCatching { cutTarget.performAction(AccessibilityNodeInfo.ACTION_CUT) }.getOrDefault(false)
        if (!cutOk) return CutOutcome.Failed(ActionResult.Failure("剪切文本失败"))
        notifyDispatched(guard, AUTOMATION_TEXT_EVENTS)
        val recorded = clipboard?.recordCut(before, beforeCut) == true
        boundedDelay(guard, 200)
        return CutOutcome.Done(if (recorded) before else "")
    }

    /**
     * Inputs [text] into the exact approved target only. WebView editables use clipboard paste
     * (dispatching real input events) and verify readback on the same target; native editables use
     * ACTION_SET_TEXT. Every wait/click/paste re-resolves the target and re-checks the dispatch
     * guard (cancellation, foreground, lock, sensitive scan). The original clipboard is restored
     * in `finally` unless the user changed it.
     */
    private suspend fun typeTextIntoNode(
        initialNode: AccessibilityNodeInfo,
        identitySpec: ElementTargetSpec,
        text: String,
        guard: ActionDispatchGuard?,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        checkDispatchGuard(guard)?.let { return@withContext it }
        if (text.isBlank()) {
            return@withContext ActionResult.Failure("输入文本不能为空或空白；清空输入框请使用 clear_text")
        }
        if (runCatching { initialNode.isPassword }.getOrDefault(false)) {
            return@withContext ActionResult.Blocked("", "password_field", "密码输入框不允许自动输入")
        }
        if (!runCatching { initialNode.isEditable }.getOrDefault(false)) {
            return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行输入")
        }
        val approvedPackage = identitySpec.packageName
        val initialPackage = runCatching { initialNode.packageName?.toString().orEmpty() }.getOrDefault("")
        if (approvedPackage.isNotBlank() && initialPackage.isNotBlank() && initialPackage != approvedPackage) {
            return@withContext ActionResult.Failure("snapshot_stale：输入框包名已变化，未执行输入", stale = true)
        }
        val web = insideWebView(initialNode)
        var dispatched = false
        // Side-effecting follow-up dispatch (focus/paste/cut/set_text): strict PRE before the first
        // side effect, then POST_DISPATCH (window/safety + page-context + target re-resolution).
        fun sidePhase(): DispatchPhase =
            if (dispatched) DispatchPhase.POST_DISPATCH else DispatchPhase.PRE_DISPATCH
        // Read-only verification/readback: never authorizes a side effect (H1/B3).
        fun verifyPhase(): DispatchPhase =
            if (dispatched) DispatchPhase.POST_VERIFY else DispatchPhase.PRE_DISPATCH
        fun markDispatched(accepted: Boolean) {
            if (accepted) {
                dispatched = true
                notifyDispatched(guard)
            }
        }
        fun fail(result: ActionResult): ActionResult =
            DispatchOutcomePolicy.withDispatchFact(result, dispatched)
        fun resolveTarget(errorAction: String, forSideEffect: Boolean): Pair<AccessibilityNodeInfo?, ActionResult?> {
            val phase = if (forSideEffect) sidePhase() else verifyPhase()
            val (node, err) = resolveInputNode(identitySpec, guard, errorAction, phase, allowBoundsChange = dispatched)
            if (node == null) return null to err
            if (insideWebView(node) != web) {
                return null to ActionResult.Failure("snapshot_stale：输入控件类型已变化，未执行$errorAction", stale = true)
            }
            return node to null
        }
        fun ensureFocused(errorAction: String): ActionResult? {
            val (current, err) = resolveTarget(errorAction, forSideEffect = false)
            if (current == null) return err
            if (runCatching { current.isFocused }.getOrDefault(false)) return null
            checkDispatchGuard(guard, sidePhase())?.let { return it }
            val (clickTarget, clickErr) = resolveTarget(errorAction, forSideEffect = true)
            if (clickTarget == null) return clickErr
            val clicked = runCatching { clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            markDispatched(clicked)
            // ACTION_CLICK does not suspend; the caller verifies focus after the delay below.
            return null
        }
        val clip = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val tx = ClipboardTransaction(clip?.let { AndroidClipboardPort(it) })
        val safePaste = SafePasteCoordinator(tx)
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        try {
            if (web) {
                if (!runCatching { initialNode.isFocused }.getOrDefault(false)) {
                    ensureFocused("输入")?.let { return@withContext fail(it) }
                    if (!boundedDelay(guard, 250)) {
                        return@withContext fail(ActionResult.Failure("任务剩余时间不足，输入等待已终止", cancelled = true))
                    }
                    checkDispatchGuard(guard, verifyPhase())?.let { return@withContext fail(it) }
                    val (focusedNode, focusErr) = resolveTarget("输入", forSideEffect = false)
                    if (focusedNode == null) return@withContext fail(focusErr!!)
                    if (!runCatching { focusedNode.isFocused }.getOrDefault(false)) {
                        checkDispatchGuard(guard, sidePhase())?.let { return@withContext fail(it) }
                        val (focusTarget, focusErr2) = resolveTarget("输入", forSideEffect = true)
                        if (focusTarget == null) return@withContext fail(focusErr2!!)
                        val focusAccepted = runCatching {
                            focusTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        }.getOrDefault(false)
                        markDispatched(focusAccepted)
                        if (!boundedDelay(guard, 150)) {
                            return@withContext fail(ActionResult.Failure("任务剩余时间不足，输入等待已终止", cancelled = true))
                        }
                        checkDispatchGuard(guard, verifyPhase())?.let { return@withContext fail(it) }
                        val (afterFocus, err3) = resolveTarget("输入", forSideEffect = false)
                        if (afterFocus == null) return@withContext fail(err3!!)
                        if (!runCatching { afterFocus.isFocused }.getOrDefault(false)) {
                            return@withContext ActionResult.Failure(
                                "输入框未获得焦点，未执行输入", stale = true, dispatched = dispatched,
                            )
                        }
                    }
                }
                val beforeRead = awaitTargetText(identitySpec, guard, "输入", 0, verifyPhase())
                if (beforeRead is TargetRead.Failed) return@withContext fail(beforeRead.result)
                val before = (beforeRead as TargetRead.Ok).text
                var pasteFailure: ActionResult? = null
                fun pasteOnce(): Boolean {
                    checkDispatchGuard(guard, sidePhase())?.let { pasteFailure = fail(it); return false }
                    val (focusTarget, focusErr) = resolveTarget("输入", forSideEffect = true)
                    if (focusTarget == null) {
                        pasteFailure = fail(focusErr ?: ActionResult.Failure("输入框已变化，未粘贴", stale = true))
                        return false
                    }
                    val focused = runCatching { focusTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }.getOrDefault(false)
                    markDispatched(focused)
                    var ready: AccessibilityNodeInfo? = null
                    val pasted = safePaste.paste(
                        labelBase = "paste",
                        text = text,
                        targetReady = {
                            // All target/guard checks complete BEFORE the final clipboard ownership
                            // verification + ACTION_PASTE (B4).
                            checkDispatchGuard(guard, sidePhase())?.let { pasteFailure = fail(it); return@paste false }
                            val (node, err) = resolveTarget("输入", forSideEffect = true)
                            if (node == null) {
                                pasteFailure = fail(err ?: ActionResult.Failure("输入框已变化，未粘贴", stale = true))
                                false
                            } else {
                                ready = node
                                true
                            }
                        },
                        paste = {
                            val target = ready ?: return@paste false
                            // Runs immediately after SafePasteCoordinator's final ownership check.
                            val ok = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
                            markDispatched(ok)
                            ok
                        },
                    )
                    if (!pasted && pasteFailure == null) {
                        pasteFailure = ActionResult.Failure(
                            "剪贴板写入失败或归属无法确认，未执行粘贴",
                            dispatched = dispatched,
                        )
                    }
                    return pasted
                }
                var pasted = pasteOnce()
                if (!pasted && pasteFailure?.let { it is ActionResult.Blocked || (it is ActionResult.Failure && (it.cancelled || it.stale)) } == true) {
                    return@withContext fail(pasteFailure!!)
                }
                var afterRead = awaitTargetText(identitySpec, guard, "输入", 350, verifyPhase())
                if (afterRead is TargetRead.Failed) return@withContext fail(afterRead.result)
                var after = (afterRead as TargetRead.Ok).text
                if (pasted && !InputActionPolicy.inputTextEquals(after, text) && after.contains(text) && before.isNotBlank()) {
                    // Paste appended to existing content; cut everything and paste again to replace.
                    when (val cut = cutAllWebEditable(identitySpec, web, guard, tx, sidePhase())) {
                        is CutOutcome.Failed -> return@withContext fail(cut.result)
                        is CutOutcome.Done -> {
                            if (cut.cutPerformed) dispatched = true
                            after = ""
                        }
                    }
                    pasted = pasteOnce()
                    if (!pasted && pasteFailure?.let { it is ActionResult.Blocked || (it is ActionResult.Failure && (it.cancelled || it.stale)) } == true) {
                        return@withContext fail(pasteFailure!!)
                    }
                    afterRead = awaitTargetText(identitySpec, guard, "输入", 350, verifyPhase())
                    if (afterRead is TargetRead.Failed) return@withContext fail(afterRead.result)
                    after = (afterRead as TargetRead.Ok).text
                }
                if (InputActionPolicy.inputTextEquals(after, text)) return@withContext ActionResult.Success("已输入文本", dispatched = true)
                // H-02②: no arbitrary substring success branch; non-equal readback proceeds to the
                // structured set-text attempt / postcheck_mismatch failure.
                checkDispatchGuard(guard, sidePhase())?.let { return@withContext fail(it) }
                val (setTarget, setErr) = resolveTarget("输入", forSideEffect = true)
                if (setTarget == null) return@withContext fail(setErr!!)
                val setOk = runCatching { setTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs) }.getOrDefault(false)
                markDispatched(setOk)
                val afterSetRead = awaitTargetText(identitySpec, guard, "输入", 350, verifyPhase())
                if (afterSetRead is TargetRead.Failed) return@withContext fail(afterSetRead.result)
                    val afterSet = (afterSetRead as TargetRead.Ok).text
                if (InputActionPolicy.inputTextEquals(afterSet, text)) return@withContext ActionResult.Success("已输入文本", dispatched = true)
                // M2: WebView accepted a write but the value did not match -> explicit postcheck
                // mismatch (structured flag), never mislabelled as "没有接受输入".
                return@withContext ActionResult.Failure(
                    if (!pasted && !setOk) "文本输入失败：控件不支持 ACTION_SET_TEXT 或粘贴"
                    else "文本输入已派发但回读内容不符合预期（WebView 输入框），未自动重试",
                    dispatched = dispatched,
                    postcheckMismatch = dispatched,
                )
            }
            checkDispatchGuard(guard, sidePhase())?.let { return@withContext fail(it) }
            val (setTarget, setErr) = resolveTarget("输入", forSideEffect = true)
            if (setTarget == null) return@withContext fail(setErr!!)
            val setOk = runCatching { setTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs) }.getOrDefault(false)
            markDispatched(setOk)
            if (setOk) {
                // H1: once ACTION_SET_TEXT was accepted, never fall back to clipboard paste on a
                // readback mismatch/timeout (that duplicates input). Report uncertain instead.
                val read = awaitTargetText(identitySpec, guard, "输入", 150, verifyPhase())
                if (read is TargetRead.Ok && InputActionPolicy.inputTextEquals(read.text, text)) {
                    return@withContext ActionResult.Success("已输入文本", dispatched = true)
                }
                return@withContext if (read is TargetRead.Failed) {
                    fail(read.result)
                } else {
                    ActionResult.Failure(
                        "文本输入已派发但回读内容不符合预期，未自动重试",
                        dispatched = true,
                        postcheckMismatch = true,
                    )
                }
            }
            // Fallback only when ACTION_SET_TEXT was NOT accepted: targeted paste, restoring the clip in finally.
            checkDispatchGuard(guard, sidePhase())?.let { return@withContext fail(it) }
            val (focusTarget, focusErr) = resolveTarget("输入", forSideEffect = true)
            if (focusTarget == null) return@withContext fail(focusErr!!)
            val focused = runCatching { focusTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }.getOrDefault(false)
            markDispatched(focused)
            checkDispatchGuard(guard, sidePhase())?.let { return@withContext fail(it) }
            var ready: AccessibilityNodeInfo? = null
            var pasteFailure: ActionResult? = null
            val pasted = safePaste.paste(
                labelBase = "paste",
                text = text,
                targetReady = {
                    checkDispatchGuard(guard, sidePhase())?.let { pasteFailure = fail(it); return@paste false }
                    val (node, err) = resolveTarget("输入", forSideEffect = true)
                    if (node == null) {
                        pasteFailure = fail(err ?: ActionResult.Failure("输入框已变化，未粘贴", stale = true))
                        false
                    } else {
                        ready = node
                        true
                    }
                },
                paste = {
                    val target = ready ?: return@paste false
                    val ok = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
                    markDispatched(ok)
                    ok
                },
            )
            if (!pasted) {
                return@withContext pasteFailure ?: ActionResult.Failure(
                    "剪贴板写入失败或归属无法确认，未执行粘贴",
                    dispatched = dispatched,
                )
            }
            val read = awaitTargetText(identitySpec, guard, "输入", 200, verifyPhase())
            if (read is TargetRead.Ok && InputActionPolicy.inputTextEquals(read.text, text)) {
                return@withContext ActionResult.Success("已通过粘贴输入文本", dispatched = true)
            }
            return@withContext if (read is TargetRead.Failed) {
                fail(read.result)
            } else {
                ActionResult.Failure(
                    "文本输入已派发但回读内容不符合预期（粘贴），未自动重试",
                    dispatched = dispatched,
                    postcheckMismatch = dispatched,
                )
            }
        } finally {
            tx.restore()
        }
    }

    open suspend fun performTypeText(
        selector: Selector,
        text: String,
        guard: ActionDispatchGuard? = null,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            guardForeground()?.let { return@withContext it }
            checkDispatchGuard(guard)?.let { return@withContext it }
            if (text.isBlank()) {
                return@withContext ActionResult.Failure("输入文本不能为空或空白；清空输入框请使用 clear_text")
            }
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val node = when (val lookup = resolveSelectorNode(root, selector)) {
                is NodeLookup.Found -> lookup.node
                NodeLookup.NotFound -> return@withContext ActionResult.Failure("输入框不存在或已消失", stale = true)
                NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                    "snapshot_stale：输入框无法唯一确定，未执行输入", stale = true,
                )
                NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                    "snapshot_stale：无法完整枚举界面节点，未执行输入", stale = true,
                )
            }
            selfUiSecretNodeDenied(node, selector.text ?: selector.contentDescription)?.let { return@withContext it }
            if (runCatching { node.isPassword }.getOrDefault(false)) {
                return@withContext ActionResult.Blocked("", "password_field", "密码输入框不允许自动输入")
            }
            if (!runCatching { node.isEditable }.getOrDefault(false)) {
                return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行输入")
            }
            val identity = inputIdentitySpec(specOfLiveNode(node))
            typeTextIntoNode(node, identity, text, guard)
        }

    /** Snapshot-element text input with strict unique target resolution and editability validation (B1). */
    open suspend fun performTypeText(
        element: ScreenElement,
        text: String,
        guard: ActionDispatchGuard? = null,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        if (text.isBlank()) {
            return@withContext ActionResult.Failure("输入文本不能为空或空白；清空输入框请使用 clear_text")
        }
        if (!element.editable) return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行输入")
        val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
        val node = when (val lookup = resolveNodeForElement(root, element)) {
            is NodeLookup.Found -> lookup.node
            NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                "snapshot_stale：输入框不存在或已变化，未执行输入", stale = true,
            )
            NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                "snapshot_stale：输入框无法唯一确定，未执行输入", stale = true,
            )
            NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                "snapshot_stale：无法完整枚举界面节点，未执行输入", stale = true,
            )
        }
        selfUiSecretNodeDenied(node, element.readableName)?.let { return@withContext it }
        if (runCatching { node.isPassword }.getOrDefault(false)) {
            return@withContext ActionResult.Blocked("", "password_field", "密码输入框不允许自动输入")
        }
        if (!runCatching { node.isEditable }.getOrDefault(false)) {
            return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行输入")
        }
        val identity = inputIdentitySpec(ElementTargetResolver.specOf(element))
        typeTextIntoNode(node, identity, text, guard)
    }

    private suspend fun clearTextInNode(
        initialNode: AccessibilityNodeInfo,
        identitySpec: ElementTargetSpec,
        guard: ActionDispatchGuard?,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            checkDispatchGuard(guard)?.let { return@withContext it }
            if (runCatching { initialNode.isPassword }.getOrDefault(false)) {
                return@withContext ActionResult.Blocked("", "password_field", "密码输入框不允许自动清空")
            }
            if (!runCatching { initialNode.isEditable }.getOrDefault(false)) {
                return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行清空")
            }
            val web = insideWebView(initialNode)
            var dispatched = false
            fun sidePhase(): DispatchPhase =
                if (dispatched) DispatchPhase.POST_DISPATCH else DispatchPhase.PRE_DISPATCH
            fun verifyPhase(): DispatchPhase =
                if (dispatched) DispatchPhase.POST_VERIFY else DispatchPhase.PRE_DISPATCH
            fun markDispatched(accepted: Boolean) {
                if (accepted) {
                    dispatched = true
                    notifyDispatched(guard)
                }
            }
            fun fail(result: ActionResult): ActionResult =
                DispatchOutcomePolicy.withDispatchFact(result, dispatched)
            fun resolveTarget(errorAction: String, forSideEffect: Boolean): Pair<AccessibilityNodeInfo?, ActionResult?> {
                val phase = if (forSideEffect) sidePhase() else verifyPhase()
                val (node, err) = resolveInputNode(identitySpec, guard, errorAction, phase, allowBoundsChange = dispatched)
                if (node == null) return null to err
                if (insideWebView(node) != web) {
                    return null to ActionResult.Failure("snapshot_stale：输入控件类型已变化，未执行$errorAction", stale = true)
                }
                return node to null
            }
            if (web) {
                // Prefer ACTION_SET_TEXT so WebView clear does not depend on system cut/clipboard.
                val setArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                val (setTarget, setErr) = resolveTarget("清空", forSideEffect = true)
                if (setTarget == null) return@withContext fail(setErr!!)
                val setOk = runCatching { setTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs) }.getOrDefault(false)
                markDispatched(setOk)
                if (setOk) {
                    when (val read = awaitTargetText(identitySpec, guard, "清空", 200, verifyPhase())) {
                        is TargetRead.Ok -> return@withContext if (InputActionPolicy.clearSucceeded(read.text)) {
                            ActionResult.Success("已清空文本", dispatched = true)
                        } else {
                            ActionResult.Failure(
                                "清空文本已派发但回读内容未清空，未自动重试",
                                dispatched = true,
                                postcheckMismatch = true,
                            )
                        }
                        is TargetRead.Failed -> return@withContext fail(read.result)
                    }
                }
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val tx = ClipboardTransaction(clip?.let { AndroidClipboardPort(it) })
                try {
                    val (beforeTarget, beforeErr) = resolveTarget("清空", forSideEffect = true)
                    if (beforeTarget == null) return@withContext fail(beforeErr!!)
                    // H14: distinguish unreadable/invalid node from a legitimately empty field.
                    val beforeRead = readTargetText(beforeTarget)
                    if (beforeRead is TargetRead.Failed) return@withContext fail(beforeRead.result)
                    val beforeText = (beforeRead as TargetRead.Ok).text
                    if (InputActionPolicy.clearSucceeded(beforeText)) return@withContext ActionResult.Success("已清空文本", dispatched = false, noOp = true)
                    when (val cut = cutAllWebEditable(identitySpec, web, guard, tx, sidePhase())) {
                        is CutOutcome.Failed -> {
                            val failure = cut.result
                            if (failure is ActionResult.Blocked ||
                                (failure is ActionResult.Failure &&
                                    (failure.cancelled || failure.stale || failure.uncertain || failure.sideEffectStarted))
                            ) {
                                return@withContext fail(failure)
                            }
                            when (val verify = awaitTargetText(identitySpec, guard, "清空", 0, verifyPhase())) {
                                is TargetRead.Ok ->
                                    if (InputActionPolicy.clearSucceeded(verify.text)) {
                                        return@withContext ActionResult.Success("已清空文本", dispatched = true)
                                    } else {
                                        return@withContext fail(failure)
                                    }
                                is TargetRead.Failed -> return@withContext fail(verify.result)
                            }
                        }
                        is CutOutcome.Done -> {
                            if (cut.cutPerformed) dispatched = true
                        }
                    }
                    when (val read = awaitTargetText(identitySpec, guard, "清空", 200, verifyPhase())) {
                        is TargetRead.Ok -> return@withContext if (InputActionPolicy.clearSucceeded(read.text)) {
                            ActionResult.Success("已清空文本", dispatched = dispatched)
                        } else {
                            ActionResult.Failure(
                                "清空文本失败：WebView 输入框没有接受清空",
                                dispatched = dispatched,
                            )
                        }
                        is TargetRead.Failed -> return@withContext fail(read.result)
                    }
                } finally {
                    tx.restore()
                }
            }
            checkDispatchGuard(guard, sidePhase())?.let { return@withContext fail(it) }
            val (node, err) = resolveTarget("清空", forSideEffect = true)
            if (node == null) return@withContext fail(err!!)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            val ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            markDispatched(ok)
            if (!ok) return@withContext ActionResult.Failure("清空文本失败", dispatched = dispatched)
            when (val read = awaitTargetText(identitySpec, guard, "清空", 150, verifyPhase())) {
                is TargetRead.Ok ->
                    if (InputActionPolicy.clearSucceeded(read.text)) ActionResult.Success("已清空文本", dispatched = true)
                    else ActionResult.Failure(
                        "清空文本已派发但回读内容未变为空，未自动重试",
                        dispatched = true,
                        postcheckMismatch = true,
                    )
                is TargetRead.Failed -> fail(read.result)
            }
        }

    open suspend fun performClearText(
        selector: Selector,
        guard: ActionDispatchGuard? = null,
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            guardForeground()?.let { return@withContext it }
            checkDispatchGuard(guard)?.let { return@withContext it }
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val node = when (val lookup = resolveSelectorNode(root, selector)) {
                is NodeLookup.Found -> lookup.node
                NodeLookup.NotFound -> return@withContext ActionResult.Failure("输入框不存在或已消失", stale = true)
                NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                    "snapshot_stale：输入框无法唯一确定，未执行清空", stale = true,
                )
                NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                    "snapshot_stale：无法完整枚举界面节点，未执行清空", stale = true,
                )
            }
            selfUiSecretNodeDenied(node, selector.text ?: selector.contentDescription)?.let { return@withContext it }
            if (runCatching { node.isPassword }.getOrDefault(false)) {
                return@withContext ActionResult.Blocked("", "password_field", "密码输入框不允许自动清空")
            }
            if (!runCatching { node.isEditable }.getOrDefault(false)) {
                return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行清空")
            }
            val identity = inputIdentitySpec(specOfLiveNode(node))
            clearTextInNode(node, identity, guard)
        }

    /** Snapshot-element clear with strict unique target resolution and editability validation (B1). */
    open suspend fun performClearText(
        element: ScreenElement,
        guard: ActionDispatchGuard? = null,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        if (!element.editable) return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行清空")
        val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
        val node = when (val lookup = resolveNodeForElement(root, element)) {
            is NodeLookup.Found -> lookup.node
            NodeLookup.NotFound -> return@withContext ActionResult.Failure(
                "snapshot_stale：输入框不存在或已变化，未执行清空", stale = true,
            )
            NodeLookup.Ambiguous -> return@withContext ActionResult.Failure(
                "snapshot_stale：输入框无法唯一确定，未执行清空", stale = true,
            )
            NodeLookup.Incomplete -> return@withContext ActionResult.Failure(
                "snapshot_stale：无法完整枚举界面节点，未执行清空", stale = true,
            )
        }
        selfUiSecretNodeDenied(node, element.readableName)?.let { return@withContext it }
        if (runCatching { node.isPassword }.getOrDefault(false)) {
            return@withContext ActionResult.Blocked("", "password_field", "密码输入框不允许自动清空")
        }
        if (!runCatching { node.isEditable }.getOrDefault(false)) {
            return@withContext ActionResult.Failure("目标元素不是可编辑输入框，未执行清空")
        }
        val identity = inputIdentitySpec(ElementTargetResolver.specOf(element))
        clearTextInNode(node, identity, guard)
    }

    open suspend fun performGlobalAction(
        key: String,
        guard: ActionDispatchGuard? = null,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        guardForeground()?.let { return@withContext it }
        val action = when (key.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent" -> GLOBAL_ACTION_RECENTS
            "notifications", "notification" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return@withContext ActionResult.Failure("不支持的按键: $key")
        }
        checkDispatchGuard(guard)?.let { return@withContext it }
        if (performGlobalAction(action)) {
            notifyDispatched(guard, AUTOMATION_WINDOW_EVENTS)
            ActionResult.Success("已执行按键 $key", dispatched = true)
        } else {
            ActionResult.Failure("按键执行失败")
        }
    }

    /** Foreground package of the active window ("" when unavailable). */
    open fun currentForegroundPackage(): String =
        runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")

    /** Last tracked foreground package recorded from window events ("" when unknown). */
    open fun lastForegroundPackage(): String = lastPackage.orEmpty()

    /** Recent tracked foreground packages, newest first (own/IME/system dialog packages filtered). */
    open fun recentForegroundPackages(): List<String> = foregroundHistory.recentNewestFirst()

    /** Fingerprint of the most recently captured page (used as context pageKey). */
    open fun currentPageKey(): String = lastPageFingerprint

    /** Monotonic screen-change version (window + content counters) for coordinate-anchor freshness. */
    open fun currentScreenVersion(): String =
        "${windowChangeCounter.get()}:${contentChangeCounter.get()}"

    /**
     * After a confirmation dialog brought DroidCue to the foreground, return to the app the action
     * targets so the already-approved action can run against the screen it was confirmed for.
     */
    open suspend fun returnToForeground(
        packageName: String,
        timeoutMs: Long = 2500,
        guard: ActionDispatchGuard? = null,
        deadlineElapsedMs: Long? = null,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        if (packageName.isBlank() || packageName == this@DroidCueAccessibilityService.packageName) {
            return@withContext true
        }
        if (ProtectedApps.isHardProtected(packageName) || ProtectedApps.isSensitive(packageName)) {
            return@withContext false
        }
        if (currentForegroundPackage() == packageName) return@withContext true
        // M9: restoring the previous app is a navigation side effect: honor the caller's
        // cancellation guard and the shared dispatch safety boundary.
        if (guard?.isCancelled?.invoke() == true) return@withContext false
        val started = nowElapsed()
        // H7-03: an explicit or guard-carried absolute deadline is rechecked before launchApp so
        // an expired Live/task budget never dispatches a navigation side effect.
        if (deadlineElapsedMs != null && started >= deadlineElapsedMs) return@withContext false
        if (guard?.deadlineElapsedMs != null && started >= guard.deadlineElapsedMs) return@withContext false
        if (guard?.isBudgetExpired?.invoke() == true) return@withContext false
        val effectiveDeadline = ForegroundRestorePolicy.deadlineMs(
            nowMs = started,
            requestedMs = ForegroundRestorePolicy.boundedWaitMs(
                remainingBudgetMs = minOf(
                    deadlineElapsedMs?.let { (it - started).coerceAtLeast(0L) } ?: Long.MAX_VALUE,
                    guard?.deadlineElapsedMs?.let { (it - started).coerceAtLeast(0L) } ?: Long.MAX_VALUE,
                ),
                requestedMs = timeoutMs,
            ),
            budgetDeadlineMs = guard?.deadlineElapsedMs ?: deadlineElapsedMs,
        )
        if (effectiveDeadline <= started || guard?.isBudgetExpired?.invoke() == true) return@withContext false
        val dispatchGuard: ActionDispatchGuard? = when {
            guard == null && deadlineElapsedMs == null -> null
            guard == null -> ActionDispatchGuard(
                isBudgetExpired = { nowElapsed() >= deadlineElapsedMs!! },
                deadlineElapsedMs = deadlineElapsedMs,
            )
            guard.deadlineElapsedMs == null && deadlineElapsedMs != null -> guard.copy(
                isBudgetExpired = { guard.isBudgetExpired() || nowElapsed() >= deadlineElapsedMs },
                deadlineElapsedMs = deadlineElapsedMs,
            )
            else -> guard
        }
        if (dispatchGuard?.isCancelled?.invoke() == true || dispatchGuard?.isBudgetExpired?.invoke() == true) {
            return@withContext false
        }
        if (deadlineElapsedMs != null && nowElapsed() >= deadlineElapsedMs) return@withContext false
        val launched = launchApp(packageName, dispatchGuard)
        if (launched !is ActionResult.Success) return@withContext false
        while (nowElapsed() < effectiveDeadline) {
            if (dispatchGuard?.isCancelled?.invoke() == true || dispatchGuard?.isBudgetExpired?.invoke() == true) {
                return@withContext false
            }
            val remaining = effectiveDeadline - nowElapsed()
            if (remaining <= 0L) break
            delay(minOf(120L, remaining))
            if (currentForegroundPackage() == packageName) {
                val settle = effectiveDeadline - nowElapsed()
                if (settle > 0L) delay(minOf(150L, settle))
                return@withContext true
            }
        }
        currentForegroundPackage() == packageName
    }

    open suspend fun launchApp(
        packageName: String,
        guard: ActionDispatchGuard? = null,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (ProtectedApps.isHardProtected(packageName)) {
            return@withContext ActionResult.Blocked(packageName, "protected_app", "微信（$packageName）在硬保护名单中，禁止启动")
        }
        if (ProtectedApps.isSensitive(packageName)) {
            return@withContext ActionResult.Blocked(packageName, "sensitive_app", "${ProtectedApps.displayName(packageName)} 属于敏感 App，禁止自动启动")
        }
        // M3 final boundary: resolved app display names or explicit packages must never launch a
        // system permission/installer entry through automation.
        if (ProtectedApps.isSystemDialog(packageName)) {
            return@withContext ActionResult.Blocked(
                packageName,
                ScreenAccessPolicy.CODE_SYSTEM_DIALOG,
                "系统权限/安装确认弹窗（$packageName），不会代替用户授权，请自行处理。",
            )
        }
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        val coordinator = NavigationDispatchCoordinator<Intent>(
            clock = { nowElapsed() },
            resolveAppIntent = { pkg ->
                runCatching { packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
                    ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            },
            resolveReceivers = { emptyList() },
            startIntent = start@{ intent ->
                // H19-02: last-moment guard re-check immediately before startActivity; runner
                // guards fold the fixed run epoch into isCancelled, closing the window between
                // coordinator.finalGuard and the actual device launch.
                val blocked = guardForeground() ?: checkDispatchGuard(guard)
                if (blocked != null) return@start IllegalStateException("dispatch_blocked")
                runCatching { startActivity(intent) }
                    .onSuccess { notifyDispatched(guard, AUTOMATION_WINDOW_EVENTS) }
                    .exceptionOrNull()
            },
            guardCheck = { guardForeground() ?: checkDispatchGuard(guard) },
            budgetMaxDurationMs = guard?.budgetMaxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
        )
        val result = coordinator.launchApp(packageName, guard)
        if (result is ActionResult.Success) result.copy(dispatched = true) else result
    }

    /** Recorder helper: derive a human-readable label for a node bounds from the live root tree. */
    fun labelForBounds(bounds: Rect): String? {
        val root = rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 500) {
            visited++
            val node = queue.removeFirst()
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect == bounds) {
                val inner = ArrayDeque<AccessibilityNodeInfo>()
                inner.add(node)
                var innerVisited = 0
                while (inner.isNotEmpty() && innerVisited < 80) {
                    innerVisited++
                    val n = inner.removeFirst()
                    val t = n.text?.toString()?.trim().orEmpty()
                    if (t.isNotBlank()) return t
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    if (d.isNotBlank()) return d
                    val count = runCatching { n.childCount }.getOrDefault(0)
                    for (i in 0 until minOf(count, 8)) {
                        runCatching { n.getChild(i) }.getOrNull()?.let { inner.add(it) }
                    }
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until minOf(count, 20)) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return null
    }

    /** Local-only helper for UnlockExecutor; never exposed to model snapshots. */
    open fun lockScreenPatternBounds(session: UnlockSession): Rect? {
        if (!isExpectedCredentialUnlockWindow(session)) return null
        val root = rootInActiveWindow ?: return null
        // Huawei/AOSP keyguards nest a pattern container around the actual LockPatternView.
        // Collect every visible pattern candidate with its depth and let the policy pick the
        // concrete input widget instead of rejecting nested hierarchies.
        val candidates = mutableListOf<PatternLockBoundsPolicy.Candidate>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < 260) {
            visited++
            val (node, depth) = queue.removeFirst()
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            val cls = node.className?.toString().orEmpty()
            val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
            if (visible && PatternLockBoundsPolicy.isPatternInputNode(cls, viewId)) {
                val rect = Rect().also { node.getBoundsInScreen(it) }
                if (rect.width() > 0 && rect.height() > 0) {
                    candidates += PatternLockBoundsPolicy.Candidate(
                        depth = depth,
                        className = cls,
                        viewId = viewId,
                        left = rect.left,
                        top = rect.top,
                        right = rect.right,
                        bottom = rect.bottom,
                    )
                }
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until minOf(count, 20)) {
                runCatching { node.getChild(i) }.getOrNull()?.let { queue.add(it to depth + 1) }
            }
        }
        val chosen = PatternLockBoundsPolicy.select(candidates)
        if (chosen == null) {
            DroidCueDiag.log("unlock_pattern_bounds candidates=${candidates.size} selected=none")
            return null
        }
        val rect = Rect(chosen.left, chosen.top, chosen.right, chosen.bottom)
        DroidCueDiag.log(
            "unlock_pattern_bounds candidates=${candidates.size} depth=${chosen.depth} " +
                "cls=${chosen.className.take(40)} bounds=${rect.width()}x${rect.height()}",
        )
        return rect
    }

    open suspend fun drawPatternGesture(
        session: UnlockSession,
        points: List<Pair<Float, Float>>,
        onAccepted: () -> Unit = {},
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            if (points.size < 2) return@withContext ActionResult.Failure("图案点不足")
            if (!isValidUnlockSession(session)) {
                return@withContext ActionResult.Failure("解锁上下文无效，未绘制图案")
            }
            if (!isExpectedCredentialUnlockWindow(session)) {
                return@withContext ActionResult.Failure("无法确认锁屏凭据输入界面，未绘制图案")
            }
            val path = Path().apply {
                moveTo(points.first().first, points.first().second)
                points.drop(1).forEach { (x, y) -> lineTo(x, y) }
            }
            // Verify the trusted credential window again immediately before pattern injection.
            if (!isExpectedCredentialUnlockWindow(session)) {
                return@withContext ActionResult.Failure("无法确认锁屏凭据输入界面，未绘制图案")
            }
            val state = dispatchRawGesture(
                GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, (points.size * 150L).coerceIn(500, 3000)))
                    .build(),
                onAccepted,
            )
            DroidCueDiag.log("unlock_pattern_gesture points=${points.size} state=$state")
            if (state == GestureDispatchState.COMPLETED) ActionResult.Success("已绘制图案") else ActionResult.Failure("图案手势未完成")
        }

    /** Dedicated unlock swipe: only valid inside [withUnlockInjection] while a keyguard window is active. */
    open suspend fun performUnlockSwipe(
        session: UnlockSession,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        onAccepted: () -> Unit = {},
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (!isValidUnlockSession(session)) return@withContext ActionResult.Failure("解锁上下文无效，未派发动作")
        if (!isExpectedUnlockWindow(session)) return@withContext ActionResult.Failure("当前窗口不是锁屏界面，未派发动作")
        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    Path().apply { moveTo(x1, y1); lineTo(x2, y2) },
                    0,
                    durationMs.coerceIn(80, 3000),
                ),
            )
            .build()
        if (dispatchRawGesture(gesture, onAccepted) == GestureDispatchState.COMPLETED) {
            ActionResult.Success("已滑动")
        } else {
            ActionResult.Failure("滑动手势未完成")
        }
    }

    /** Exact-token credential key lookup: unique exact match, no substring, no SIM/password fields. */
    private fun findCredentialKeyNodeLocked(root: AccessibilityNodeInfo, token: String): AccessibilityNodeInfo? {
        val wanted = token.trim()
        if (wanted.isEmpty()) return null
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        if (!collectNodes(root, nodes, 0)) return null
        val matches = nodes.filter { node ->
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return@filter false
            if (runCatching { node.isPassword }.getOrDefault(false)) return@filter false
            if (runCatching { node.isEditable }.getOrDefault(false)) return@filter false
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (text != wanted && desc != wanted) return@filter false
            val cls = node.className?.toString().orEmpty()
            val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
            if (UnlockWindowPolicy.isSimCredentialEvidence(cls, viewId, text, desc)) return@filter false
            val clickable = runCatching { node.isClickable || node.isCheckable }.getOrDefault(false)
            clickable || cls.contains("key", ignoreCase = true) || cls.contains("button", ignoreCase = true) ||
                viewId.contains("key", ignoreCase = true) || viewId.contains("pin", ignoreCase = true)
        }
        // H9: require one unique visible credential key node (no first-match guessing).
        return matches.singleOrNull()
    }

    /**
     * Dedicated unlock credential key tap (PIN digits / confirm keys): requires a proven credential
     * input keyguard surface, exact token match, and clicks ONLY that node (never an ancestor).
     */
    open suspend fun performUnlockTapCredentialKey(
        session: UnlockSession,
        exactToken: String,
        onAccepted: () -> Unit = {},
    ): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            if (!isValidUnlockSession(session)) return@withContext ActionResult.Failure("解锁上下文无效，未派发动作")
            if (!isExpectedCredentialUnlockWindow(session)) {
                return@withContext ActionResult.Failure("无法确认锁屏凭据输入界面，未派发动作")
            }
            val root = rootInActiveWindow ?: return@withContext ActionResult.Failure("当前没有可操作窗口")
            val node = findCredentialKeyNodeLocked(root, exactToken)
                ?: return@withContext ActionResult.Failure("锁屏凭据按键不存在", stale = true)
            val clicked = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            if (clicked) {
                noteAutomationDispatch()
                return@withContext ActionResult.Success("已点击锁屏凭据键")
            }
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect.width() <= 0 || rect.height() <= 0) {
                return@withContext ActionResult.Failure("锁屏凭据按键没有可点击区域")
            }
            if (!isExpectedCredentialUnlockWindow(session)) {
                return@withContext ActionResult.Failure("无法确认锁屏凭据输入界面，未派发动作")
            }
            val tap = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(Path().apply {
                    moveTo(rect.exactCenterX(), rect.exactCenterY())
                    lineTo(rect.exactCenterX(), rect.exactCenterY())
                }, 0, 60))
                .build()
            if (dispatchRawGesture(tap, onAccepted) == GestureDispatchState.COMPLETED) {
                ActionResult.Success("已点击锁屏凭据键")
            } else {
                ActionResult.Failure("点击手势未完成")
            }
        }

    /** Legacy selector entry retained for compatibility: only exact text/description tokens allowed. */
    suspend fun performUnlockTapSelector(session: UnlockSession, selector: Selector): ActionResult {
        val token = selector.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: selector.contentDescription?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ActionResult.Failure("锁屏凭据目标必须使用精确文本或描述")
        if (selector.resourceId != null || selector.bounds != null) {
            return ActionResult.Failure("锁屏凭据目标不支持资源 ID 或坐标选择器")
        }
        return performUnlockTapCredentialKey(session, token)
    }

    open suspend fun openUrl(
        url: String,
        guard: ActionDispatchGuard? = null,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (ProtectedApps.isProtectedUrl(url)) {
            return@withContext ActionResult.Blocked("com.tencent.mm", "protected_app", "链接指向微信，硬保护名单禁止打开")
        }
        guardForeground()?.let { return@withContext it }
        checkDispatchGuard(guard)?.let { return@withContext it }
        val coordinator = NavigationDispatchCoordinator<Intent>(
            clock = { nowElapsed() },
            resolveAppIntent = { null },
            resolveReceivers = { targetUrl ->
                runCatching {
                    val probe = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
                        .mapNotNull { it.activityInfo?.packageName }
                }.getOrDefault(emptyList())
            },
            buildUrlIntent = { targetUrl, packageName ->
                // Construct the final unique-receiver Intent BEFORE the last dispatch guard.
                Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .setPackage(packageName)
            },
            buildChooserIntent = { targetUrl, safe ->
                // Construct the final chooser + all candidate Intents/extras BEFORE the last
                // dispatch guard. Pin the chooser's base intent to one explicit safe receiver and
                // add the other explicit safe receivers as initial intents, so no implicit/unlisted
                // receiver can be shown. Automation stays paused in the independent take-over state
                // until the user leaves the chooser.
                val base = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).setPackage(safe.first())
                val chooser = Intent.createChooser(base, "选择打开方式")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val initial = safe.drop(1)
                    .map { pkg -> Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).setPackage(pkg) }
                    .toTypedArray()
                if (initial.isNotEmpty()) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, initial)
                chooser
            },
            startIntent = start@{ intent ->
                // H19-02: re-check fixed-epoch/cancel guard at the absolute dispatch boundary.
                val blocked = guardForeground() ?: checkDispatchGuard(guard)
                if (blocked != null) return@start IllegalStateException("dispatch_blocked")
                runCatching { startActivity(intent) }
                    .onSuccess { notifyDispatched(guard, AUTOMATION_WINDOW_EVENTS) }
                    .exceptionOrNull()
            },
            guardCheck = { guardForeground() ?: checkDispatchGuard(guard) },
            takeOverSourcePackage = { currentForegroundPackage().ifBlank { lastPackage.orEmpty() } },
            budgetMaxDurationMs = guard?.budgetMaxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
        )
        val result = coordinator.openUrl(url, guard)
        if (result is ActionResult.Success) result.copy(dispatched = true) else result
    }

    fun findNode(root: AccessibilityNodeInfo, selector: Selector): AccessibilityNodeInfo? =
        (resolveSelectorNode(root, selector) as? NodeLookup.Found)?.node

    fun findNodeInCurrentWindow(selector: Selector): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return findNode(root, selector)
    }

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, nodes, 0)
        return nodes.firstOrNull { it.isScrollable && it.isVisibleToUser }
    }

    /**
     * Collects up to [MAX_NODE_SCAN] nodes. Returns false when the traversal budget/depth was hit
     * so callers cannot mistake a truncated candidate set for a unique match (L5).
     */
    private fun collectNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, depth: Int): Boolean {
        if (out.size >= MAX_NODE_SCAN || depth > 80) return false
        out += node
        val count = runCatching { node.childCount }.getOrElse { return false }
        val definitelyInvisible = runCatching { node.isVisibleToUser }.getOrNull() == false
        var readableChildren = 0
        var missingChildren = 0
        for (i in 0 until count) {
            if (out.size >= MAX_NODE_SCAN) return false
            val child = childAfterRefresh(node, i)
            // L5/H8: an unreadable child means the candidate set is incomplete, except:
            //  - a permanently missing child of a definitively invisible (off-screen/hidden)
            //    container such as a recycled WebView node; or
            //  - missing GONE/ViewStub slots among readable children of a visible parent (Huawei
            //    Contacts contact_list_content). A visible parent with no readable children still
            //    returns false, and readable siblings are always traversed.
            if (child == null) {
                if (!definitelyInvisible) missingChildren++
                continue
            }
            readableChildren++
            if (!collectNodes(child, out, depth + 1)) return false
        }
        if (!definitelyInvisible && missingChildren > 0 && readableChildren == 0) return false
        return true
    }

    private fun guardForeground(): ActionResult? {
        if (isDeviceLocked()) {
            return ActionResult.Blocked(
                lastPackage.orEmpty(),
                ScreenAccessPolicy.CODE_DEVICE_LOCKED,
                ScreenAccessPolicy.blockReason(true, "", emptyList())!!.message,
            )
        }
        protectedVisiblePackage()?.let {
            return ActionResult.Blocked(it, "protected_app", "微信（$it）在硬保护名单中，禁止执行任何动作")
        }
        sensitiveVisiblePackage()?.let {
            return ActionResult.Blocked(it, "sensitive_app", "${ProtectedApps.displayName(it)} 属于敏感 App，禁止自动操作")
        }
        ScreenAccessPolicy.systemDialogPackage(currentForegroundPackage(), visibleWindowPackages())?.let { pkg ->
            return ActionResult.Blocked(
                pkg,
                ScreenAccessPolicy.CODE_SYSTEM_DIALOG,
                "当前是系统权限/安装确认弹窗（$pkg），不会代替用户授权，请自行处理",
            )
        }
        return null
    }

    private fun buildDispatchState(
        guard: ActionDispatchGuard?,
        phase: DispatchPhase = DispatchPhase.PRE_DISPATCH,
    ): DispatchCheckState {
        val now = nowElapsed()
        val pointConstraintOk = if (phase != DispatchPhase.POST_VERIFY && guard?.pointConstraint != null) {
            val live = livePointTargets()
            DispatchConstraintPolicy.pointSatisfied(
                guard?.pointConstraint,
                live?.first,
                live?.second?.first ?: 0,
                live?.second?.second ?: 0,
            )
        } else {
            null
        }
        val swipePathConstraintOk = if (phase != DispatchPhase.POST_VERIFY && guard?.swipeConstraint != null) {
            val constraint = guard!!.swipeConstraint!!
            val live = liveSwipeTargets(constraint.x1, constraint.y1, constraint.x2, constraint.y2)
            DispatchConstraintPolicy.swipeSatisfied(constraint, live)
        } else {
            null
        }
        val expectedFingerprint = guard?.expectedFingerprint
        val expectedContextFingerprint = guard?.expectedContextFingerprint
        val activePackage = currentForegroundPackage()
        val (sensitiveState, _) = scanCurrentSensitive()
        // Dynamic (continuously animated) pages verify a structural token skeleton + target
        // presence instead of the whole-text fingerprint/context hash, which animation updates
        // every frame. Static pages keep the strict legacy fingerprint/context checks unchanged.
        val expectedDynamicTokens = guard?.expectedDynamicTokens
        val dynamicRequired = expectedDynamicTokens != null
        val dynamicState = if (dynamicRequired) {
            collectLiveDynamicStructure(activePackage, guard?.expectedContextTarget)
        } else {
            null
        }
        val dynamicOk = if (!dynamicRequired) {
            true
        } else {
            dynamicState != null && dynamicState.complete &&
                DynamicScreenPolicy.compatibleTokens(expectedDynamicTokens!!, dynamicState.tokens) &&
                (guard?.expectedContextTarget == null || dynamicState.targetPresent)
        }
        if (dynamicRequired) {
            val expectedSet = expectedDynamicTokens.orEmpty()
            val currentSet = dynamicState?.tokens.orEmpty()
            val intersection = expectedSet.count { it in currentSet }
            DroidCueDiag.log(
                "dynamic_guard ok=$dynamicOk complete=${dynamicState?.complete} " +
                    "target=${if (guard?.expectedContextTarget == null) "none" else dynamicState?.targetPresent} " +
                    "expected=${expectedSet.size} current=${currentSet.size} inter=$intersection " +
                    "union=${expectedSet.size + currentSet.size - intersection}",
            )
        }
        val fingerprint = if (!dynamicRequired && phase == DispatchPhase.PRE_DISPATCH && expectedFingerprint != null) {
            currentPageFingerprint(activePackage)
        } else {
            null
        }
        // H1: PRE_DISPATCH now also verifies window identity + non-target page context evidence
        // (previously computed only for POST_DISPATCH follow-up side effects).
        val verifyContext = !dynamicRequired &&
            (phase == DispatchPhase.PRE_DISPATCH || phase == DispatchPhase.POST_DISPATCH) &&
            expectedContextFingerprint != null
        val contextEvidence = if (verifyContext) {
            currentPageContextEvidence(activePackage, guard?.expectedContextTarget)
        } else {
            null
        }
        val windowIdentity = if (phase == DispatchPhase.POST_DISPATCH ||
            (phase == DispatchPhase.PRE_DISPATCH && guard?.expectedWindowIdentity != null)
        ) {
            currentWindowIdentity(activePackage)
        } else {
            null
        }
        return DispatchCheckState(
            cancelled = guard?.isCancelled?.invoke() == true,
            connectionStale = guard?.isConnectionStale?.invoke() == true,
            budgetExpired = guard?.isBudgetExpired?.invoke() == true ||
                AutomationTimingPolicy.expired(guard?.deadlineElapsedMs, now),
            maxDurationMs = guard?.budgetMaxDurationMs ?: AgentLoopPolicy.TASK_MAX_DURATION_MS,
            deviceLocked = isDeviceLocked(),
            activePackage = activePackage,
            windowPackages = visibleWindowPackages(),
            expectedPackage = guard?.expectedPackage,
            sensitiveState = sensitiveState,
            contentVersion = contentChangeCounter.get(),
            expectedContentVersion = guard?.expectedContentVersion,
            pageFingerprint = fingerprint,
            expectedFingerprint = expectedFingerprint,
            pageContextFingerprint = contextEvidence?.fingerprint,
            expectedContextFingerprint = expectedContextFingerprint,
            contextEvidenceComplete = if (verifyContext) {
                contextEvidence?.complete == true
            } else {
                true
            },
            expectedContextEvidenceComplete = guard?.expectedContextComplete ?: true,
            windowIdentity = windowIdentity,
            expectedWindowIdentity = guard?.expectedWindowIdentity,
            contextHasSemanticEvidence = contextEvidence?.hasSemanticEvidence == true,
            pointConstraintOk = pointConstraintOk,
            swipePathConstraintOk = swipePathConstraintOk,
            phase = phase,
            requireDynamicStructure = dynamicRequired,
            dynamicStructureOk = dynamicOk,
        )
    }

    private data class LiveDynamicStructure(
        val tokens: Set<String>,
        val targetPresent: Boolean,
        val complete: Boolean,
    )

    /**
     * One bounded live-tree pass for dynamic dispatch guards: collects structural tokens for
     * visible on-screen elements and checks whether the bound target is still structurally present.
     * Missing/unreadable children or budget exhaustion mark the scan incomplete (fail closed).
     */
    private fun collectLiveDynamicStructure(
        activePackage: String,
        target: ElementTargetSpec?,
    ): LiveDynamicStructure? {
        val root = rootInActiveWindow ?: return null
        val pkg = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        if (pkg.isBlank() || (activePackage.isNotBlank() && pkg != activePackage)) return null
        val tokens = HashSet<String>()
        var targetPresent = target == null
        var complete = true
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (!complete) return
            if (depth > 80 || visited >= MAX_DYNAMIC_SCAN_NODES) {
                complete = false
                return
            }
            visited++
            val definitelyInvisible = runCatching { node.isVisibleToUser }.getOrNull() == false
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            val count = runCatching { node.childCount }.getOrNull()
            if (count == null) {
                complete = false
                return
            }
            val rect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            if (rect.width() > 0 && rect.height() > 0) {
                val nodePkg = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault("")
                val className = runCatching { node.className?.toString()?.substringAfterLast('.') ?: "View" }
                    .getOrDefault("View")
                val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
                val editable = runCatching { node.isEditable }.getOrDefault(false)
                // Match snapshot structureTokens: visible nodes and invisible leaf/editable controls
                // contribute tokens; hidden containers with children (e.g. recycled WebView feed
                // blocks) do not, so both token sets describe the same visible UI skeleton.
                val snapshotIncluded = visible || count == 0 || editable
                if (snapshotIncluded) {
                    val clickable = runCatching { node.isClickable }.getOrDefault(false)
                    val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
                    val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
                    val checkable = runCatching { node.isCheckable }.getOrDefault(false)
                    val enabled = runCatching { node.isEnabled }.getOrDefault(true)
                    val actionable = clickable || longClickable || scrollable || editable || checkable
                    val hasLabel = actionable || runCatching {
                        node.text?.toString().orEmpty().isNotBlank() ||
                            node.contentDescription?.toString().orEmpty().isNotBlank() ||
                            (if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty().isNotBlank() else false)
                    }.getOrDefault(false)
                    if (hasLabel) {
                        tokens += buildString {
                            append(nodePkg).append('|')
                            append(className).append('|')
                            append(viewId).append('|')
                            append(editable).append('|')
                            append(clickable).append('|')
                            append(longClickable).append('|')
                            append(scrollable).append('|')
                            append(checkable).append('|')
                            append(enabled)
                        }
                    }
                }
                if (visible && !targetPresent && target != null) {
                    val clickable = runCatching { node.isClickable }.getOrDefault(false)
                    val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
                    val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
                    val checkable = runCatching { node.isCheckable }.getOrDefault(false)
                    val structural = DynamicScreenPolicy.structuralMatch(
                        target = target,
                        packageName = nodePkg,
                        className = className,
                        viewId = viewId,
                        editable = editable,
                        clickable = clickable,
                        longClickable = longClickable,
                        scrollable = scrollable,
                        checkable = checkable,
                        bounds = ElementBounds(rect.left, rect.top, rect.right, rect.bottom),
                    )
                    if (structural) {
                        if (target.volatileObservedText) {
                            targetPresent = true
                        } else {
                            val liveText = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
                            val liveDesc = runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault("")
                            val liveHint = if (Build.VERSION.SDK_INT >= 26) {
                                runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
                            } else {
                                ""
                            }
                            targetPresent = DynamicScreenPolicy.observedLabelMatch(
                                target, liveText, liveDesc, liveHint,
                            )
                        }
                    }
                }
            }
            var readableChildren = 0
            var missingChildren = 0
            for (i in 0 until count) {
                if (!complete) return
                val child = childAfterRefresh(node, i)
                if (child == null) {
                    if (!definitelyInvisible) missingChildren++
                    continue
                }
                readableChildren++
                walk(child, depth + 1)
            }
            if (!definitelyInvisible && missingChildren > 0 && readableChildren == 0) {
                complete = false
                return
            }
        }
        walk(root, 0)
        return LiveDynamicStructure(tokens, targetPresent, complete)
    }

    /** Recomputes the current page fingerprint at the dispatch boundary; null when unreadable. */
    private fun currentPageFingerprint(activePackage: String): String? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isBlank() || (activePackage.isNotBlank() && pkg != activePackage)) return null
        val elements = mutableListOf<ScreenElement>()
        val complete = collectElements(
            root, 0, false, elements, hasSensitive = {}, 0, intArrayOf(0),
            currentWindowIdentity(pkg, root).orEmpty(),
        )
        if (!complete) return null
        if (elements.size > MAX_SNAPSHOT_ELEMENTS) elements.subList(MAX_SNAPSHOT_ELEMENTS, elements.size).clear()
        return fingerprintOf(pkg, elements)
    }

    /**
     * Recomputes the page-context evidence before a follow-up side effect (B3): non-target controls
     * including clickable/editable labels are part of the fingerprint, while only the approved
     * target's own mutable fields are excluded. Uses the full collectNodes range (not the
     * 120-element snapshot summary) and returns incomplete evidence when the scan was truncated.
     * Null means the page context cannot be proven.
     */
    private fun currentPageContextEvidence(
        activePackage: String,
        target: ElementTargetSpec?,
    ): PageContextEvidence? = collectFullRangePageContextEvidence(activePackage, target)

    /**
     * Shared full-range collector for initial page-context evidence and dispatch re-checks (B3):
     * same collectNodes/MAX_NODE_SCAN range as execution and the same per-element field extraction
     * as snapshot elements. Truncated scans are returned with complete=false (fail closed).
     */
    private fun collectFullRangePageContextEvidence(
        activePackage: String,
        target: ElementTargetSpec?,
        root: AccessibilityNodeInfo? = rootInActiveWindow,
    ): PageContextEvidence? {
        val node = root ?: return null
        val pkg = node.packageName?.toString().orEmpty()
        if (pkg.isBlank() || (activePackage.isNotBlank() && pkg != activePackage)) return null
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val complete = collectNodes(node, nodes, 0)
        val elements = mutableListOf<ScreenElement>()
        nodes.forEach { current ->
            if (!runCatching { current.isVisibleToUser }.getOrDefault(false)) return@forEach
            val rawText = current.text?.toString().orEmpty()
            val text = rawText.trim()
            val desc = current.contentDescription?.toString().orEmpty().trim()
            val hint = if (Build.VERSION.SDK_INT >= 26) {
                current.hintText?.toString().orEmpty().trim()
            } else {
                ""
            }
            val clickable = runCatching { current.isClickable }.getOrDefault(false)
            val longClickable = runCatching { current.isLongClickable }.getOrDefault(false)
            val scrollable = runCatching { current.isScrollable }.getOrDefault(false)
            val editable = runCatching { current.isEditable }.getOrDefault(false)
            val checkable = runCatching { current.isCheckable }.getOrDefault(false)
            val checked = runCatching { current.isChecked }.getOrDefault(false)
            val enabled = runCatching { current.isEnabled }.getOrDefault(true)
            val actionable = clickable || longClickable || scrollable || editable || checkable
            val ownLabel = text.ifBlank { desc }.ifBlank { hint }
            if (!actionable && ownLabel.isBlank()) return@forEach
            // Inferred labels are intentionally omitted: full-range evidence already includes the
            // descendant text nodes themselves, so folding them again could leak the approved
            // input's own text into a non-target ancestor's fingerprint during typing.
            val rect = Rect().also { runCatching { current.getBoundsInScreen(it) } }
            elements += ScreenElement(
                id = elements.size,
                text = text,
                description = desc,
                hint = hint,
                viewId = runCatching { current.viewIdResourceName }.getOrNull().orEmpty(),
                className = current.className?.toString()?.substringAfterLast('.') ?: "View",
                bounds = rect.takeIf { it.width() > 0 && it.height() > 0 },
                clickable = clickable,
                longClickable = longClickable,
                scrollable = scrollable,
                editable = editable,
                checkable = checkable,
                checked = checked,
                enabled = enabled,
                packageName = current.packageName?.toString().orEmpty(),
                source = "tree",
                labelHint = "",
                inputRawText = rawText,
            )
        }
        return pageContextEvidence(pkg, elements, target, scanComplete = complete)
    }

    /** Immediate (non-gesture) side-effect check at the last moment before node/global/launch actions. */
    private fun checkDispatchGuard(
        guard: ActionDispatchGuard?,
        phase: DispatchPhase = DispatchPhase.PRE_DISPATCH,
    ): ActionResult? {
        val decision = ActionDispatchPolicy.evaluate(buildDispatchState(guard, phase))
        return when (decision) {
            DispatchDecision.Allow -> null
            is DispatchDecision.Deny -> denyToResult(decision)
        }
    }

    /** Records that Android accepted a side effect, independently of any later postcheck text. */
    private fun notifyDispatched(
        guard: ActionDispatchGuard?,
        eventTypes: Set<Int>? = null,
    ) {
        noteAutomationDispatch(eventTypes = eventTypes)
        if (guard == null) return
        runCatching { guard.onDispatched() }
    }

    private fun denyToResult(deny: DispatchDecision.Deny): ActionResult =
        DispatchDenyResultPolicy.toActionResult(deny)

    private fun overlayControllerOrNull(): TaskOverlayController? =
        runCatching {
            if (application is DroidCueApp) DroidCueApp.container.overlayController else null
        }.getOrNull()

    private fun logOverlayOverlap(x: Float, y: Float) {
        val overlay = overlayControllerOrNull() ?: return
        if (overlay.coversScreenPoint(x, y)) {
            Log.i(GESTURE_TAG, "手势 (${x.toInt()},${y.toInt()}) 位于悬浮窗内，派发前临时避让")
        }
    }

    private suspend fun dispatchTapGuarded(x: Float, y: Float, guard: ActionDispatchGuard?): ActionResult {
        logOverlayOverlap(x, y)
        tapMarker.show(x, y)
        return dispatchGestureGuarded(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y); lineTo(x, y) }, 0, 60))
                .build(),
            guard,
        )
    }

    private suspend fun dispatchLongPressGuarded(x: Float, y: Float, guard: ActionDispatchGuard?): ActionResult {
        logOverlayOverlap(x, y)
        return dispatchGestureGuarded(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y); lineTo(x, y) }, 0, 650))
                .build(),
            guard,
        )
    }

    private suspend fun dispatchSwipeGuarded(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        guard: ActionDispatchGuard?,
    ): ActionResult {
        logOverlayOverlap(x1, y1)
        return dispatchGestureGuarded(
            GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        Path().apply { moveTo(x1, y1); lineTo(x2, y2) },
                        0,
                        durationMs.coerceIn(80, 3000),
                    ),
                )
                .build(),
            guard,
        )
    }

    /**
     * Every coordinate gesture goes through overlay suppression (70 ms settle) and a fresh
     * [ActionDispatchPolicy] evaluation AFTER that settle, immediately before dispatchGesture (B3).
     * The boundary returns a distinct denied result when nothing was dispatched, versus the actual
     * four-state gesture outcome (not accepted / interrupted after start / completed / unknown).
     * An unknown outcome is marked uncertain so callers never auto-retry a possible side effect.
     */
    private suspend fun dispatchGestureGuarded(gesture: GestureDescription, guard: ActionDispatchGuard?): ActionResult {
        val overlay = overlayControllerOrNull()
        val boundary = ActionDispatchBoundary(
            state = { buildDispatchState(guard) },
            suppressOverlay = { block ->
                if (overlay != null) {
                    // H-06: the overlay 70ms yield is clipped by the remaining absolute budget.
                    val settle = AutomationTimingPolicy.settleMs(
                        TaskOverlayController.SUPPRESS_SETTLE_MS,
                        guard?.deadlineElapsedMs,
                        nowElapsed(),
                    )
                    overlay.suppressForAutomation(block, settle)
                } else {
                    block()
                }
            },
            onDispatched = { notifyDispatched(guard) },
        )
        // H2: the acceptance callback registers the dispatch fact synchronously when Android
        // returns started=true, before completion/cancellation callbacks or session teardown.
        val outcome = boundary.dispatchGestureWithAcceptance { onAccepted ->
            dispatchRawGesture(gesture, onAccepted, guard)
        }
        outcome.denied?.let { return denyToResult(it) }
        return when (outcome.gestureState) {
            GestureDispatchState.COMPLETED -> ActionResult.Success(
                "已派发",
                dispatched = true,
                gestureState = GestureDispatchState.COMPLETED,
            )
            GestureDispatchState.NOT_ACCEPTED -> ActionResult.Failure(
                "动作未被系统接受，未派发",
                gestureState = GestureDispatchState.NOT_ACCEPTED,
            )
            GestureDispatchState.CANCELLED_AFTER_START -> ActionResult.Failure(
                "手势已开始但被系统中断，未自动重试",
                uncertain = true,
                gestureState = GestureDispatchState.CANCELLED_AFTER_START,
            )
            GestureDispatchState.UNKNOWN -> ActionResult.Failure(
                "手势结果未知，未自动重试",
                uncertain = true,
                gestureState = GestureDispatchState.UNKNOWN,
            )
        }
    }

    private suspend fun dispatchRawGesture(
        gesture: GestureDescription,
        onAccepted: () -> Unit = {},
        guard: ActionDispatchGuard? = null,
    ): GestureDispatchState =
        withContext(Dispatchers.Main.immediate) {
            var accepted = false
            // H-06: gesture completion timeout is clipped by the remaining absolute budget.
            val strokeDuration = runCatching { gesture.getStroke(0).duration }.getOrDefault(1500L)
            val timeoutMs = AutomationTimingPolicy.gestureTimeoutMs(
                strokeDurationMs = strokeDuration,
                deadlineElapsedMs = guard?.deadlineElapsedMs,
                nowElapsedMs = nowElapsed(),
            )
            if (timeoutMs <= 0L || AutomationTimingPolicy.expired(guard?.deadlineElapsedMs, nowElapsed())) {
                return@withContext GestureDispatchState.NOT_ACCEPTED
            }
            val state = try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine { cont ->
                        val callback = object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(GestureDispatchState.COMPLETED)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) {
                                    cont.resume(
                                        if (accepted) GestureDispatchState.CANCELLED_AFTER_START
                                        else GestureDispatchState.NOT_ACCEPTED,
                                    )
                                }
                            }
                        }
                        val started = runCatching { dispatchGesture(gesture, callback, null) }.getOrDefault(false)
                        if (!started) {
                            if (cont.isActive) cont.resume(GestureDispatchState.NOT_ACCEPTED)
                        } else {
                            accepted = true
                            noteAutomationDispatch()
                            // H2: record the side effect immediately at the Android acceptance boundary.
                            runCatching { onAccepted() }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (accepted) GestureDispatchState.UNKNOWN else throw e
            }
            state ?: GestureDispatchState.UNKNOWN
        }

    /** Injectable monotonic clock for service wait-clipping tests (SystemClock by default). */
    @Volatile
    internal var testClockOverride: (() -> Long)? = null

    private fun nowElapsed(): Long = testClockOverride?.invoke() ?: android.os.SystemClock.elapsedRealtime()

    /** H-06: bounded fixed delay within the guard's absolute deadline; false when expired. */
    private suspend fun boundedDelay(guard: ActionDispatchGuard?, requestedMs: Long): Boolean {
        if (requestedMs <= 0L) return true
        val deadline = guard?.deadlineElapsedMs
        if (deadline == null) {
            delay(requestedMs)
            return true
        }
        val delayMs = AutomationTimingPolicy.boundedDelayMs(requestedMs, deadline, nowElapsed())
        if (delayMs > 0L) delay(delayMs)
        return !AutomationTimingPolicy.expired(deadline, nowElapsed())
    }

    private fun parseBounds(text: String): Rect? {
        val parts = text.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 4) return null
        return Rect(parts[0], parts[1], parts[2], parts[3])
    }

    companion object {
        @Volatile
        var instance: DroidCueAccessibilityService? = null
            private set

        /** Test-only seam for replacing the Android platform boundary in JVM integration tests. */
        internal fun setInstanceForTest(service: DroidCueAccessibilityService?) {
            instance = service
        }

        private const val GESTURE_TAG = "DroidCueGesture"
        private val AUTOMATION_CLICK_EVENTS = setOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SELECTED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        )
        private val AUTOMATION_LONG_CLICK_EVENTS = setOf(
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SELECTED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
        )
        private val AUTOMATION_SCROLL_EVENTS = setOf(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        private val AUTOMATION_TEXT_EVENTS = setOf(
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SELECTED,
        )
        private val AUTOMATION_WINDOW_EVENTS = setOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        private const val TOGGLE_VERIFY_MS = 1400L
        private const val SCREENSHOT_CONSISTENCY_ATTEMPTS = 3
        private const val SCREENSHOT_CONSISTENCY_RETRY_DELAY_MS = 80L
        private const val MAX_SNAPSHOT_ELEMENTS = 120
        private const val MAX_SCAN_CHILDREN = 200
        private const val SENSITIVE_SCAN_ATTEMPTS = 4
        private const val SENSITIVE_SCAN_RETRY_FAST_MS = 24L
        private const val SENSITIVE_SCAN_RETRY_MEDIUM_MS = 80L
        private const val SENSITIVE_SCAN_RETRY_DELAY_MS = 160L
        private const val EVENT_DIAG_FLUSH_MS = 5_000L
        private const val WINDOW_SCAN_DIAG_THROTTLE_MS = 1_000L
        private const val MAX_NODE_SCAN = 3_000
        private const val MAX_TREE_SCAN_NODES = 3_000
        private const val MAX_SENSITIVE_SCAN_NODES = 3_000
        private const val MAX_DYNAMIC_SCAN_NODES = 3_000
        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /**
         * 供定时运行约束检测读取的用户交互快照；无障碍服务未连接/未开始追踪时 available=false。
         * 不申请任何额外权限。
         */
        fun currentInteractionTracking(): InteractionTrackingSnapshot =
            instance?.takeIf { it.isConnected() }?.interactionTrackingSnapshot()
                ?: InteractionTrackingSnapshot(available = false, lastInteractionAt = null, trackingSince = 0L)

        fun isServiceEnabled(context: Context): Boolean {
            val expected = "${context.packageName}/${DroidCueAccessibilityService::class.java.name}"
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
