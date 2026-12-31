package dev.droidcue.app

import android.graphics.Rect
import dev.droidcue.app.accessibility.ApprovedTargetPolicy
import dev.droidcue.app.accessibility.ElementBounds
import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.SnapshotMotionPolicy
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.fingerprintOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Application

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)

class SnapshotMotionPolicyTest {
    private fun snapshot(
        id: String = "A1",
        pkg: String = "com.example.app",
        elements: List<ScreenElement> = emptyList(),
        unsettled: Boolean = false,
        dynamic: Boolean = false,
        sensitiveIncomplete: Boolean = false,
    ): UiSnapshot = UiSnapshot(
        id = id,
        packageName = pkg,
        windowPackages = listOf(pkg),
        width = 1000,
        height = 1000,
        rotation = 0,
        timestamp = 1L,
        elements = elements,
        pageText = elements.joinToString("\n") { it.label },
        fingerprint = if (elements.isEmpty()) "same" else fingerprintOf(pkg, elements),
        busy = false,
        hasSensitiveField = false,
        sensitiveScanIncomplete = sensitiveIncomplete,
        windowIdentity = "id=1|title=Main|class=MainActivity",
        unsettled = unsettled,
        dynamicContent = dynamic,
    )

    private fun element(id: Int, bounds: Rect, label: String = "打开"): ScreenElement = ScreenElement(
        id = id,
        text = label,
        description = "",
        hint = "",
        labelHint = label,
        viewId = "button_$id",
        className = "android.widget.Button",
        packageName = "com.example.app",
        bounds = bounds,
        checked = false,
        enabled = true,
        clickable = true,
        longClickable = false,
        scrollable = false,
        editable = false,
        checkable = false,
        windowIdentity = "id=1|title=Main|class=MainActivity",
    )

    @Test
    fun onlyOneOffUnsettledSnapshotNeedsProbe() {
        assertTrue(SnapshotMotionPolicy.isUnstable(snapshot(unsettled = true)))
        assertFalse(SnapshotMotionPolicy.isUnstable(snapshot()))
        assertTrue(SnapshotMotionPolicy.isUnstable(snapshot(dynamic = true)))
        assertTrue(SnapshotMotionPolicy.needsProbe(snapshot(unsettled = true)))
        assertFalse("sustained dynamic pages must not wait for motion probe", SnapshotMotionPolicy.needsProbe(snapshot(dynamic = true)))
        assertFalse(
            "incomplete sensitive scan must remain fail-closed without motion probe side effects",
            SnapshotMotionPolicy.needsProbe(snapshot(unsettled = true, sensitiveIncomplete = true)),
        )
    }

    @Test
    fun sameObservationRequiresSamePackageWindowAndFingerprint() {
        val a = snapshot(elements = listOf(element(0, Rect(0, 0, 200, 100))))
        val same = a.copy(id = "probe")
        assertTrue(SnapshotMotionPolicy.sameObservation(a, same))

        assertFalse(SnapshotMotionPolicy.sameObservation(a, same.copy(packageName = "com.example.other")))
        assertFalse(SnapshotMotionPolicy.sameObservation(a, same.copy(windowIdentity = "id=2|title=Other")))
        val movedElements = listOf(element(0, Rect(0, 20, 200, 120)))
        assertFalse(
            "old=${fingerprintOf(a.packageName, a.elements)} new=${fingerprintOf(same.packageName, movedElements)}",
            SnapshotMotionPolicy.sameObservation(a, same.copy(elements = movedElements)),
        )
    }

    @Test
    fun movedElementApprovalCanBeRebasedToLiveRectangleOnlyByUniqueSemanticMatch() {
        val old = ElementTargetSpec(
            bounds = ElementBounds(0, 0, 200, 100),
            viewId = "button_0",
            text = "打开",
            labelHint = "打开",
            className = "android.widget.Button",
            packageName = "com.example.app",
            clickable = true,
            enabled = true,
            windowIdentity = "id=1|title=Main|class=MainActivity",
        )
        val moved = old.copy(bounds = ElementBounds(0, 120, 200, 220))
        val rebased = ApprovedTargetPolicy.rebaseApprovedToLive(listOf(moved), listOf(old))
        assertEquals(listOf(moved), rebased)
        assertTrue(ApprovedTargetPolicy.approvedActionableIndices(listOf(moved), rebased, longPress = false).isNotEmpty())

        val differentLabel = moved.copy(text = "删除", labelHint = "删除")
        val untouched = ApprovedTargetPolicy.rebaseApprovedToLive(listOf(differentLabel), listOf(old))
        assertEquals(listOf(old), untouched)
        assertTrue(ApprovedTargetPolicy.approvedActionableIndices(listOf(differentLabel), untouched, longPress = false).isEmpty())

        val ambiguous = ApprovedTargetPolicy.rebaseApprovedToLive(listOf(moved, moved.copy(bounds = ElementBounds(0, 300, 200, 400))), listOf(old))
        assertEquals(listOf(old), ambiguous)
    }
}
