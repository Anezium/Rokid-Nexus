package com.anezium.rokidbus.glasses

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.anezium.rokidbus.glasses.page.OverflowLineView
import com.anezium.rokidbus.glasses.page.OverflowScroll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SurfaceHudLyricsTitleTest {
    @Test
    fun `a short song title fits and never moves during playback`() {
        val view = hud()
        view.render(lyrics("Song"))
        idle(OverflowScroll.HOLD_MS + 2_000)

        val line = view.lyricsTitle()
        assertEquals("Song", line.text.toString())
        assertEquals(0, line.overflowPx())
        assertFalse(line.scrolling)
        assertEquals(0, line.scrollX)
    }

    @Test
    fun `a long title reaches the end despite playback ticks and lyric updates`() {
        val view = hud()
        val title = "A song with a title that is much too wide for the glasses display"
        val song = lyrics(title)
        view.render(song)
        idle(2 * OverflowScroll.FRAME_MS)
        val line = view.lyricsTitle()
        assertTrue(line.scrolling)
        assertEquals(0, line.scrollX)
        idle(OverflowScroll.HOLD_MS + 600)
        val beforeRefresh = line.scrollX
        assertTrue(beforeRefresh in 1 until line.overflowPx())

        view.render(song.copy(seq = 2L, timedLines = song.timedLines + TimedLine(2_000L, "Third line")))
        idle(360)
        assertTrue(line.scrollX > beforeRefresh)
        assertEquals(title, line.text.toString())

        val remaining = OverflowScroll.travelMs(line.overflowPx()) - 960
        idle(remaining + 2 * OverflowScroll.FRAME_MS)
        assertEquals(line.overflowPx(), line.scrollX)

        view.render(lyrics("Another song with a title too wide to fit in the title slot").copy(seq = 3L))
        idle(2 * OverflowScroll.FRAME_MS)
        assertEquals(0, line.scrollX)
        assertTrue(line.scrolling)
    }

    @Test
    fun `the fallback Lyrics card scrolls and other cards keep the platform marquee`() {
        val view = hud()
        val title = "A fallback card with a track title too wide for the available room"
        val card = lyrics(title).copy(
            kind = NexusSurface.KIND_CARD,
            timedLines = emptyList(),
            anchor = null,
            rows = listOf(SurfaceRow(text = "Waiting for lyrics")),
        )
        view.render(card)
        idle(OverflowScroll.HOLD_MS + 600)
        assertTrue(view.lyricsTitle().scrollX > 0)

        view.render(card.copy(ownerPluginId = "media", surfaceId = "media:now-playing"))
        idle(1)
        assertEquals(View.GONE, view.lyricsTitle().visibility)
        assertFalse(view.lyricsTitle().scrolling)
        val regularTitle = (0 until view.childCount).map(view::getChildAt)
            .filterIsInstance<TextView>().single { it.text.toString() == title }
        assertEquals(TextUtils.TruncateAt.MARQUEE, regularTitle.ellipsize)
        assertEquals(View.VISIBLE, regularTitle.visibility)
    }

    private fun hud(): SurfaceHudView {
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val context = activity.get()
        val view = SurfaceHudView(context)
        val root = FrameLayout(context)
        root.addView(view, FrameLayout.LayoutParams(320, 320))
        activity.get().setContentView(root)
        activity.visible()
        shadowOf(Looper.getMainLooper()).idle()
        return view
    }

    private fun SurfaceHudView.lyricsTitle(): OverflowLineView =
        (0 until childCount).map { getChildAt(it) }.filterIsInstance<OverflowLineView>().single()

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun lyrics(title: String) = NexusSurface(
        surfaceId = "lyrics:lyrics",
        seq = 1L,
        kind = NexusSurface.KIND_TIMED_LINES,
        contentKey = title,
        title = title,
        subtitle = "Artist",
        footer = "",
        rows = emptyList(),
        timedLines = listOf(TimedLine(0L, "First line"), TimedLine(500L, "Second line")),
        anchor = SurfaceAnchor(positionMs = 0L, playing = true, sentAtElapsedRealtime = SystemClock.elapsedRealtime()),
        handlesBack = true,
        ownerPluginId = "lyrics",
    )
}
