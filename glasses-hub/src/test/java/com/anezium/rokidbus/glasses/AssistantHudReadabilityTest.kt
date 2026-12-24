package com.anezium.rokidbus.glasses

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.TextClock
import com.anezium.rokidbus.shared.NoticeAction
import com.anezium.rokidbus.shared.NoticeSurfaceContent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real text measurement on the glasses' own panel: 480 x 640 at density 1.5. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w320dp-h427dp-hdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantHudReadabilityTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup()

    @After
    fun tearDown() {
        activity.pause().stop().destroy()
    }

    @Test
    fun `every page of a long Korean and Latin answer fits whole lines`() {
        val pages = band(notice(LONG_ANSWER)).pageCount
        assertTrue("the fixture must need several pages", pages > 1)

        repeat(pages) { page ->
            val band = band(notice(LONG_ANSWER, pageIndex = page))
            assertTrue("page $page is taller than its ceiling", band.view.measuredHeight <= CEILING_PX)
            assertEquals("page $page cuts a line", 0, band.body.measuredHeight % band.lineHeight)
            assertTrue("page $page is clipped by the band", band.body.bottom <= band.view.height)
        }
    }

    @Test
    fun `the smallest page of eight lines fits the readable size`() {
        val band = band(notice(List(MIN_BODY_LINES) { "안녕 Seoul $it" }.joinToString("\n"), footer = "tap to talk"))

        assertEquals(1, band.pageCount)
        assertEquals(MIN_BODY_LINES * band.lineHeight, band.body.measuredHeight)
    }

    @Test
    fun `only an Assistant answer without choices is enlarged`() {
        val ordinary = band(notice("Seoul", owner = "relay")).lineHeight

        assertTrue(band(notice("Seoul")).lineHeight > ordinary)
        // Answered, so the row that needs the platform's own glyphs is not drawn.
        assertEquals(ordinary, band(notice("Seoul", actions = listOf(NoticeAction("read", "check", "Read"))).copy(answered = true)).lineHeight)
    }

    @Test
    fun `a band handed to another plugin drops the clock and the larger text`() {
        val view = NoticeOverlayRenderer.NoticeBandView(activity.get())
        val assistant = band(notice("Seoul"), view)
        assertEquals(View.VISIBLE, clocks(view).single().visibility)

        val relay = band(notice("Seoul", owner = "relay"), view)

        assertEquals(View.GONE, clocks(view).single().visibility)
        assertTrue(relay.lineHeight < assistant.lineHeight)
    }

    @Test
    fun `the clock replaces the date only on the card Assistant leaves between questions`() {
        val view = SurfaceHudView(activity.get())

        view.render(card(contentKey = "anchor"))
        assertEquals(View.VISIBLE, clocks(view).single().visibility)

        view.render(card(contentKey = "holder"))
        assertEquals(View.GONE, clocks(view).single().visibility)

        view.render(card(contentKey = "anchor", owner = "relay"))
        assertEquals(View.GONE, clocks(view).single().visibility)
    }

    private class Band(val view: View, val body: View, val lineHeight: Int, val pageCount: Int)

    private fun band(
        notice: NexusNoticeSurface,
        view: NoticeOverlayRenderer.NoticeBandView = NoticeOverlayRenderer.NoticeBandView(activity.get()),
    ): Band {
        view.render(notice)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(BAND_WIDTH_PX, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(PANEL_HEIGHT_PX, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val body = descendants(view).single { it.javaClass.simpleName == "NoticeBodyView" }
        return Band(
            view = view,
            body = body,
            lineHeight = body.javaClass.getMethod("getMeasuredLineHeightPx").invoke(body) as Int,
            pageCount = NoticeOverlayRenderer.NoticeBandView::class.java
                .getDeclaredField("measuredPageCount").apply { isAccessible = true }.getInt(view),
        )
    }

    private fun notice(
        body: String,
        owner: String = "assistant",
        pageIndex: Int = 0,
        footer: String? = null,
        actions: List<NoticeAction> = emptyList(),
    ) = NexusNoticeSurface(
        surfaceId = "$owner:notice",
        seq = 1L,
        content = NoticeSurfaceContent(title = "Assistant", body = body, footer = footer, actions = actions),
        expiresAtMs = 1_000L,
        hardExpiresAtMs = 2_000L,
        pageIndex = pageIndex,
        ownerPluginId = owner,
    )

    private fun card(contentKey: String, owner: String = "assistant") = NexusSurface(
        surfaceId = "$owner:$owner",
        seq = 1L,
        kind = NexusSurface.KIND_CARD,
        contentKey = contentKey,
        title = "Assistant",
        subtitle = "",
        footer = "",
        rows = listOf(SurfaceRow(text = "Ask out loud.")),
        timedLines = emptyList(),
        anchor = null,
        handlesBack = true,
        ownerPluginId = owner,
    )

    private fun clocks(view: View): List<TextClock> = descendants(view).filterIsInstance<TextClock>()

    private fun descendants(view: View): List<View> =
        listOf(view) + ((view as? ViewGroup)?.let { group ->
            (0 until group.childCount).flatMap { descendants(group.getChildAt(it)) }
        } ?: emptyList())

    private companion object {
        const val BAND_WIDTH_PX = 440
        const val PANEL_HEIGHT_PX = 640
        const val CEILING_PX = 589
        val LONG_ANSWER = List(12) {
            "서울 지하철 2호선은 강남역 Gangnam Station에서 신분당선으로 갈아탈 수 있습니다. Next train in 4 min."
        }.joinToString(" ")
    }
}
