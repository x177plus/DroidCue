package dev.droidcue.app.i18n

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * In-app UI localization (Simplified Chinese + English).
 *
 * The app historically ships Chinese string literals in Compose UI code. This object keeps a
 * runtime catalog (assets/i18n/en.json) that maps those literals to English, plus placeholder
 * templates for interpolated strings. The custom Text composable and ViewModel/UI helpers route
 * display strings through [translate] while the effective language is English.
 */
object UiText {
    const val MODE_SYSTEM = "system"
    const val MODE_ZH = "zh"
    const val MODE_EN = "en"

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, String>()
    @Volatile private var exact: Map<String, String> = emptyMap()
    @Volatile private var templates: List<Template> = emptyList()
    @Volatile private var loaded = false
    @Volatile private var mode: String = MODE_SYSTEM

    private val _effective = MutableStateFlow(MODE_ZH)
    /** Effective language tag ("zh" or "en"), observable by Compose. */
    val effective: StateFlow<String> = _effective.asStateFlow()

    data class Template(val regex: Pattern, val english: String)

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching {
                val raw = context.applicationContext.assets.open("i18n/en.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = json.parseToJsonElement(raw).jsonObject
                val staticMap = root["static"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap()
                val rawTemplates = root["templates"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap()
                exact = staticMap
                templates = rawTemplates.entries
                    .filter { it.key.contains("{}") }
                    .sortedByDescending { it.key.length }
                    .mapNotNull { (zh, en) ->
                        val parts = zh.split("{}")
                        val regex = buildString {
                            append("^")
                            parts.forEachIndexed { index, part ->
                                append(Pattern.quote(part))
                                if (index < parts.size - 1) append("(.*?)")
                            }
                            append("$")
                        }
                        runCatching { Template(Pattern.compile(regex, Pattern.DOTALL), en) }.getOrNull()
                    }
            }
            loaded = true
        }
        applySetting(mode, Locale.getDefault())
    }

    /** Apply the persisted setting ("system" / "zh" / "en"); "system" follows the device locale. */
    fun applySetting(setting: String, systemLocale: Locale = Locale.getDefault()) {
        val normalized = when (setting.trim().lowercase(Locale.ROOT)) {
            MODE_ZH, "zh-cn", "zh-hans" -> MODE_ZH
            MODE_EN, "en-us", "en-gb" -> MODE_EN
            else -> MODE_SYSTEM
        }
        mode = normalized
        val resolved = when (normalized) {
            MODE_ZH -> MODE_ZH
            MODE_EN -> MODE_EN
            else -> if (systemLocale.language.equals("zh", ignoreCase = true)) MODE_ZH else MODE_EN
        }
        if (_effective.value != resolved) {
            cache.clear()
            _effective.value = resolved
        }
    }

    fun currentSetting(): String = mode

    fun isEnglish(): Boolean = _effective.value == MODE_EN

    fun locale(): Locale = if (isEnglish()) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE

    /** Translate a display string. Exact static entries win; then placeholder templates; else unchanged. */
    fun translate(text: String): String {
        if (text.isEmpty() || !isEnglish()) return text
        cache[text]?.let { return it }
        exact[text]?.let {
            cache[text] = it
            return it
        }
        for (template in templates) {
            val matcher = template.regex.matcher(text)
            if (matcher.matches()) {
                var out = template.english
                var group = 1
                while (group <= matcher.groupCount()) {
                    val value = matcher.group(group).orEmpty()
                    out = out.replaceFirst("{}", value)
                    group++
                }
                cache[text] = out
                return out
            }
        }
        return text
    }

    /** Pick the localized variant when strings are authored inline. */
    fun pick(zh: String, en: String): String = if (isEnglish()) en else zh
}
