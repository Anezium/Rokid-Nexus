package com.anezium.rokidbus.glasses

import com.anezium.rokidbus.shared.RemotePointerAction
import com.anezium.rokidbus.shared.RemotePointerCommand
import com.anezium.rokidbus.shared.RemotePointerErrorCode
import com.anezium.rokidbus.shared.RemotePointerResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePointerPoliciesTest {
    private val streamA = "pointer_aaaaaaaaaaaaaaaa"
    private val streamB = "pointer_bbbbbbbbbbbbbbbb"
    private val gate = RemotePointerSequenceGate(maximumResults = 4, maximumRetiredStreams = 2)

    @Test
    fun `center maps to the measured display center`() {
        assertEquals(
            GlassesPointerPixel(240f, 320f),
            RemotePointerGeometry.toPixels(
                GlassesPointerPosition(0.5, 0.5),
                widthPixels = 480,
                heightPixels = 640,
                radiusPixels = 12f,
            ),
        )
    }

    @Test
    fun `cursor radius clamps every screen edge`() {
        assertEquals(
            GlassesPointerPixel(12f, 628f),
            RemotePointerGeometry.toPixels(
                GlassesPointerPosition(-1.0, 2.0),
                widthPixels = 480,
                heightPixels = 640,
                radiusPixels = 12f,
            ),
        )
        assertEquals(
            GlassesPointerPixel(468f, 12f),
            RemotePointerGeometry.toPixels(
                GlassesPointerPosition(1.0, 0.0),
                widthPixels = 480,
                heightPixels = 640,
                radiusPixels = 12f,
            ),
        )
    }

    @Test
    fun `invalid viewport position and radius fail closed`() {
        assertNull(RemotePointerGeometry.toPixels(GlassesPointerPosition(0.5, 0.5), 0, 640, 12f))
        assertNull(RemotePointerGeometry.toPixels(GlassesPointerPosition(0.5, 0.5), 480, -1, 12f))
        assertNull(RemotePointerGeometry.toPixels(GlassesPointerPosition(Double.NaN, 0.5), 480, 640, 12f))
        assertNull(RemotePointerGeometry.toPixels(GlassesPointerPosition(0.5, 0.5), 480, 640, -1f))
    }

    @Test
    fun `oversized radius collapses safely to the display center`() {
        assertEquals(
            GlassesPointerPixel(10f, 5f),
            RemotePointerGeometry.toPixels(
                GlassesPointerPosition(0.0, 1.0),
                widthPixels = 20,
                heightPixels = 10,
                radiusPixels = 50f,
            ),
        )
    }

    @Test
    fun `stale platform callback cannot complete a gesture started after service recreation`() {
        val completed = mutableListOf<RemotePointerExecutionResult>()
        val completionGate = RemotePointerGestureCompletionGate()
        val old = requireNotNull(completionGate.begin(completed::add))
        assertNull(completionGate.begin(completed::add))

        assertTrue(completionGate.cancel(RemotePointerExecutionResult.SERVICE_UNAVAILABLE))
        val current = requireNotNull(completionGate.begin(completed::add))

        assertFalse(completionGate.complete(old, RemotePointerExecutionResult.PERFORMED))
        assertEquals(listOf(RemotePointerExecutionResult.SERVICE_UNAVAILABLE), completed)
        assertTrue(completionGate.complete(current, RemotePointerExecutionResult.PERFORMED))
        assertEquals(
            listOf(
                RemotePointerExecutionResult.SERVICE_UNAVAILABLE,
                RemotePointerExecutionResult.PERFORMED,
            ),
            completed,
        )
        assertFalse(completionGate.cancel(RemotePointerExecutionResult.GESTURE_CANCELLED))
    }

    @Test
    fun `stream must start with show`() {
        assertEquals(
            RemotePointerReservation.Rejected(RemotePointerErrorCode.STREAM_NOT_STARTED),
            gate.reserve(command(streamA, 1L, RemotePointerAction.MOVE)),
        )
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamA, 2L, RemotePointerAction.SHOW)),
        )
    }

    @Test
    fun `sequence is reserved before effect and completed replay returns prior result`() {
        val command = command(streamA, 1L, RemotePointerAction.CLICK)
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamA, 1L, RemotePointerAction.SHOW)),
        )
        val click = command.copy(sequence = 2L)
        assertEquals(RemotePointerReservation.New, gate.reserve(click))
        assertEquals(RemotePointerReservation.InFlight, gate.reserve(click))

        val result = RemotePointerResult(streamA, 2L, RemotePointerAction.CLICK)
        gate.complete(result)
        assertEquals(RemotePointerReservation.Completed(result), gate.reserve(click))
    }

    @Test
    fun `older uncached sequence cannot move or click again`() {
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamA, 10L, RemotePointerAction.SHOW)),
        )
        assertEquals(
            RemotePointerReservation.Rejected(RemotePointerErrorCode.STALE_SEQUENCE),
            gate.reserve(command(streamA, 9L, RemotePointerAction.CLICK)),
        )
    }

    @Test
    fun `new show retires old stream and delayed old traffic cannot revive it`() {
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamA, 1L, RemotePointerAction.SHOW)),
        )
        assertEquals(
            RemotePointerReservation.Rejected(RemotePointerErrorCode.STREAM_NOT_STARTED),
            gate.reserve(command(streamB, 1L, RemotePointerAction.MOVE)),
        )
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamB, 2L, RemotePointerAction.SHOW)),
        )
        assertEquals(
            RemotePointerReservation.Rejected(RemotePointerErrorCode.STREAM_RETIRED),
            gate.reserve(command(streamA, 3L, RemotePointerAction.SHOW)),
        )
    }

    @Test
    fun `retired stream memory is bounded`() {
        val streamC = "pointer_cccccccccccccccc"
        val streamD = "pointer_dddddddddddddddd"
        gate.reserve(command(streamA, 1L, RemotePointerAction.SHOW))
        gate.reserve(command(streamB, 1L, RemotePointerAction.SHOW))
        gate.reserve(command(streamC, 1L, RemotePointerAction.SHOW))
        gate.reserve(command(streamD, 1L, RemotePointerAction.SHOW))

        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamA, 2L, RemotePointerAction.SHOW)),
        )
        assertEquals(
            RemotePointerReservation.Rejected(RemotePointerErrorCode.STREAM_RETIRED),
            gate.reserve(command(streamC, 2L, RemotePointerAction.SHOW)),
        )
    }

    @Test
    fun `link loss retires active stream and requires a fresh show stream`() {
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamA, 1L, RemotePointerAction.SHOW)),
        )
        assertEquals(true, gate.isReserved(command(streamA, 1L, RemotePointerAction.SHOW)))

        gate.onLinkLost()

        assertEquals(false, gate.isReserved(command(streamA, 1L, RemotePointerAction.SHOW)))
        assertEquals(
            RemotePointerReservation.Rejected(RemotePointerErrorCode.STREAM_RETIRED),
            gate.reserve(command(streamA, 2L, RemotePointerAction.SHOW)),
        )
        assertEquals(
            RemotePointerReservation.New,
            gate.reserve(command(streamB, 1L, RemotePointerAction.SHOW)),
        )
    }

    private fun command(
        streamId: String,
        sequence: Long,
        action: RemotePointerAction,
    ): RemotePointerCommand = if (action == RemotePointerAction.HIDE) {
        RemotePointerCommand(streamId, sequence, action)
    } else {
        RemotePointerCommand(streamId, sequence, action, 0.5, 0.5)
    }
}
