package dev.droidcue.app

import android.app.Application
import dev.droidcue.app.i18n.UiText
import dev.droidcue.app.service.NotificationHelper

class DroidCueApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        UiText.init(this)
        NotificationHelper.createChannels(this)
        container = AppContainer(this)
        runCatching { container.scheduler.rescheduleAll() }
        // If the process was recreated while MCP was marked enabled, mark it off until the user re-enables it.
        if (container.settingsStore.state.value.mcpEnabled && !container.mcpServer.state.value.running) {
            container.settingsStore.update { it.copy(mcpEnabled = false) }
        }
        if (container.settingsStore.state.value.webEnabled && !container.webConsoleServer.state.value.running) {
            container.settingsStore.update { it.copy(webEnabled = false) }
        }
    }

    companion object {
        lateinit var instance: DroidCueApp
            private set

        val container: AppContainer
            get() = instance.container
    }
}
