package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.*
import org.junit.Test

class OpenAiRealtimeTransportTest {
    @Test fun gaSetupFramesAndCancellation() {
        val socket = FakeLiveSocket()
        val transport = OpenAiRealtimeTransport(socket)
        socket.start(transport)
        assertTrue(socket.url.endsWith("a%2Fb"))
        assertEquals("Bearer secret", socket.headers["Authorization"])
        val input = socket.sent.single().getJSONObject("session").getJSONObject("audio").getJSONObject("input")
        assertTrue(input.getJSONObject("turn_detection").getBoolean("interrupt_response"))
        assertEquals(24000, input.getJSONObject("format").getInt("rate"))
        fun receive(type: String) = socket.listener.received(liveJson("type" to type).toString())
        receive("session.created")
        assertTrue(socket.events.isEmpty())
        receive("session.updated")
        transport.audio(ByteArray(320))
        transport.image(ByteArray(LIVE_MAX_JPEG_BYTES + 1))
        assertEquals("input_audio_buffer.append", socket.sent.last().getString("type"))
        transport.image(byteArrayOf(1))
        assertEquals("data:image/jpeg;base64,AQ==", socket.sent.last().getJSONObject("item")
            .getJSONArray("content").getJSONObject(0).getString("image_url"))
        receive("response.created")
        socket.listener.received("""{"type":"response.output_audio.delta","delta":"AQI="}""")
        assertTrue(socket.events.last() is LiveEvent.Audio)
        transport.interrupt()
        assertEquals("response.cancel", socket.sent.last().getString("type"))
        receive("response.done")
        receive("input_audio_buffer.speech_started")
        assertEquals(LiveEvent.Interrupted, socket.events.last())
        transport.duplex(false)
        assertFalse(socket.sent.last().getJSONObject("session").getJSONObject("audio").getJSONObject("input")
            .getJSONObject("turn_detection").getBoolean("interrupt_response"))
        receive("response.created")
        socket.listener.received("""{"type":"response.function_call_arguments.done","name":"read","call_id":"c","arguments":"{}"}""")
        receive("response.done")
        transport.results(listOf((socket.events.last() as LiveEvent.Calls).calls.single() to liveJson()))
        assertEquals("c", socket.sent[socket.sent.lastIndex - 1].getJSONObject("item").getString("call_id"))
        assertEquals("response.create", socket.sent.last().getString("type"))
        transport.close()
        assertTrue(socket.closed)
    }
}
