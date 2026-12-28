package com.anezium.rokidbus.plugin.nav

import android.Manifest
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.TextView
import com.anezium.rokidbus.client.ui.NexusUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Location is asked for when the wearer taps Start, and only that tap starts a journey. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
@LooperMode(LooperMode.Mode.PAUSED)
class NavJourneyPanelTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun `granting location from the permission row does not start a selected journey`() = withPanel { panel ->
        val label = findText(panel, "Precise location")!!
        assertTrue((label.parent.parent as View).performClick())
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        panel.permissionResult()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `granting location after Start resumes that explicit journey request`() = withPanel { panel ->
        assertTrue(findText(panel, "Start walking")!!.performClick())
        assertNull(shadowOf(app).nextStartedService)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        panel.permissionResult()
        val started = shadowOf(app).nextStartedService!!
        assertEquals(NavJourneyService.ACTION_START, started.action)
        assertEquals("Selected place", started.getStringExtra(NavJourneyService.EXTRA_NAME))
    }

    @Test
    fun `transit selection requests permission then starts one transit plan`() = withPanel { panel ->
        val transit = findText(panel, "Transit") as RadioButton
        val tint = requireNotNull(transit.buttonTintList)
        assertEquals(NexusUi.GREEN, tint.getColorForState(intArrayOf(android.R.attr.state_checked), 0))
        assertEquals(NexusUi.INK3, tint.defaultColor)
        assertTrue((transit.layoutParams as ViewGroup.MarginLayoutParams).marginEnd > 0)
        assertTrue(transit.performClick())
        assertTrue(findText(panel, "Plan transit")!!.performClick())
        assertNull(shadowOf(app).nextStartedService)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        panel.permissionResult()
        assertEquals("TRANSIT", shadowOf(app).nextStartedService!!.getStringExtra(NavJourneyService.EXTRA_MODE))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `itinerary rows choose only the displayed request and reject stale taps`() = withPanel { panel ->
        val first = metroPlan()
        val second = metroPlan(metroFixture().replace("M2", "M3"))
        var selected: NavItinerary? = null
        try {
            NavState.choices = NavChoices(listOf(first, second)) { selected = it }
            panel.refresh()
            val column = findText(panel, first.summary)!!.parent as View
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, column.layoutParams.width)
            val old = column.parent as View
            assertTrue((old.layoutParams as ViewGroup.MarginLayoutParams).topMargin > 0)
            assertTrue((findText(panel, second.summary)!!.parent.parent as View).performClick())
            assertEquals(second, selected)
            NavState.choices = null
            old.performClick()
            assertEquals(second, selected)
        } finally {
            NavState.choices = null
        }
    }

    @Test
    fun boardingCardSeparatesCurrentLegAndDestination() = withPanel { panel ->
        val runtime = NavRuntime(app)
        NavControl.attachJourney(runtime) {}
        try {
            val plan = metroPlan()
            NavState.journey = NavRouteSnapshot(plan.legs[1].route, itinerary = plan, legIndex = 1, quality = RouteQuality.TRACKING)
            panel.refresh()
            assertTrue(findText(panel, "Board M2") != null)
            assertEquals(View.GONE, findText(panel, "LEFT")!!.visibility)
            assertTrue(findText(panel, "To Central · Leg 2/5 · Final destination Park") != null)
            NavState.journey = NavState.journey!!.copy(riding = true)
            panel.refresh()
            assertTrue(findText(panel, "2 stops") != null)
            NavState.journey = NavRouteSnapshot(plan.legs.last().route, itinerary = plan, legIndex = plan.legs.lastIndex)
            panel.refresh()
            assertTrue(findText(panel, "To Park · Leg 5/5") != null)
        } finally {
            runtime.shutdown()
            NavControl.detachJourney(runtime)
            NavState.journey = null
        }
    }

    private fun withPanel(check: (NavJourneyPanel) -> Unit) {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val controller = Robolectric.buildActivity(NavSettingsActivity::class.java).create()
        try {
            val panel = ReflectionHelpers.getField<NavJourneyPanel>(controller.get(), "journeyPanel")
            ReflectionHelpers.setField(panel, "destination", NavDestination("Selected place", GeoPoint(48.001, 2.0)))
            panel.refresh()
            check(panel)
        } finally {
            controller.destroy()
        }
    }

    private fun findText(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findText(view.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }
}
