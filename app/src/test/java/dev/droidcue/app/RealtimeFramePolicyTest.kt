package dev.droidcue.app

import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.realtime.FrameDecisionKind
import dev.droidcue.app.realtime.LiveScreenSummary
import dev.droidcue.app.realtime.RealtimeFramePolicy
import dev.droidcue.app.realtime.ScreenFrameInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealtimeFramePolicyTest {
    private val normal = ScreenFrameInfo(packageName = "com.example.app", fingerprint = "fp1")

    @Test
    fun firstFrameIsSentThenThrottledToAboutOneFps() {
        val policy = RealtimeFramePolicy(minIntervalMs = 1_000, minChangeIntervalMs = 300)
        assertEquals(FrameDecisionKind.SEND_FRAME, policy.decide(0, normal).kind)
        policy.onSent(0, normal)
        assertEquals(FrameDecisionKind.SKIP, policy.decide(999, normal).kind)
        assertEquals(FrameDecisionKind.SEND_FRAME, policy.decide(1_000, normal).kind)
    }

    @Test
    fun screenChangeSendsEarlyButRespectsMinimumChangeGap() {
        val policy = RealtimeFramePolicy(minIntervalMs = 1_000, minChangeIntervalMs = 300)
        policy.onSent(0, normal)
        val changed = normal.copy(fingerprint = "fp2")
        assertEquals(FrameDecisionKind.SKIP, policy.decide(299, changed).kind)
        assertEquals(FrameDecisionKind.SEND_FRAME, policy.decide(300, changed).kind)
        policy.onSent(300, changed)
        // Same fingerprint again must wait for the regular 1s interval.
        assertEquals(FrameDecisionKind.SKIP, policy.decide(700, changed).kind)
        assertEquals(FrameDecisionKind.SEND_FRAME, policy.decide(1_300, changed).kind)
        // Package change counts as a change too.
        val otherPackage = changed.copy(packageName = "com.other.app", fingerprint = "fp2")
        assertEquals(FrameDecisionKind.SEND_FRAME, policy.decide(1_600, otherPackage).kind)
    }

    @Test
    fun passwordPagePausesFramesAndSummariesUntilLeft() {
        val policy = RealtimeFramePolicy(minIntervalMs = 1_000, minChangeIntervalMs = 300)
        policy.onSent(0, normal)
        val password = normal.copy(hasSensitiveField = true)
        assertEquals(FrameDecisionKind.PAUSED_SENSITIVE_PAGE, policy.decide(5_000, password).kind)
        // Leaving the password page sends immediately because the throttle window has elapsed.
        assertEquals(FrameDecisionKind.SEND_FRAME, policy.decide(5_100, normal).kind)
    }

    @Test
    fun hardProtectedAndSensitiveAppsAreAlwaysBlockedBeforeAnySend() {
        val policy = RealtimeFramePolicy(minIntervalMs = 1_000, minChangeIntervalMs = 300)
        assertEquals(
            FrameDecisionKind.BLOCKED_PROTECTED,
            policy.decide(0, normal.copy(packageName = "com.tencent.mm", hardProtected = true)).kind,
        )
        assertEquals(
            FrameDecisionKind.BLOCKED_SENSITIVE_APP,
            policy.decide(0, normal.copy(packageName = "com.eg.android.AlipayGphone", sensitiveApp = true)).kind,
        )
        // Protected checks win even on a password page or when secureBlocked is also set.
        assertEquals(
            FrameDecisionKind.BLOCKED_PROTECTED,
            policy.decide(0, normal.copy(hardProtected = true, hasSensitiveField = true)).kind,
        )
        assertEquals(
            FrameDecisionKind.BLOCKED_SENSITIVE_APP,
            policy.decide(0, normal.copy(sensitiveApp = true, secureBlocked = true)).kind,
        )
    }

    @Test
    fun flagSecurePagesDegradeToSummaryOnlyAndResetSendsImmediately() {
        val policy = RealtimeFramePolicy(minIntervalMs = 1_000, minChangeIntervalMs = 300)
        val secure = normal.copy(secureBlocked = true)
        assertEquals(FrameDecisionKind.SEND_SUMMARY_ONLY, policy.decide(0, secure).kind)
        policy.onSent(0, secure)
        assertEquals(FrameDecisionKind.SKIP, policy.decide(500, secure).kind)
        policy.reset()
        assertEquals(FrameDecisionKind.SEND_SUMMARY_ONLY, policy.decide(100, secure).kind)
    }

    @Test
    fun screenSummaryRendersElementsAndHidesPasswordPages() {
        val elements = listOf(
            element(0, "WLAN", checkable = true, checked = true),
            element(1, "蓝牙", editable = false),
        )
        val snapshot = uiSnapshot(elements = elements)
        val summary = LiveScreenSummary.fromSnapshot(snapshot)
        assertTrue(summary.summary.contains("snapshot_id=A1"))
        assertTrue(summary.summary.contains("com.android.settings"))
        assertTrue(summary.summary.contains("[0] \"WLAN\" [checkable checked=true]"))
        assertTrue(summary.summary.contains("[1] \"蓝牙\""))
        assertEquals(2, summary.elements.size)
        assertEquals("WLAN", summary.elements[0].label)
        assertTrue(summary.elements[0].checkable)
        assertTrue(summary.elements[0].checked)

        val passwordSnapshot = uiSnapshot(elements = elements, hasSensitiveField = true)
        val password = LiveScreenSummary.fromSnapshot(passwordSnapshot)
        assertTrue(password.hasSensitiveField)
        assertTrue(password.elements.isEmpty())
        assertEquals(LiveScreenSummary.PASSWORD_PAUSED_TEXT, password.summary)
        assertTrue(!password.summary.contains("WLAN"))
    }

    @Test
    fun screenSummaryNotesSecureBlockedAndCapsElements() {
        val many = (0 until 80).map { element(it, "元素$it") }
        val secure = LiveScreenSummary.fromSnapshot(uiSnapshot(elements = many, secureBlocked = true))
        assertTrue(secure.secureBlocked)
        assertEquals(LiveScreenSummary.MAX_ELEMENTS, secure.elements.size)
        assertTrue(secure.summary.contains("FLAG_SECURE"))
        assertTrue(secure.summary.contains("已省略 ${80 - LiveScreenSummary.MAX_ELEMENTS} 个元素"))
        assertNotNull(secure.summary)

        val normal = LiveScreenSummary.render(uiSnapshot(elements = emptyList()))
        assertTrue(normal.contains("snapshot_id=A1"))
        assertNull(uiSnapshot(elements = emptyList()).screenshotBase64)
    }

    private fun element(
        id: Int,
        label: String,
        checkable: Boolean = false,
        checked: Boolean = false,
        editable: Boolean = false,
    ) = ScreenElement(
        id = id,
        text = label,
        description = "",
        hint = "",
        viewId = "",
        className = "android.widget.TextView",
        bounds = null,
        clickable = true,
        longClickable = false,
        scrollable = false,
        editable = editable,
        checkable = checkable,
        checked = checked,
        enabled = true,
        packageName = "com.android.settings",
    )

    private fun uiSnapshot(
        elements: List<ScreenElement>,
        hasSensitiveField: Boolean = false,
        secureBlocked: Boolean = false,
    ) = UiSnapshot(
        id = "A1",
        packageName = "com.android.settings",
        windowPackages = listOf("com.android.settings"),
        width = 1080,
        height = 2400,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = elements.joinToString("\n") { it.label },
        fingerprint = "fp1",
        busy = false,
        hasSensitiveField = hasSensitiveField,
        screenshotBase64 = null,
        screenshotWidth = 0,
        screenshotHeight = 0,
        secureBlocked = secureBlocked,
    )
}
