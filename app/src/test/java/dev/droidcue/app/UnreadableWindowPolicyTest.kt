package dev.droidcue.app

import dev.droidcue.app.accessibility.UnreadableWindowPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnreadableWindowPolicyTest {
    @Test
    fun rootlessBackgroundWindowDoesNotPoisonReadableForeground() {
        assertFalse(UnreadableWindowPolicy.rootlessForegroundIsFatal(active = false, focused = false))
        assertFalse(UnreadableWindowPolicy.rootlessBackgroundIsFatal(readableWindows = 1, rootlessBackgroundWindows = 1))
    }

    @Test
    fun rootlessActiveOrFocusedWindowAlwaysFailsClosed() {
        assertTrue(UnreadableWindowPolicy.rootlessForegroundIsFatal(active = true, focused = false))
        assertTrue(UnreadableWindowPolicy.rootlessForegroundIsFatal(active = false, focused = true))
    }

    @Test
    fun rootlessBackgroundWithoutReadableWindowFailsClosed() {
        assertTrue(UnreadableWindowPolicy.rootlessBackgroundIsFatal(readableWindows = 0, rootlessBackgroundWindows = 1))
    }

    @Test
    fun noRootlessBackgroundNeverFailsClosed() {
        assertFalse(UnreadableWindowPolicy.rootlessBackgroundIsFatal(readableWindows = 0, rootlessBackgroundWindows = 0))
    }
}
