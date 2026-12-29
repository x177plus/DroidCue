package dev.droidcue.app

import android.app.Application
import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.SettingsStore
import dev.droidcue.app.i18n.UiText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LanguageSettingTest {
    @After
    fun tearDown() {
        UiText.applySetting(UiText.MODE_SYSTEM, Locale.getDefault())
    }

    @Test
    fun defaultLanguageSettingIsSystem() {
        val app = RuntimeEnvironment.getApplication()
        val store = SettingsStore(app)
        store.clearAll()
        assertEquals("system", AppSettings().language)
        assertEquals("system", store.state.value.language)
    }

    @Test
    fun systemModeResolvesFromSystemLocale() {
        UiText.applySetting(UiText.MODE_SYSTEM, Locale.SIMPLIFIED_CHINESE)
        assertEquals(UiText.MODE_ZH, UiText.effective.value)
        UiText.applySetting(UiText.MODE_SYSTEM, Locale.ENGLISH)
        assertEquals(UiText.MODE_EN, UiText.effective.value)
    }

    @Test
    fun languageUpdatePersistsAndTranslatesStaticAndTemplateStrings() {
        val app = RuntimeEnvironment.getApplication()
        val store = SettingsStore(app)
        store.clearAll()
        store.update { it.copy(language = "en") }
        assertTrue(UiText.isEnglish())
        assertEquals("Settings & Self-Check", UiText.translate("设置与自检"))
        assertEquals("Self-check 7/7 · All available", UiText.translate("自检 7/7 · 全部可用"))
        assertEquals("Language", UiText.translate("语言"))
        assertEquals("Follow system", UiText.translate("跟随系统"))
        assertEquals("Version Updates", UiText.translate("版本更新"))
        assertEquals("Current version: v0.1.0", UiText.translate("当前版本：v0.1.0"))
        assertEquals("New version available: v0.2.0", UiText.translate("发现新版本 v0.2.0"))
        assertEquals(
            "Failed to check for updates: network error (timeout)",
            UiText.translate("检查更新失败：网络错误（timeout）"),
        )
        assertEquals(
            "Saved clip: 晨间 (3 steps)",
            UiText.translate("已保存片段：晨间（3 步）"),
        )
        assertEquals(
            "Failed to load workflow list; current data generation is unavailable: busy. Please try loading again.",
            UiText.translate("流程列表加载失败，当前数据代次不可用：busy。请重试加载。"),
        )
        assertEquals(
            "Source: record r1. Runs immediately without creating or enabling scheduled automation or modifying the workflow template; each round still goes through safety checks and confirmation.",
            UiText.translate("来源：记录 r1。立即执行，不创建或启用定时自动化，也不修改流程模板；每轮仍经过安全校验与确认。"),
        )
        assertEquals(
            "Convert to automation (3 steps)",
            UiText.translate("转为自动化（3 步）"),
        )

        val reopened = SettingsStore(app)
        assertEquals("en", reopened.state.value.language)
        assertTrue(UiText.isEnglish())

        reopened.update { it.copy(language = "zh") }
        assertFalse(UiText.isEnglish())
        assertEquals("设置与自检", UiText.translate("设置与自检"))
        reopened.clearAll()
    }
}
