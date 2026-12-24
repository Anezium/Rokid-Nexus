package com.anezium.rokidbus.phone

import android.content.Context
import com.anezium.rokidbus.shared.PageTextSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class PhonePreferenceStoresTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPreferences() {
        context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `takeover is on by default and persists the last flip`() {
        val store = AssistantTakeoverStore(context)

        assertTrue(store.isEnabled())
        store.setEnabled(false)
        assertFalse(AssistantTakeoverStore(context).isEnabled())
        store.setEnabled(true)
        assertTrue(AssistantTakeoverStore(context).isEnabled())
    }

    @Test
    fun `journal follows persisted developer mode changes`() {
        val store = DeveloperModeStore(context)
        val journal = PluginBusJournal().apply { enabled.set(true) }

        val subscription = bindDeveloperModeToJournal(store, journal)
        assertFalse(store.isEnabled())
        assertFalse(journal.enabled.get())

        store.setEnabled(true)
        assertTrue(journal.enabled.get())

        store.setEnabled(false)
        assertFalse(journal.enabled.get())
        subscription.close()
    }

    @Test
    fun `both controls are offered until someone turns one off`() {
        val store = GlassesControlsVisibilityStore(context)

        assertTrue(store.isRemoteVisible())
        assertTrue(store.isNativeAppsVisible())
        assertTrue(store.isSectionVisible())
    }

    @Test
    fun `each switch only governs its own card`() {
        val store = GlassesControlsVisibilityStore(context)

        store.setRemoteVisible(false)

        assertFalse(store.isRemoteVisible())
        assertTrue(store.isNativeAppsVisible())
        assertTrue(store.isSectionVisible())
    }

    @Test
    fun `the section disappears once every card is hidden`() {
        val store = GlassesControlsVisibilityStore(context)

        store.setRemoteVisible(false)
        store.setNativeAppsVisible(false)
        assertTrue(store.isSectionVisible())

        store.setFilesVisible(false)
        assertFalse(store.isSectionVisible())
    }

    @Test
    fun `a hidden card comes back`() {
        val store = GlassesControlsVisibilityStore(context)

        store.setNativeAppsVisible(false)
        store.setNativeAppsVisible(true)

        assertTrue(store.isNativeAppsVisible())
        assertTrue(store.isSectionVisible())
    }

    @Test
    fun `auto repair is on by default and persists owner changes`() {
        val store = GlassesRepairSettingsStore(context)

        assertTrue(store.isAutoRepairEnabled())
        store.setAutoRepairEnabled(false)
        assertFalse(GlassesRepairSettingsStore(context).isAutoRepairEnabled())
        store.setAutoRepairEnabled(true)
        assertTrue(GlassesRepairSettingsStore(context).isAutoRepairEnabled())
    }

    @Test
    fun `always expanded is off by default and persists wearer changes`() {
        val settings = PhoneActivityPresentationSettings(context)

        assertFalse(settings.isAlwaysExpanded())
        settings.setAlwaysExpanded(true)
        assertTrue(PhoneActivityPresentationSettings(context).isAlwaysExpanded())
        settings.setAlwaysExpanded(false)
        assertFalse(PhoneActivityPresentationSettings(context).isAlwaysExpanded())
    }

    @Test
    fun `toggle defaults off and settings and statuses round trip with notifications`() {
        val store = PhoneAudioRelayStore(context)
        assertFalse(store.isEnabled())
        assertEquals(PhoneAudioRelayStatus.OFF, store.status())
        var calls = 0
        val subscription = store.addChangeListener { calls++ }
        store.setEnabled(true)
        assertTrue(PhoneAudioRelayStore(context).isEnabled())
        PhoneAudioRelayStatus.entries.forEach { status ->
            store.setStatus(status)
            assertEquals(status, PhoneAudioRelayStore(context).status())
        }
        store.setEnabled(false)
        assertEquals(PhoneAudioRelayStatus.OFF, store.status())
        assertTrue(calls > 0)
        subscription.close()
        val previous = calls
        store.setEnabled(true)
        assertEquals(previous, calls)
    }

    @Test
    fun `hud top inset defaults clamps and persists wearer changes`() {
        val store = PhoneHudPositionStore(context)

        assertEquals(0, store.hudTopInsetDp())
        context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("hud_top_inset_dp", "garbage")
            .commit()
        assertEquals(0, store.hudTopInsetDp())
        assertEquals(
            0,
            context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
                .getInt("hud_top_inset_dp", -1),
        )
        store.setHudTopInsetDp(100)
        assertEquals(100, PhoneHudPositionStore(context).hudTopInsetDp())
        store.setHudTopInsetDp(500)
        assertEquals(120, PhoneHudPositionStore(context).hudTopInsetDp())
        store.setHudTopInsetDp(-1)
        assertEquals(0, PhoneHudPositionStore(context).hudTopInsetDp())
    }

    @Test
    fun `hud position auto defaults on and persists wearer changes`() {
        val preferences = context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
        val store = PhoneHudPositionStore(context)

        assertTrue(store.hudPositionAuto())
        preferences.edit().putString("hud_position_auto", "garbage").commit()
        assertTrue(store.hudPositionAuto())
        assertTrue(preferences.getBoolean("hud_position_auto", false))

        store.setHudPositionAuto(false)
        assertFalse(PhoneHudPositionStore(context).hudPositionAuto())
        store.setHudPositionAuto(true)
        assertTrue(PhoneHudPositionStore(context).hudPositionAuto())
    }

    @Test
    fun `page text size defaults to normal and persists wearer changes`() {
        val preferences = context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
        val store = PhoneHudPositionStore(context)

        assertEquals(PageTextSize.NORMAL, store.pageTextSize())
        preferences.edit().putInt("page_text_size", 3).commit()
        assertEquals(PageTextSize.NORMAL, store.pageTextSize())
        assertEquals("normal", preferences.getString("page_text_size", null))
        preferences.edit().putString("page_text_size", "huge").commit()
        assertEquals(PageTextSize.NORMAL, store.pageTextSize())
        assertEquals("normal", preferences.getString("page_text_size", null))

        store.setPageTextSize(PageTextSize.LARGE)
        assertEquals(PageTextSize.LARGE, PhoneHudPositionStore(context).pageTextSize())
        store.setPageTextSize(PageTextSize.XLARGE)
        assertEquals(PageTextSize.XLARGE, PhoneHudPositionStore(context).pageTextSize())
        store.setPageTextSize(PageTextSize.NORMAL)
        assertEquals(PageTextSize.NORMAL, PhoneHudPositionStore(context).pageTextSize())
    }

    @Test
    fun `rate defaults clamps and persists`() {
        val store = PhoneTtsSettingsStore(context)

        assertEquals(1.0f, store.speechRate())
        store.setSpeechRate(0.25f)
        assertEquals(0.5f, PhoneTtsSettingsStore(context).speechRate())
        store.setSpeechRate(2.5f)
        assertEquals(2.0f, PhoneTtsSettingsStore(context).speechRate())
        store.setSpeechRate(Float.NaN)
        assertEquals(1.0f, PhoneTtsSettingsStore(context).speechRate())
    }

    @Test
    fun `voice name persists and null restores engine default`() {
        val store = PhoneTtsSettingsStore(context)

        assertNull(store.voiceName())
        store.setVoiceName("engine.voice.id")
        assertEquals("engine.voice.id", PhoneTtsSettingsStore(context).voiceName())
        store.setVoiceName(null)
        assertNull(PhoneTtsSettingsStore(context).voiceName())
    }

    @Test
    fun `speech language persists independently and returning to phone clears the voice`() {
        val store = PhoneTtsSettingsStore(context)
        assertEquals(Locale.FRANCE, store.speechLocale(Locale.FRANCE))
        store.setVoiceName("french.voice")

        store.setLanguageTag("ru-ru")

        val restored = PhoneTtsSettingsStore(context)
        assertEquals("ru-RU", restored.languageTag())
        assertEquals(Locale.forLanguageTag("ru-RU"), restored.speechLocale(Locale.FRANCE))
        assertNull(restored.voiceName())
        restored.setVoiceName("russian.voice")
        restored.setLanguageTag("ru-RU")
        assertEquals("russian.voice", restored.voiceName())

        restored.setLanguageTag(null)

        assertNull(store.languageTag())
        assertNull(store.voiceName())
        assertEquals(Locale.FRANCE, store.speechLocale(Locale.FRANCE))
    }

    @Test
    fun `invalid or undefined stored language falls back to phone`() {
        val store = PhoneTtsSettingsStore(context)
        listOf("", "und", "ru_RU", "not a language").forEach { tag ->
            context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
                .edit().putString(PhoneTtsSettingsStore.KEY_LANGUAGE_TAG, tag).commit()
            assertNull(store.languageTag())
            assertEquals(Locale.FRANCE, store.speechLocale(Locale.FRANCE))
        }
    }

    @Test
    fun `stored glasses only mode is ignored`() {
        context.getSharedPreferences(NexusPhoneState.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LEGACY_OUTPUT_MODE_KEY, "glasses")
            .commit()

        val store = PhoneTtsSettingsStore(context)

        assertEquals(PhoneTtsSettingsStore.DEFAULT_SPEECH_RATE, store.speechRate())
        store.setVoiceName("engine.voice.id")
        assertEquals("engine.voice.id", PhoneTtsSettingsStore(context).voiceName())
    }

    private companion object {
        const val LEGACY_OUTPUT_MODE_KEY = "phone_tts_output_mode"
    }
}
