package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.*
import org.junit.Test

class OpenAiRealtimeTransportTest {
    @Test fun replacesOnlyThePreviousStreamFrameAndLeavesExplicitPhotosInContext() {
        val socket = FakeLiveSocket()
        val transport = OpenAiRealtimeTransport(socket)
        socket.start(transport)
        val jpeg = byteArrayOf(1)
        assertTrue(transport.streamFrame(jpeg))
        val first = socket.sent.last().getJSONObject("item").getString("id")
        transport.image(jpeg)
        assertFalse(socket.sent.last().getJSONObject("item").has("id"))
        socket.queuedBytes = 300_000
        assertFalse(transport.streamFrame(jpeg))
        assertEquals(3, socket.sent.size)
        socket.queuedBytes = 0
        var previous = first
        repeat(30) {
            assertTrue(transport.streamFrame(jpeg))
            val created = socket.sent[socket.sent.lastIndex - 1]
            assertEquals("conversation.item.create", created.getString("type"))
            val current = created.getJSONObject("item").getString("id")
            assertNotEquals(previous, current)
            val deleted = socket.sent.last()
            assertEquals("conversation.item.delete", deleted.getString("type"))
            assertEquals(previous, deleted.getString("item_id"))
            previous = current
        }
        assertEquals(63, socket.sent.size)
        transport.close()
        socket.start(transport)
        assertTrue(transport.streamFrame(jpeg))
        assertEquals("conversation.item.create", socket.sent.last().getString("type"))
    }

    @Test fun onlyValidOpenAiVoiceIsSent() {
        for (voice in listOf(null, " ", "Kore", "coral", "marin", "cedar")) {
            val socket = FakeLiveSocket()
            socket.start(OpenAiRealtimeTransport(socket), voice)
            val output = socket.sent.single().getJSONObject("session").getJSONObject("audio").getJSONObject("output")
            val valid = voice in listOf("coral", "marin", "cedar")
            assertEquals(valid, output.has("voice"))
            if (valid) assertEquals(voice, output.getString("voice"))
        }
    }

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
        assertEquals(LiveEvent.SpeechStarted, socket.events.last())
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

    @Test fun queuedChoicesSpeechTimingAndErrors() {
        val socket = FakeLiveSocket()
        val transport = OpenAiRealtimeTransport(socket)
        transport.connect(LiveConfig("", "a +/&", "", true, liveArray())) {
            assertFalse(Thread.holdsLock(transport))
            socket.events.add(it)
        }
        socket.listener.opened()
        assertTrue(socket.url.endsWith("model=a%20%2B%2F%26"))
        fun receive(type: String) = socket.listener.received(liveJson("type" to type).toString())
        fun error(code: String) = socket.listener.received(liveJson("error" to liveJson("code" to code)).toString())
        receive("session.updated")
        transport.duplex(false)
        val input = socket.sent.last().getJSONObject("session").getJSONObject("audio").getJSONObject("input")
        assertTrue(input.has("format") && input.has("transcription") && input.has("turn_detection"))
        transport.pauseInput()
        assertEquals("input_audio_buffer.clear", socket.sent.last().getString("type"))
        receive("response.created")
        socket.listener.received("""{"type":"response.output_audio.delta","item_id":"i","delta":"AQI="}""")
        receive("input_audio_buffer.speech_started")
        assertEquals(LiveEvent.Interrupted, socket.events.last())
        transport.truncate((socket.events.dropLast(1).last() as LiveEvent.Truncate).item, 234)
        val cut = socket.sent.last()
        assertEquals("conversation.item.truncate", cut.getString("type"))
        assertEquals("i", cut.getString("item_id"))
        assertEquals(0, cut.getInt("content_index"))
        assertEquals(234, cut.getInt("audio_end_ms"))
        receive("response.done")
        receive("response.created")
        transport.choice("option")
        assertEquals("response.cancel", socket.sent.dropLast(1).last().getString("type"))
        assertEquals("conversation.item.create", socket.sent.last().getString("type"))
        receive("response.done")
        assertEquals("response.create", socket.sent.last().getString("type"))
        error("conversation_already_has_active_response")
        error("response_cancel_not_active")
        error("invalid_item")
        assertFalse(socket.events.contains(LiveEvent.Failed))
        receive("response.done")
        assertEquals(2, socket.sent.count { it.optString("type") == "response.create" })
        error("invalid_api_key")
        assertEquals(LiveEvent.Failed, socket.events.last())
    }

    @Test fun rejectedCreateReleasesOnlyItsReservationAndSetupFailureIsFatal() {
        val socket = FakeLiveSocket()
        val transport = OpenAiRealtimeTransport(socket)
        socket.start(transport)
        socket.listener.received("""{"type":"session.updated"}""")
        transport.choice("first")
        val id = socket.sent.last().getString("event_id")
        socket.listener.received("""{"error":{"code":"invalid_request_error","event_id":"$id"}}""")
        transport.choice("retry")
        assertEquals(2, socket.sent.count { it.optString("type") == "response.create" })
        assertFalse(socket.sent.any { it.optString("type") == "response.cancel" })
        assertFalse(socket.events.contains(LiveEvent.Failed))
        val setup = FakeLiveSocket()
        setup.start(OpenAiRealtimeTransport(setup))
        setup.listener.received("""{"error":{"code":"invalid_request_error"}}""")
        assertEquals(LiveEvent.Failed, setup.events.single())
    }

    @Test fun inputTranscriptionStreamsBeforeItCompletes() {
        val socket = FakeLiveSocket()
        socket.start(OpenAiRealtimeTransport(socket))
        val type = "conversation.item.input_audio_transcription"
        socket.listener.received("""{"type":"$type.delta","item_id":"i","content_index":0,"delta":" what"}""")
        val partial = socket.events.last() as LiveEvent.Transcript
        assertTrue(partial.user && !partial.replace)
        assertEquals(" what", partial.text)
        assertEquals("i", partial.itemId)
        socket.listener.received("""{"type":"$type.completed","item_id":"i","transcript":"What?"}""")
        val final = socket.events.last() as LiveEvent.Transcript
        assertTrue(final.user && final.replace)
        assertEquals("What?", final.text)
    }

    @Test fun quotaAndSpendLimitErrorsEmitFatalBillingMessage() {
        val setup = FakeLiveSocket()
        setup.start(OpenAiRealtimeTransport(setup))
        setup.listener.received("""{"type":"error","error":{"type":"insufficient_quota","code":"organization_spend_limit_exceeded"}}""")
        val first = setup.events.single() as LiveEvent.Fatal
        assertTrue(first.message.contains("quota", ignoreCase = true))

        val mid = FakeLiveSocket()
        mid.start(OpenAiRealtimeTransport(mid))
        mid.listener.received("""{"type":"session.updated"}""")
        mid.listener.received("""{"type":"error","error":{"type":"insufficient_quota","code":"insufficient_quota"}}""")
        val second = mid.events.last() as LiveEvent.Fatal
        assertTrue(second.message.contains("billing", ignoreCase = true))
    }
}
