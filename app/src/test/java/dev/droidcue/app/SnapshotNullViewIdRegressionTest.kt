package dev.droidcue.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.safety.FieldScanState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression for the v0.15.25 device crash: Android 12 returns null from
 * AccessibilityNodeInfo.getViewIdResourceName() for nodes without a resource id. The platform
 * null used to reach ScreenAccessPolicy.isSensitiveField via a non-null Kotlin parameter and
 * threw NullPointerException, which broke every captureSnapshot (web /api/screen/frame 500,
 * all visual/screen-reading tasks internal_error).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SnapshotNullViewIdRegressionTest {

    companion object {
        private var securityProviderNames: Set<String> = emptySet()

        @org.junit.BeforeClass
        @JvmStatic
        fun captureSecurityProviders() {
            securityProviderNames = java.security.Security.getProviders().map { it.name }.toSet()
        }

        @org.junit.AfterClass
        @JvmStatic
        fun restoreSecurityProviders() {
            java.security.Security.getProviders()
                .map { it.name }
                .filter { it !in securityProviderNames }
                .forEach { java.security.Security.removeProvider(it) }
        }
    }

    @Test
    fun collectElementsAcceptsNullViewIdForPlainAndEditableNodes() {
        val service = Robolectric.buildService(DroidCueAccessibilityService::class.java).create().get()
        try {
            val textNode = AccessibilityNodeInfo.obtain().apply {
                text = "设置"
                contentDescription = ""
                isVisibleToUser = true
                isEnabled = true
                isClickable = true
                className = "android.widget.TextView"
                packageName = "com.android.settings"
                viewIdResourceName = null
                setBoundsInScreen(Rect(10, 10, 90, 90))
            }
            val editableNode = AccessibilityNodeInfo.obtain().apply {
                text = "搜索"
                contentDescription = ""
                isVisibleToUser = true
                isEnabled = true
                isEditable = true
                className = "android.widget.EditText"
                packageName = "com.android.settings"
                viewIdResourceName = null
                setBoundsInScreen(Rect(10, 100, 90, 190))
            }
            val out = mutableListOf<ScreenElement>()
            var sensitive = false
            val complete = service.collectElements(
                textNode, 0, false, out, { sensitive = true }, 0, intArrayOf(0),
                "id=1|title=Main|class=MainActivity",
            )
            assertTrue("non-editable node without viewId must not fail the tree", complete)
            assertFalse(sensitive)
            assertEquals("", out.single().viewId)

            val out2 = mutableListOf<ScreenElement>()
            val complete2 = service.collectElements(
                editableNode, 0, false, out2, { sensitive = true }, 0, intArrayOf(0),
                "id=1|title=Main|class=MainActivity",
            )
            assertTrue("editable node without viewId must not crash sensitive-field check", complete2)
            assertFalse(sensitive)
            assertEquals("", out2.single().viewId)
        } finally {
            if (DroidCueAccessibilityService.instance === service) {
                DroidCueAccessibilityService.setInstanceForTest(null)
            }
        }
    }

    @Test
    fun sensitiveScanAcceptsNullViewIdAndStillDetectsSensitiveHints() {
        val service = Robolectric.buildService(DroidCueAccessibilityService::class.java).create().get()
        val plain = AccessibilityNodeInfo.obtain().apply {
            text = "搜索"
            contentDescription = ""
            isVisibleToUser = true
            isEnabled = true
            isEditable = true
            className = "android.widget.EditText"
            packageName = "com.android.settings"
            viewIdResourceName = null
        }
        assertEquals(
            FieldScanState.CLEAN,
            service.containsSensitiveField(plain, 0, intArrayOf(0)),
        )
        val sensitive = AccessibilityNodeInfo.obtain().apply {
            text = "请输入验证码"
            contentDescription = ""
            isVisibleToUser = true
            isEnabled = true
            isEditable = true
            className = "android.widget.EditText"
            packageName = "com.android.settings"
            viewIdResourceName = null
        }
        assertEquals(
            FieldScanState.SENSITIVE,
            service.containsSensitiveField(sensitive, 0, intArrayOf(0)),
        )
    }
}
