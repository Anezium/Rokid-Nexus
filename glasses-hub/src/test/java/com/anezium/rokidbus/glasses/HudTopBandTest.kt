package com.anezium.rokidbus.glasses

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.View
import android.widget.FrameLayout
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.glasses.page.SessionScreenView
import com.anezium.rokidbus.glasses.session.SessionEvent
import com.anezium.rokidbus.glasses.session.SessionState
import com.anezium.rokidbus.shared.ActivitySurfaceContent
import com.anezium.rokidbus.shared.NoticeSurfaceContent
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PinSurfaceContent
import com.anezium.rokidbus.shared.PinSurfaceLine
import com.anezium.rokidbus.shared.PinSurfacePosition
import java.time.Duration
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
    fun launcherReservesTheCompactPinUntilClosed() {
        pin("MIC · CAM")
        fun layout() = pinView().layoutParams as android.view.WindowManager.LayoutParams
        try {
            HudTopBand.launcherShown = true
            assertTrue(HudTopBand.pinYields(PinSurfacePosition.TOP_LEFT))
            assertFalse(HudTopBand.pinYields(PinSurfacePosition.BOTTOM_LEFT))
            assertFalse(HudTopBand.pinYields(PinSurfacePosition.BOTTOM_RIGHT))
            assertFalse(HudTopBand.islandYields(PinSurfacePosition.TOP_RIGHT, flaring = false, guided = true))
            assertEquals(View.VISIBLE, pinView().visibility)
            assertEquals(Gravity.TOP or Gravity.END, layout().gravity)
            assertEquals(22, layout().x)
            assertEquals(54, layout().height)
            assertEquals(null, pinView().background)
            val title = field(pinView(), "title") as android.widget.TextView
            assertEquals(12f, title.textSize)
            assertEquals(6, title.compoundDrawables[0].bounds.width())
            assertEquals(7, title.compoundDrawablePadding)
            assertTrue(HudTopBand.headerPinWidthPx > 0)
            assertEquals(pinView().measuredWidth, HudTopBand.headerPinWidthPx)
            pin("Timer", listOf(PinSurfaceLine("5 minutes")))
            assertEquals("Timer", title.text)
            assertEquals(54, layout().height)
            pin("", listOf(PinSurfaceLine("Remaining")))
            assertEquals("Remaining", title.text)
            assertEquals(pinView().measuredWidth, HudTopBand.headerPinWidthPx)
            notice("Hello")
            assertEquals(0, HudTopBand.headerPinWidthPx)
            assertEquals(View.INVISIBLE, pinView().visibility)
            notice(null)
            assertEquals(View.VISIBLE, pinView().visibility)
        } finally {
            HudTopBand.launcherShown = false
        }
        assertEquals(Gravity.TOP or Gravity.END, layout().gravity)
        assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, layout().height)
        assertEquals(0, HudTopBand.headerPinWidthPx)
        assertTrue(pinView().background != null)
    }

    @Test
    fun visionStaysAboveNoticesAndActivitiesUntilTheMicPinIsRestored() {
        val state = field(PinController, "state") as PinStateMachine
        val now = SystemClock.elapsedRealtime()
        val content = PinSurfaceContent("MIC · CAM", emptyList(), PinSurfacePosition.TOP_RIGHT, 61_000)
        state.show("assistant:pin", 1, content, now)
        fun layout() = pinView().layoutParams as WindowManager.LayoutParams
        fun keepsScreenOn() = layout().flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        val watchdog = DisplayStandbyWatchdog(service, Handler(Looper.getMainLooper()))
        val power = shadowOf(service.getSystemService(PowerManager::class.java))
        val order = listOf("activity", "notice", "pin", "pointer")
        pin("MIC")
        RemotePointerOverlayRenderer.show(GlassesPointerPosition(0.5, 0.5))
        notice("First")
        val stopAt = SystemClock.elapsedRealtime()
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
        val afterStop = SystemClock.elapsedRealtime()
        assertFalse(watchdog.readConditions().cameraSessionActive)
        assertFalse(keepsScreenOn())
        assertEquals(LAYERS, windows())
        assertEquals("MIC", state.activePin()?.content?.title)
        val downgradedExpiry = state.activePin()?.expiresAtMs!!
        assertTrue(downgradedExpiry in (stopAt + 5_000L)..(afterStop + 5_000L))
        assertEquals(PinSurfacePosition.TOP_RIGHT, state.activePin()?.content?.position)
        assertFalse(state.expire(downgradedExpiry - 1L, 1))
        assertTrue(state.expire(downgradedExpiry, 1))
        // A shorter remaining MIC TTL is never extended when vision ends.
        state.show("assistant:pin", 2, content.copy(ttlMs = 2_000), afterStop)
        assertTrue(state.removeCameraCue(afterStop))
        assertEquals(afterStop + 2_000L, state.activePin()?.expiresAtMs)
        state.show("assistant:pin", 3, content.copy(title = "CAM"), afterStop)
        assertTrue(state.removeCameraCue(afterStop))
        assertEquals(null, state.activePin())
    }

    @Test
    fun openingSessionLauncherDuringVisionKeepsCameraPinAboveTheOpaqueOverlay() {
        NexusSession.onServiceConnected(service)
        RemotePointerOverlayRenderer.show(GlassesPointerPosition(0.5, 0.5))
        try {
            PinController.vision(true)
            idle()
            NexusSession.dispatch(SessionEvent.TripleTap(SystemClock.uptimeMillis()))
            idle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PageSurfaceContract.GATE_MS + 50))
            assertTrue("${NexusSession.state}", NexusSession.state is SessionState.Root)
            assertEquals(listOf("session", "pin", "pointer"), windows())
            assertTrue(PinOverlayRenderer.cueVisible())
            val view = windowViews().filterIsInstance<SessionScreenView>().single()
            val header = field(view, "header") as View
            val window = pinView()
            fun layout() = window.layoutParams as WindowManager.LayoutParams
            assertEquals(54, layout().height)
            assertEquals(22 + HudTopBand.headerPinWidthPx + 16, header.paddingRight)
            HudTopBand.flareShown = true
            assertTrue(PinOverlayRenderer.cueVisible())
            assertEquals(Gravity.BOTTOM or Gravity.END, layout().gravity)
            assertEquals(22, header.paddingRight)
            HudTopBand.flareShown = false
            notice("Hello")
            assertEquals(Gravity.BOTTOM or Gravity.END, layout().gravity)
            assertTrue(PinOverlayRenderer.cueVisible())
            notice(null)
            assertEquals(54, layout().height)
            assertTrue(window === pinView())
            assertTrue(layout().flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        } finally {
            NexusSession.dispatch(SessionEvent.Abort)
            idle()
            NexusSession.onServiceDestroyed()
            PinController.vision(false)
            idle()
        }
    }

    @Test
    fun microphoneAloneStaysAboveTheLauncherAndReleasesItsSpaceOnHide() {
        NexusSession.onServiceConnected(service)
        try {
            pin("MIC")
            NexusSession.dispatch(SessionEvent.TripleTap(SystemClock.uptimeMillis()))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PageSurfaceContract.GATE_MS + 50))
            assertEquals(listOf("session", "pin"), windows())
            assertTrue(HudTopBand.headerPinWidthPx > 0)
            pin(null)
            assertEquals(0, HudTopBand.headerPinWidthPx)
        } finally {
            NexusSession.dispatch(SessionEvent.Abort)
            idle()
            NexusSession.onServiceDestroyed()
        }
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

    private fun pin(title: String?, lines: List<PinSurfaceLine> = emptyList()) = call(
        PinOverlayRenderer, "render", NexusPinSurface::class.java,
        title?.let {
            NexusPinSurface("pin", 1, PinSurfaceContent(it, lines, PinSurfacePosition.TOP_RIGHT, null), null)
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

    private fun windowViews(): List<*> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        return global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<*>
    }

    private fun windows(): List<String> {
        val byView = mapOf(
            field(PinOverlayRenderer, "root") to "pin",
            field(ActivityOverlayRenderer, "root") to "activity",
            field(NoticeOverlayRenderer, "container") to "notice",
            field(RemotePointerOverlayRenderer, "root") to "pointer",
        )
        return windowViews().mapNotNull { view ->
            byView[view] ?: if (view is SessionScreenView) "session" else null
        }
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
