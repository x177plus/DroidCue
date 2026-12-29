package dev.droidcue.app

import dev.droidcue.app.accessibility.PatternLockBoundsPolicy
import dev.droidcue.app.ui.PatternGridPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PatternLockInputTest {

    @Test
    fun nestedPatternContainerAndWidgetSelectsInnerLockPatternView() {
        val candidates = listOf(
            PatternLockBoundsPolicy.Candidate(
                depth = 2,
                className = "android.widget.FrameLayout",
                viewId = "com.android.systemui:id/keyguard_pattern_root",
                left = 0,
                top = 400,
                right = 1080,
                bottom = 1500,
            ),
            PatternLockBoundsPolicy.Candidate(
                depth = 3,
                className = "com.android.keyguard.KeyguardPatternView",
                viewId = "com.android.systemui:id/keyguard_pattern_view",
                left = 40,
                top = 440,
                right = 1040,
                bottom = 1440,
            ),
            PatternLockBoundsPolicy.Candidate(
                depth = 4,
                className = "android.widget.LockPatternView",
                viewId = "com.android.systemui:id/lockPatternView",
                left = 170,
                top = 570,
                right = 910,
                bottom = 1310,
            ),
        )
        val chosen = PatternLockBoundsPolicy.select(candidates)
        assertEquals(4, chosen?.depth)
        assertEquals("android.widget.LockPatternView", chosen?.className)
        assertEquals(170, chosen?.left)
    }

    @Test
    fun singleVendorPatternClassWithoutExplicitWidgetTokensIsAccepted() {
        val chosen = PatternLockBoundsPolicy.select(
            listOf(
                PatternLockBoundsPolicy.Candidate(
                    depth = 1,
                    className = "com.huawei.keyguard.PatternSurface",
                    viewId = "",
                    left = 100,
                    top = 500,
                    right = 880,
                    bottom = 1280,
                ),
            ),
        )
        assertEquals("com.huawei.keyguard.PatternSurface", chosen?.className)
    }

    @Test
    fun ambiguousSameDepthPatternViewsFailClosed() {
        val chosen = PatternLockBoundsPolicy.select(
            listOf(
                PatternLockBoundsPolicy.Candidate(2, "android.widget.LockPatternView", "p1", 0, 0, 300, 300),
                PatternLockBoundsPolicy.Candidate(2, "android.widget.LockPatternView", "p2", 0, 400, 300, 700),
            ),
        )
        assertNull(chosen)
    }

    @Test
    fun invisibleInvalidPinAndSimNodesAreIgnored() {
        val chosen = PatternLockBoundsPolicy.select(
            listOf(
                PatternLockBoundsPolicy.Candidate(1, "android.widget.LockPatternView", "p", 0, 0, 300, 300, visible = false),
                PatternLockBoundsPolicy.Candidate(1, "android.widget.LockPatternView", "p", 0, 0, 0, 300),
                PatternLockBoundsPolicy.Candidate(1, "android.widget.PinView", "pin_view", 0, 0, 300, 300),
                PatternLockBoundsPolicy.Candidate(1, "android.widget.LockPatternView", "sim_pin_pattern", 0, 0, 300, 300),
            ),
        )
        assertNull(chosen)
    }

    @Test
    fun gridCentersAndCellHitTestingMatchEachOther() {
        val size = 300f
        assertEquals(PatternGridPolicy.Point(50f, 50f), PatternGridPolicy.nodePoint(0, size))
        assertEquals(PatternGridPolicy.Point(150f, 150f), PatternGridPolicy.nodePoint(4, size))
        assertEquals(PatternGridPolicy.Point(250f, 250f), PatternGridPolicy.nodePoint(8, size))

        assertEquals(0, PatternGridPolicy.hitNode(5f, 5f, size))
        assertEquals(2, PatternGridPolicy.hitNode(295f, 10f, size))
        assertEquals(4, PatternGridPolicy.hitNode(150f, 150f, size))
        assertEquals(8, PatternGridPolicy.hitNode(299f, 299f, size))
        assertNull(PatternGridPolicy.hitNode(-1f, 10f, size))
        assertNull(PatternGridPolicy.hitNode(10f, 300f, size))
        assertNull(PatternGridPolicy.hitNode(10f, 10f, 0f))
    }

    @Test
    fun appendNodeAddsCrossedMidpointAndRejectsDuplicates() {
        val selected = mutableListOf<Int>()
        assertTrue(PatternGridPolicy.appendNode(selected, 0))
        assertEquals(listOf(0), selected)
        assertTrue(PatternGridPolicy.appendNode(selected, 8))
        assertEquals(listOf(0, 4, 8), selected)
        assertFalse(PatternGridPolicy.appendNode(selected, 4))
        assertFalse(PatternGridPolicy.appendNode(selected, 9))
        assertFalse(PatternGridPolicy.appendNode(selected, -1))

        val row = mutableListOf<Int>()
        PatternGridPolicy.appendNode(row, 0)
        PatternGridPolicy.appendNode(row, 2)
        assertEquals(listOf(0, 1, 2), row)
    }
}
