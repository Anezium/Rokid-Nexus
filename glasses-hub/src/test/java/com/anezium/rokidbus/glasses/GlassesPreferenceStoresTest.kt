package com.anezium.rokidbus.glasses

import android.content.Context
import android.os.Looper
import com.anezium.rokidbus.glasses.input.LauncherBackend
import com.anezium.rokidbus.glasses.input.LauncherBackendSelection
import com.anezium.rokidbus.shared.PageTextSize
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
@LooperMode(LooperMode.Mode.PAUSED)
class GlassesPreferenceStoresTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun reset() {
        context.getSharedPreferences("glasses_wifi_ownership", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(HudTopInset.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `platform form-factor preference persists on glasses`() {
        ActivityPresentationSettings.setAlwaysExpanded(context, false)
        assertFalse(ActivityPresentationSettings.alwaysExpanded(context))

        ActivityPresentationSettings.setAlwaysExpanded(context, true)
        assertTrue(ActivityPresentationSettings.alwaysExpanded(context))
    }

    @Test
    fun `lease survives a new store instance`() {
        val lease = GlassesWifiLease("camera-1", nexusEnabledWifi = true, acquiredAtMillis = 123L)
        GlassesWifiLeaseStore(context).write(lease)

        assertEquals(lease, GlassesWifiLeaseStore(context).read())
    }

    @Test
    fun `clear removes all durable lease evidence`() {
        val store = GlassesWifiLeaseStore(context)
        store.write(GlassesWifiLease("camera-1", nexusEnabledWifi = true, acquiredAtMillis = 123L))

        store.clear()

        assertNull(GlassesWifiLeaseStore(context).read())
    }

    @Test
    fun `the last announced bundle and the phone's choice survive a reboot apart from the glasses' choice`() {
        assertNull(ActivityPresentationSettings.announcedLauncherBundle(context))
        val switches = mutableListOf<LauncherBackend>()
        LauncherBackendSelection(ActivityPresentationSettings.backendStore(context), { switches += it }, LauncherBackend.SESSION)
            .onPhoneAnnounced(null, 1)
        assertEquals(listOf(LauncherBackend.SESSION), switches)

        // A new process reads the same preferences before any phone connects.
        val rebooted = LauncherBackendSelection(ActivityPresentationSettings.backendStore(context), {}, LauncherBackend.SESSION)
        assertEquals(LauncherBackend.SESSION, rebooted.current())
        assertEquals(1, ActivityPresentationSettings.announcedLauncherBundle(context))
        assertNull(ActivityPresentationSettings.phoneLauncherBackend(context))

        rebooted.onPhoneAnnounced("legacy", 1)
        assertEquals("LEGACY", ActivityPresentationSettings.phoneLauncherBackend(context))
        assertEquals(LauncherBackend.LEGACY, rebooted.current())
        // The glasses' own stored choice is untouched by the phone's.
        assertNull(ActivityPresentationSettings.launcherBackend(context))
    }

    @Test
    fun `defaults to normal and keeps what the phone announced`() {
        assertEquals(PageTextSize.NORMAL, HudTextSize.current(context))

        HudTextSize.set(context, PageTextSize.LARGE)

        assertEquals(PageTextSize.LARGE, HudTextSize.current(context))
    }

    @Test
    fun `garbage in the store reads as normal`() {
        context.getSharedPreferences(HudTopInset.PREFS, Context.MODE_PRIVATE).edit().putInt("page_text_size", 3).commit()

        assertEquals(PageTextSize.NORMAL, HudTextSize.current(context))
    }

    @Test
    fun `observers get the current size then each change once`() {
        HudTextSize.set(context, PageTextSize.LARGE)
        val seen = mutableListOf<PageTextSize>()
        val unsubscribe = HudTextSize.observe(context) { seen += it }
        shadowOf(Looper.getMainLooper()).idle()

        HudTextSize.set(context, PageTextSize.LARGE)
        HudTextSize.set(context, PageTextSize.NORMAL)
        unsubscribe()
        HudTextSize.set(context, PageTextSize.LARGE)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(PageTextSize.LARGE, PageTextSize.NORMAL), seen)
    }
}
