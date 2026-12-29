package dev.droidcue.app

import dev.droidcue.app.accessibility.orientSnapshotSize
import org.junit.Assert.assertEquals
import org.junit.Test

class SnapshotOrientationTest {
    @Test
    fun swapsDimensionsWhenScreenshotOrientationDiffersFromDisplayMetrics() {
        assertEquals(2388 to 1080, orientSnapshotSize(1080, 2388, 768, 347))
        assertEquals(1080 to 2388, orientSnapshotSize(2388, 1080, 347, 768))
    }

    @Test
    fun keepsDimensionsWhenOrientationMatchesOrScreenshotIsAbsent() {
        assertEquals(1080 to 2388, orientSnapshotSize(1080, 2388, 463, 1024))
        assertEquals(1080 to 2388, orientSnapshotSize(1080, 2388, 0, 0))
    }
}
