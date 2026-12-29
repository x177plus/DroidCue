package dev.droidcue.app

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import dev.droidcue.app.accessibility.ActionResult
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.SecureStore
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.execution.LockCredentialManager
import dev.droidcue.app.execution.UnlockExecutor
import dev.droidcue.app.execution.UnlockOutcome
import dev.droidcue.app.safety.LockWindowBinding
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Integration tests for the Huawei lock-screen clock -> reveal swipe -> credential page flow.
 * Only the Android accessibility boundary is replaced by [FakeUnlockService]; the production
 * UnlockExecutor sequencing, bounded waits, rebind calls and fail-closed gates are exercised.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnlockExecutorSwipeTest {
    private val createdServices = mutableListOf<DroidCueAccessibilityService>()

    @After
    fun tearDown() {
        DroidCueAccessibilityService.setInstanceForTest(null)
        createdServices.clear()
    }

    private class FakeCredentialManager(context: Context) : LockCredentialManager(
        context,
        SecureStore(context),
        SettingsStore(context),
        AppDatabase(context),
    ) {
        var credential: Pair<String, String>? = "pin" to "1234"
        var locked: Boolean = true
        var secure: Boolean = true

        override fun read(): Pair<String, String>? = credential
        override fun isDeviceLocked(): Boolean = locked
        override fun isDeviceSecure(): Boolean = secure
    }

    private class FakeUnlockService : DroidCueAccessibilityService() {
        enum class Screen { CLOCK, PIN, PATTERN, UNTRUSTED }

        lateinit var credentials: FakeCredentialManager
        var screen: Screen = Screen.CLOCK
        var windowId: Int = 10
        var trusted: Boolean = true
        var patternBounds: Rect? = Rect(0, 0, 300, 300)
        var rejectSwipe: Boolean = false
        var onSwipe: (Int) -> Unit = { attempt ->
            if (attempt == 1) {
                windowId = 20
                screen = if (credentials.credential?.first == "pattern") Screen.PATTERN else Screen.PIN
            }
        }

        val swipes = mutableListOf<Pair<Float, Float>>()
        val tappedTokens = mutableListOf<String>()
        val digitTaps = mutableListOf<String>()
        val patternPoints = mutableListOf<Pair<Float, Float>>()
        var rebindCalls = 0
        var rebindCredentialCalls = 0

        override fun isDeviceLocked(): Boolean = credentials.locked

        override suspend fun <T> withUnlockInjection(block: suspend (UnlockSession) -> T): T {
            val session = UnlockSession(1L)
            return block(session)
        }

        private fun currentCredentialKind(): String? = when (screen) {
            Screen.PIN -> "pin"
            Screen.PATTERN -> "pattern"
            else -> null
        }

        override fun hasTrustedLockWindow(session: UnlockSession): Boolean {
            if (!trusted || screen == Screen.UNTRUSTED || !credentials.locked) return false
            val binding = session.boundWindow
            if (binding == null) {
                session.boundWindow = LockWindowBinding("com.android.systemui", windowId)
                return true
            }
            return binding.windowId == windowId
        }

        override fun hasTrustedCredentialLockWindow(session: UnlockSession, kind: String?): Boolean {
            if (kind != null) session.credentialKind = kind
            if (!trusted || !credentials.locked) return false
            val currentKind = currentCredentialKind() ?: return false
            val wantedKind = kind ?: session.credentialKind ?: return false
            if (wantedKind != currentKind) return false
            val binding = session.boundWindow
            if (binding == null) {
                session.boundWindow = LockWindowBinding("com.android.systemui", windowId)
                return true
            }
            return binding.windowId == windowId
        }

        override fun rebindTrustedUnlockWindow(
            session: UnlockSession,
            kind: String?,
            requireCredentialInput: Boolean,
        ): Boolean {
            rebindCalls++
            if (session.boundWindow == null) return false
            if (!trusted || screen == Screen.UNTRUSTED || !credentials.locked) return false
            if (requireCredentialInput) {
                rebindCredentialCalls++
                val currentKind = currentCredentialKind() ?: return false
                val wantedKind = kind ?: session.credentialKind ?: return false
                if (wantedKind != currentKind) return false
            }
            session.boundWindow = LockWindowBinding("com.android.systemui", windowId)
            val wantedKind = kind ?: session.credentialKind
            if (wantedKind != null) session.credentialKind = wantedKind
            return true
        }

        override suspend fun performUnlockSwipe(
            session: UnlockSession,
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
            onAccepted: () -> Unit,
        ): ActionResult {
            if (rejectSwipe) return ActionResult.Failure("滑动被拒绝")
            if (!trusted || screen == Screen.UNTRUSTED || !credentials.locked) {
                return ActionResult.Failure("当前窗口不是锁屏界面，未派发动作")
            }
            if (session.boundWindow?.windowId != windowId) {
                return ActionResult.Failure("锁屏窗口绑定已失效，未派发动作")
            }
            swipes += y1 to y2
            onSwipe(swipes.size)
            return ActionResult.Success("已滑动")
        }

        override suspend fun performUnlockTapCredentialKey(
            session: UnlockSession,
            exactToken: String,
            onAccepted: () -> Unit,
        ): ActionResult {
            tappedTokens += exactToken
            if (!trusted || screen != Screen.PIN || !credentials.locked) {
                return ActionResult.Failure("锁屏凭据按键不存在", stale = true)
            }
            if (session.boundWindow?.windowId != windowId || session.credentialKind != "pin") {
                return ActionResult.Failure("无法确认锁屏凭据输入界面，未派发动作")
            }
            val pin = credentials.credential?.takeIf { it.first == "pin" }?.second
                ?: return ActionResult.Failure("未录入锁屏凭据")
            if (exactToken.length == 1 && exactToken.all { it.isDigit() }) {
                digitTaps += exactToken
                if (digitTaps.joinToString("") == pin) {
                    credentials.locked = false
                    return ActionResult.Success("已点击锁屏凭据键")
                }
                return if (pin.startsWith(digitTaps.joinToString(""))) {
                    ActionResult.Success("已点击锁屏凭据键")
                } else {
                    ActionResult.Failure("PIN 错误")
                }
            }
            return ActionResult.Failure("锁屏凭据按键不存在", stale = true)
        }

        override fun lockScreenPatternBounds(session: UnlockSession): Rect? {
            if (!trusted || screen != Screen.PATTERN || !credentials.locked) return null
            if (session.boundWindow?.windowId != windowId || session.credentialKind != "pattern") return null
            return patternBounds
        }

        override suspend fun drawPatternGesture(
            session: UnlockSession,
            points: List<Pair<Float, Float>>,
            onAccepted: () -> Unit,
        ): ActionResult {
            patternPoints += points
            if (!trusted || screen != Screen.PATTERN || !credentials.locked) {
                return ActionResult.Failure("无法确认锁屏凭据输入界面，未绘制图案")
            }
            if (session.boundWindow?.windowId != windowId || session.credentialKind != "pattern") {
                return ActionResult.Failure("无法确认锁屏凭据输入界面，未绘制图案")
            }
            val expected = credentials.credential?.takeIf { it.first == "pattern" }?.second
                ?.split(",")?.count { it.isNotBlank() } ?: return ActionResult.Failure("未录入图案")
            if (points.size != expected) return ActionResult.Failure("图案点不足")
            credentials.locked = false
            onAccepted()
            return ActionResult.Success("已绘制图案")
        }
    }

    private data class Harness(
        val context: Context,
        val credentials: FakeCredentialManager,
        val service: FakeUnlockService,
        val executor: UnlockExecutor,
        val delays: MutableList<Long>,
    )

    private fun harness(credential: Pair<String, String>, initialScreen: FakeUnlockService.Screen): Harness {
        val context = RuntimeEnvironment.getApplication()
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowKm = Shadows.shadowOf(km)
        shadowKm.setIsDeviceSecure(true)
        shadowKm.setKeyguardLocked(true)
        shadowKm.setIsDeviceLocked(true)

        val credentials = FakeCredentialManager(context).apply {
            this.credential = credential
            secure = credential.first != "none"
            locked = true
        }
        val service = Robolectric.buildService(FakeUnlockService::class.java).create().get()
        service.credentials = credentials
        service.screen = initialScreen
        if (initialScreen == FakeUnlockService.Screen.PIN || initialScreen == FakeUnlockService.Screen.PATTERN) {
            service.windowId = 10
        }
        createdServices += service
        val delays = mutableListOf<Long>()
        val executor = UnlockExecutor(context, credentials, pause = { delays += it })
        return Harness(context, credentials, service, executor, delays)
    }

    private fun runUnlock(h: Harness): Pair<UnlockOutcome, Boolean> {
        var accepted = false
        val outcome = runBlocking {
            h.executor.unlock(h.service) { accepted = true }
        }
        return outcome to accepted
    }

    @Test
    fun huaweiClockScreenSwipesThenEntersPinAndUnlocks() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.CLOCK)
        val (outcome, accepted) = runUnlock(h)
        assertTrue("expected unlock success but was $outcome", outcome is UnlockOutcome.Unlocked)
        assertTrue((outcome as UnlockOutcome.Unlocked).wasLocked)
        assertEquals(1, h.service.swipes.size)
        val (startY, endY) = h.service.swipes.single()
        assertTrue("reveal swipe must be upward ($startY -> $endY)", endY < startY)
        assertEquals(listOf("1", "2", "3", "4"), h.service.digitTaps)
        assertTrue("credential window must be re-validated/rebound", h.service.rebindCredentialCalls >= 1)
        assertTrue(accepted)
        assertFalse(h.credentials.locked)
    }

    @Test
    fun credentialPageAlreadyVisibleDoesNotSwipe() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.PIN)
        val (outcome, accepted) = runUnlock(h)
        assertTrue("expected unlock success but was $outcome", outcome is UnlockOutcome.Unlocked)
        assertTrue("no reveal swipe when credential page is already visible", h.service.swipes.isEmpty())
        assertEquals(listOf("1", "2", "3", "4"), h.service.digitTaps)
        assertEquals(0, h.service.rebindCredentialCalls)
        assertTrue(accepted)
    }

    @Test
    fun secondSwipeIsAllowedWhenFirstSwipeDoesNotRevealCredentialPage() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.CLOCK)
        h.service.onSwipe = { attempt ->
            if (attempt >= 2) {
                h.service.windowId = 20
                h.service.screen = FakeUnlockService.Screen.PIN
            }
        }
        val (outcome, accepted) = runUnlock(h)
        assertTrue("expected unlock success but was $outcome", outcome is UnlockOutcome.Unlocked)
        assertEquals(2, h.service.swipes.size)
        assertEquals(listOf("1", "2", "3", "4"), h.service.digitTaps)
        assertTrue(accepted)
    }

    @Test
    fun untrustedWindowAfterSwipeFailsClosedWithoutInjection() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.CLOCK)
        h.service.onSwipe = {
            h.service.windowId = 30
            h.service.trusted = false
            h.service.screen = FakeUnlockService.Screen.UNTRUSTED
        }
        val (outcome, accepted) = runUnlock(h)
        assertTrue(outcome is UnlockOutcome.Failed)
        val failed = outcome as UnlockOutcome.Failed
        assertEquals("unlock_failed", failed.code)
        assertEquals(UnlockExecutor.CREDENTIAL_WINDOW_UNCONFIRMED_MESSAGE, failed.message)
        assertTrue("must never inject PIN keys into an untrusted window", h.service.tappedTokens.isEmpty())
        assertTrue(h.service.digitTaps.isEmpty())
        assertTrue(h.service.patternPoints.isEmpty())
        assertTrue(h.service.swipes.size <= 2)
        assertFalse(accepted)
        assertTrue(h.credentials.locked)
    }

    @Test
    fun untrustedInitialWindowFailsBeforeAnySwipeOrInjection() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.UNTRUSTED)
        val (outcome, accepted) = runUnlock(h)
        assertTrue(outcome is UnlockOutcome.Failed)
        assertEquals(
            "无法确认系统锁屏窗口身份，已终止自动解锁",
            (outcome as UnlockOutcome.Failed).message,
        )
        assertTrue(h.service.swipes.isEmpty())
        assertTrue(h.service.tappedTokens.isEmpty())
        assertFalse(accepted)
    }

    @Test
    fun patternPathSwipesRebindsAndDrawsPattern() {
        val h = harness("pattern" to "0,1,2,4", FakeUnlockService.Screen.CLOCK)
        val (outcome, accepted) = runUnlock(h)
        assertTrue("expected unlock success but was $outcome", outcome is UnlockOutcome.Unlocked)
        assertEquals(1, h.service.swipes.size)
        assertEquals(4, h.service.patternPoints.size)
        assertNotNull(h.service.patternPoints.firstOrNull())
        assertTrue("pattern window must be re-validated/rebound", h.service.rebindCredentialCalls >= 1)
        assertTrue(accepted)
        assertFalse(h.credentials.locked)
    }

    @Test
    fun boundedRevealStopsAfterTwoSwipesAndReportsOriginalFailure() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.CLOCK)
        // Swipe succeeds but the credential page never appears (stays on the trusted clock shade).
        h.service.onSwipe = { }
        val (outcome, accepted) = runUnlock(h)
        assertTrue(outcome is UnlockOutcome.Failed)
        val failed = outcome as UnlockOutcome.Failed
        assertEquals("unlock_failed", failed.code)
        assertEquals(UnlockExecutor.CREDENTIAL_WINDOW_UNCONFIRMED_MESSAGE, failed.message)
        assertEquals("at most 2 reveal swipes", 2, h.service.swipes.size)
        assertTrue(h.service.digitTaps.isEmpty())
        assertTrue(h.service.tappedTokens.isEmpty())
        assertFalse(accepted)
        assertTrue(h.credentials.locked)
        // 350ms wake settle + bounded credential wait of at most 2000ms.
        val totalWait = h.delays.sum()
        assertTrue("total wait must stay bounded, was $totalWait", totalWait <= 350L + 2_000L)
    }

    @Test
    fun rejectedSwipeAbortsWithoutInjection() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.CLOCK)
        h.service.rejectSwipe = true
        val (outcome, accepted) = runUnlock(h)
        assertTrue(outcome is UnlockOutcome.Failed)
        assertEquals(UnlockExecutor.CREDENTIAL_WINDOW_UNCONFIRMED_MESSAGE, (outcome as UnlockOutcome.Failed).message)
        assertTrue(h.service.tappedTokens.isEmpty())
        assertFalse(accepted)
    }

    @Test
    fun successfulUnlockRecordsAutomatedUnlockElapsedTimestamp() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.PIN)
        val executor = UnlockExecutor(h.context, h.credentials, pause = { _ -> }, elapsedClock = { 4_242L })
        val outcome = runBlocking { executor.unlock(h.service) }
        assertTrue("expected unlock success but was $outcome", outcome is UnlockOutcome.Unlocked)
        assertEquals(4_242L, executor.lastAutomationUnlockElapsedMs())
    }

    @Test
    fun failedUnlockDoesNotRecordAutomatedUnlockTimestamp() {
        val h = harness("pin" to "1234", FakeUnlockService.Screen.UNTRUSTED)
        val executor = UnlockExecutor(h.context, h.credentials, pause = { _ -> }, elapsedClock = { 4_242L })
        val outcome = runBlocking { executor.unlock(h.service) }
        assertTrue(outcome is UnlockOutcome.Failed)
        assertNull(executor.lastAutomationUnlockElapsedMs())
    }
}
