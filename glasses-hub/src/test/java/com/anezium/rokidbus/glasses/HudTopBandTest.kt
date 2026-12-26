package com.anezium.rokidbus.glasses

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.WindowManager
import android.view.View
import android.widget.FrameLayout
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.shared.ActivitySurfaceContent
import com.anezium.rokidbus.shared.NoticeSurfaceContent
import com.anezium.rokidbus.shared.PinSurfaceContent
import com.anezium.rokidbus.shared.PinSurfacePosition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The pin, the islands and the notice band through their real windows, on the 480x640 display. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w320dp-h427dp-hdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HudTopBandTest {
    @Test
    fun launcherCentersTopRightPinUntilClosed() {
        pin("MIC · CAM")
        fun layout() = pinView().layoutParams as android.view.WindowManager.LayoutParams
        try {
            HudTopBand.launcherShown = true
            assertTrue(HudTopBand.pinYields(PinSurfacePosition.TOP_LEFT))
            assertFalse(HudTopBand.pinYields(PinSurfacePosition.BOTTOM_LEFT))
            assertFalse(HudTopBand.pinYields(PinSurfacePosition.BOTTOM_RIGHT))
            assertFalse(HudTopBand.islandYields(PinSurfacePosition.TOP_RIGHT, flaring = false, guided = true))
            assertEquals(View.VISIBLE, pinView().visibility)
            assertEquals(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, layout().gravity)
            assertEquals(0, layout().x)
            notice("Hello")
            assertEquals(View.INVISIBLE, pinView().visibility)
            notice(null)
            assertEquals(View.VISIBLE, pinView().visibility)
        } finally {
            HudTopBand.launcherShown = false
        }
        assertEquals(android.view.Gravity.TOP or android.view.Gravity.END, layout().gravity)
    }

    @Test
    fun visionStaysAboveNoticesAndActivitiesUntilTheMicPinIsRestored() {
        val state = field(PinController, "state") as PinStateMachine
        val content = PinSurfaceContent("MIC · CAM", emptyList(), PinSurfacePosition.TOP_RIGHT, 5000)
        state.show("assistant:pin", 1, content, 0)
        fun layout() = pinView().layoutParams as WindowManager.LayoutParams
        fun keepsScreenOn() = layout().flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        val watchdog = DisplayStandbyWatchdog(service, Handler(Looper.getMainLooper()))
        val power = shadowOf(service.getSystemService(PowerManager::class.java))
        val order = listOf("activity", "notice", "pin", "pointer")
        pin("MIC")
        RemotePointerOverlayRenderer.show(GlassesPointerPosition(0.5, 0.5))
        notice("First")
        try {
            PinController.vision(true)
            idle()
            assertTrue(keepsScreenOn())
            assertEquals(Gravity.BOTTOM or Gravity.END, layout().gravity)
            assertTrue(watchdog.readConditions().cameraSessionActive)
            activities(island("transit", PinSurfacePosition.TOP_LEFT))
            assertEquals(order, windows())
            notice(null)
            notice("Second")
            assertEquals(order, windows())
            HudOverlayStack.reassert()
            idle()
            assertEquals(order, windows())
            assertTrue(PinOverlayRenderer.cueVisible())
            power.setIsInteractive(false)
            assertFalse(PinOverlayRenderer.cueVisible())
        } finally {
            power.setIsInteractive(true)
            PinController.vision(false)
            idle()
        }
        assertFalse(watchdog.readConditions().cameraSessionActive)
        assertFalse(keepsScreenOn())
        assertEquals(LAYERS, windows())
        assertEquals("MIC", state.activePin()?.content?.title)
        assertEquals(5000L, state.activePin()?.expiresAtMs)
        assertEquals(PinSurfacePosition.TOP_RIGHT, state.activePin()?.content?.position)
        assertTrue(state.expire(5000, 1))
        state.show("assistant:pin", 2, content.copy(title = "CAM"), 0)
        state.removeCameraCue()
        assertEquals(null, state.activePin())
    }

    private lateinit var service: OverlayService
    private var oldMotion = true

    @Before
    fun connect() {
        oldMotion = HudMotion.enabled
        HudMotion.enabled = false
        service = Robolectric.setupService(OverlayService::class.java)
        PinOverlayRenderer.onServiceConnected(service)
        ActivityOverlayRenderer.onServiceConnected(service)
        NoticeOverlayRenderer.onServiceConnected(service)
        RemotePointerOverlayRenderer.onServiceConnected(service)
    }

    @After
    fun disconnect() {
        RemotePointerOverlayRenderer.onServiceDestroyed(service)
        NoticeOverlayRenderer.onServiceDestroyed(service)
        ActivityOverlayRenderer.onServiceDestroyed(service)
        PinOverlayRenderer.onServiceDestroyed(service)
        HudMotion.enabled = oldMotion
        idle()
        assertFalse(HudTopBand.noticeShown || HudTopBand.flareShown)
    }

    @Test
    fun `a pin created or recreated after the other layers stays under them`() {
        RemotePointerOverlayRenderer.show(GlassesPointerPosition(0.5, 0.5))
        notice("Hello")
        activities(island("transit", PinSurfacePosition.TOP_LEFT))
        pin("MIC")
        assertEquals(LAYERS, windows())
        pin(null)
        pin("MIC · CAM")
        assertEquals(LAYERS, windows())
    }

    @Test
    fun `a notice window lands over the islands and under the pointer`() {
        pin("MIC")
        activities(island("transit", PinSurfacePosition.TOP_LEFT))
        RemotePointerOverlayRenderer.show(GlassesPointerPosition(0.5, 0.5))
        notice("Hello")
        assertEquals(LAYERS, windows())
    }

    @Test
    fun `a corner chip would show beside the band, so it gives way until the band leaves`() {
        val metrics = service.resources.displayMetrics
        assertEquals(480, metrics.widthPixels)
        val bandEdge = (metrics.widthPixels - HudBandGeometry.widthPx(metrics.widthPixels)) / 2
        assertTrue("the chip's edge is outside the band", BusTheme.dp(service, 12) < bandEdge)

        pin("MIC")
        activities(island("live", PinSurfacePosition.TOP_LEFT), island("timer", PinSurfacePosition.BOTTOM_LEFT))
        assertEquals(View.VISIBLE, pinView().visibility)
        assertEquals(listOf(1f, 1f), islandAlphas())

        notice("What time is it")
        assertEquals(View.INVISIBLE, pinView().visibility)
        assertEquals("only the band's own row clears", listOf(0f, 1f), islandAlphas())
        pin("MIC · CAM")
        assertEquals("a pin changed under the band stays aside", View.INVISIBLE, pinView().visibility)

        notice(null)
        idle()
        assertEquals(View.VISIBLE, pinView().visibility)
        assertEquals(listOf(1f, 1f), islandAlphas())
    }

    @Test
    fun `a flare clears the pin and the other islands of its row, then gives them back`() {
        pin("MIC")
        val transit = island("transit", PinSurfacePosition.TOP_LEFT)
        val media = island("media", PinSurfacePosition.TOP_RIGHT)
        activities(transit.flaring(), media)
        assertEquals(View.INVISIBLE, pinView().visibility)
        assertEquals(listOf(1f, 0f), islandAlphas())
        // The owner's activity restarts: its old flare is over.
        activities(transit.copy(activity = transit.activity.copy(startedOrder = 9)), media)
        assertEquals(View.VISIBLE, pinView().visibility)
        assertEquals(listOf(1f, 1f), islandAlphas())
    }

    @Test
    fun `a notice covers a flare whatever its corner and never hides guidance or a bottom pin`() {
        HudTopBand.noticeShown = true
        try {
            assertTrue(HudTopBand.islandYields(PinSurfacePosition.BOTTOM_LEFT, flaring = true, guided = false))
            assertFalse(HudTopBand.islandYields(PinSurfacePosition.TOP_LEFT, flaring = false, guided = true))
            assertFalse(HudTopBand.pinYields(PinSurfacePosition.BOTTOM_RIGHT))
        } finally {
            HudTopBand.noticeShown = false
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pin(title: String?) = call(
        PinOverlayRenderer, "render", NexusPinSurface::class.java,
        title?.let {
            NexusPinSurface("pin", 1, PinSurfaceContent(it, emptyList(), PinSurfacePosition.TOP_RIGHT, null), null)
        },
    )

    private fun notice(body: String?) = call(
        NoticeOverlayRenderer, "render", NexusNoticeSurface::class.java,
        body?.let { NexusNoticeSurface("assistant:notice", 1, NoticeSurfaceContent("You", it, null), 1, 2) },
    )

    /** The activity icons come from the hub's app context, which a unit test has none of. */
    private fun activities(vararg items: ActivityRenderItem) {
        val nodes = field(ActivityOverlayRenderer, "nodes") as MutableMap<String, ActivityOverlayRenderer.ActivityIsland>
        if (nodes.isEmpty()) {
            val ensure = ActivityOverlayRenderer::class.java
                .getDeclaredMethod("ensureWindow", android.accessibilityservice.AccessibilityService::class.java)
                .apply { isAccessible = true }
            val root = ensure.invoke(ActivityOverlayRenderer, service) as FrameLayout
            items.forEach { item ->
                val island = ActivityOverlayRenderer.ActivityIsland(service, glyphOf = { _, _ -> ColorDrawable(Color.GREEN) })
                nodes[item.activity.surfaceId] = island
                root.addView(island, FrameLayout.LayoutParams(480, 640))
            }
        }
        call(ActivityOverlayRenderer, "render", ActivityRenderState::class.java, ActivityRenderState(items.toList()))
    }

    private fun island(id: String, corner: PinSurfacePosition) = ActivityRenderItem(
        NexusActivitySurface(
            "$id:activity", id, 1, ActivitySurfaceContent("disc", id, null, null, null, emptyList(), emptyList(), null),
            corner, 1, 1, null, 0, null, -1, 1,
        ),
        primary = true, presentation = ActivityPresentation.CHIP,
    )

    private fun ActivityRenderItem.flaring() = copy(presentation = ActivityPresentation.FLARE)

    private fun islandAlphas() = (field(ActivityOverlayRenderer, "nodes") as Map<*, *>).values.map { (it as View).alpha }

    private fun pinView() = field(PinOverlayRenderer, "root") as View

    private fun windows(): List<String> {
        val byView = mapOf(
            field(PinOverlayRenderer, "root") to "pin",
            field(ActivityOverlayRenderer, "root") to "activity",
            field(NoticeOverlayRenderer, "container") to "notice",
            field(RemotePointerOverlayRenderer, "root") to "pointer",
        )
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<*>
        return views.mapNotNull(byView::get)
    }

    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun call(owner: Any, name: String, type: Class<*>, argument: Any?) {
        owner.javaClass.getDeclaredMethod(name, type).apply { isAccessible = true }.invoke(owner, argument)
        idle()
    }

    private companion object {
        val LAYERS = listOf("pin", "activity", "notice", "pointer")
    }
}
