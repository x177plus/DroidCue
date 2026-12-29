package dev.droidcue.app.data

import android.content.Context
import android.content.SharedPreferences
import dev.droidcue.app.i18n.UiText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val DEFAULT_MCP_PORT = 28765
private const val LEGACY_DEFAULT_MCP_PORT = 8765
private const val MCP_PORT_MIGRATED_KEY = "mcp_port_migrated_v2"
private const val CONFIRM_DEFAULTS_MIGRATED_KEY = "confirm_defaults_relaxed_v1"

data class AppSettings(
    val provider: String = "openai", // openai | anthropic | gemini
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini",
    val thinkingMode: String = "off", // off | auto
    val streaming: Boolean = true, // SSE streaming; off keeps one-shot JSON responses
    val confirmSend: Boolean = true,
    // Only absolutely dangerous actions (money/delete always, send by default) need confirmation.
    // Security/change prompts are opt-in (off by default) so ordinary app operations run directly.
    val confirmSecurity: Boolean = false,
    val confirmChange: Boolean = false,
    val confirmDelete: Boolean = true,
    val confirmMoney: Boolean = true,
    val voicePreferOffline: Boolean = true,
    val voiceEngine: String = "offline", // offline | system
    val retainTranscript: Boolean = true,
    val ocrEnabled: Boolean = true,
    val mcpPort: Int = DEFAULT_MCP_PORT,
    val mcpAllowLan: Boolean = false,
    val mcpQueueLimit: Int = 3, // 0 disables MCP busy-time queueing; clamped to 0..10
    val mcpEnabled: Boolean = false,
    val webEnabled: Boolean = false,
    val realtimeEnabled: Boolean = false, // experimental Gemini Live session, opt-in
    val realtimeModel: String = "", // no hard-coded default; official Live model names must be configured
    val realtimeModality: String = "AUDIO", // AUDIO | TEXT
    val lockCredentialType: String = "none", // none | pin | pattern
    val onboardingSeen: Boolean = false,
    val lastModelTest: String = "",
    val language: String = "system", // system | zh | en
)

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("droidcue_settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<AppSettings> = _state.asStateFlow()

    init {
        UiText.init(context)
        UiText.applySetting(_state.value.language)
    }

    private fun migrateDefaultPortIfNeeded(): Int {
        val stored = prefs.getInt("mcp_port", DEFAULT_MCP_PORT)
        if (prefs.getBoolean(MCP_PORT_MIGRATED_KEY, false)) return stored
        val next = if (stored == LEGACY_DEFAULT_MCP_PORT) DEFAULT_MCP_PORT else stored
        prefs.edit()
            .putInt("mcp_port", next)
            .putBoolean(MCP_PORT_MIGRATED_KEY, true)
            .apply()
        return next
    }

    private fun migrateConfirmDefaultsIfNeeded(): Pair<Boolean, Boolean> {
        val storedSecurity = prefs.getBoolean("confirm_security", true)
        val storedChange = prefs.getBoolean("confirm_change", true)
        if (prefs.getBoolean(CONFIRM_DEFAULTS_MIGRATED_KEY, false)) {
            return storedSecurity to storedChange
        }
        // One-time relaxation: only money/delete/send keep confirmation prompts; change/security
        // prompts become opt-in (users can re-enable them under 安全与保护).
        prefs.edit()
            .putBoolean("confirm_security", false)
            .putBoolean("confirm_change", false)
            .putBoolean(CONFIRM_DEFAULTS_MIGRATED_KEY, true)
            .apply()
        return false to false
    }

    private fun read(): AppSettings {
        val confirmDefaults = migrateConfirmDefaultsIfNeeded()
        return AppSettings(
        provider = prefs.getString("provider", "openai") ?: "openai",
        baseUrl = prefs.getString("base_url", "https://api.openai.com/v1") ?: "https://api.openai.com/v1",
        model = prefs.getString("model", "gpt-4o-mini") ?: "gpt-4o-mini",
        thinkingMode = prefs.getString("thinking_mode", "off") ?: "off",
        streaming = prefs.getBoolean("streaming", true),
        confirmSend = prefs.getBoolean("confirm_send", true),
        confirmSecurity = confirmDefaults.first,
        confirmChange = confirmDefaults.second,
        confirmDelete = prefs.getBoolean("confirm_delete", true),
        confirmMoney = prefs.getBoolean("confirm_money", true),
        voicePreferOffline = prefs.getBoolean("voice_prefer_offline", true),
        voiceEngine = prefs.getString("voice_engine", "offline") ?: "offline",
        retainTranscript = prefs.getBoolean("retain_transcript", true),
        ocrEnabled = prefs.getBoolean("ocr_enabled", true),
        mcpPort = migrateDefaultPortIfNeeded(),
        mcpAllowLan = prefs.getBoolean("mcp_allow_lan", false),
        mcpQueueLimit = prefs.getInt("mcp_queue_limit", 3).coerceIn(0, 10),
        mcpEnabled = prefs.getBoolean("mcp_enabled", false),
        webEnabled = prefs.getBoolean("web_enabled", false),
        realtimeEnabled = prefs.getBoolean("realtime_enabled", false),
        realtimeModel = prefs.getString("realtime_model", "") ?: "",
        realtimeModality = prefs.getString("realtime_modality", "AUDIO") ?: "AUDIO",
        lockCredentialType = prefs.getString("lock_credential_type", "none") ?: "none",
        onboardingSeen = prefs.getBoolean("onboarding_seen", false),
        lastModelTest = prefs.getString("last_model_test", "") ?: "",
        language = prefs.getString("language", "system") ?: "system",
        )
    }

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val updated = transform(_state.value)
        prefs.edit()
            .putString("provider", updated.provider)
            .putString("base_url", updated.baseUrl)
            .putString("model", updated.model)
            .putString("thinking_mode", updated.thinkingMode)
            .putBoolean("streaming", updated.streaming)
            .putBoolean("confirm_send", updated.confirmSend)
            .putBoolean("confirm_security", updated.confirmSecurity)
            .putBoolean("confirm_change", updated.confirmChange)
            .putBoolean("confirm_delete", updated.confirmDelete)
            .putBoolean("confirm_money", updated.confirmMoney)
            .putBoolean("voice_prefer_offline", updated.voicePreferOffline)
            .putString("voice_engine", updated.voiceEngine)
            .putBoolean("retain_transcript", updated.retainTranscript)
            .putBoolean("ocr_enabled", updated.ocrEnabled)
            .putInt("mcp_port", updated.mcpPort)
            .putBoolean("mcp_allow_lan", updated.mcpAllowLan)
            .putInt("mcp_queue_limit", updated.mcpQueueLimit.coerceIn(0, 10))
            .putBoolean("mcp_enabled", updated.mcpEnabled)
            .putBoolean("web_enabled", updated.webEnabled)
            .putBoolean("realtime_enabled", updated.realtimeEnabled)
            .putString("realtime_model", updated.realtimeModel)
            .putString("realtime_modality", updated.realtimeModality)
            .putString("lock_credential_type", updated.lockCredentialType)
            .putBoolean("onboarding_seen", updated.onboardingSeen)
            .putString("last_model_test", updated.lastModelTest)
            .putString("language", updated.language)
            .apply()
        _state.value = updated
        UiText.applySetting(updated.language)
        return updated
    }

    fun clearAll() {
        prefs.edit().clear().apply()
        _state.value = AppSettings()
        UiText.applySetting(_state.value.language)
    }

    companion object {
        val STOP_PHRASES_LONG = listOf("终止操作", "停止操作", "停止任务", "取消任务", "不要做了", "别做了", "结束任务")
        val STOP_PHRASES_SHORT = listOf("停下", "停", "取消")
        val STOP_PHRASES_ALL = STOP_PHRASES_LONG + STOP_PHRASES_SHORT
    }
}
