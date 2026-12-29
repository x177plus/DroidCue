package dev.droidcue.app

import android.app.Application
import android.content.Context
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.mcp.McpState
import dev.droidcue.app.web.WebConsoleState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsPortMigrationTest {
    @Test
    fun defaultMcpAndWebPortsUseLessCommonPair() {
        val app = RuntimeEnvironment.getApplication()
        val store = SettingsStore(app)
        store.clearAll()
        assertEquals(28765, AppSettings().mcpPort)
        assertEquals(28765, store.state.value.mcpPort)
        assertEquals(28765, McpState().port)
        assertEquals(28766, WebConsoleState().port)
        store.clearAll()
    }

    @Test
    fun legacyDefaultPortMigratesToNewDefaultOnce() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("droidcue_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().putInt("mcp_port", 8765).commit()
        val store = SettingsStore(app)
        assertEquals(28765, store.state.value.mcpPort)
        assertEquals(28765, prefs.getInt("mcp_port", -1))
        val reopened = SettingsStore(app)
        assertEquals(28765, reopened.state.value.mcpPort)
        prefs.edit().clear().commit()
    }

    @Test
    fun customPortIsPreservedDuringMigration() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("droidcue_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().putInt("mcp_port", 30001).commit()
        val store = SettingsStore(app)
        assertEquals(30001, store.state.value.mcpPort)
        prefs.edit().clear().commit()
    }
}
