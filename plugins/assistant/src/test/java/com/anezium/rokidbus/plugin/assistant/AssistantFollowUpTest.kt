package com.anezium.rokidbus.plugin.assistant

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantFollowUpTest {
    @Test fun playbackMustHaveCompletedAndProcessingMustBeIdle() = runTest {
        val f = AssistantFollowUp(this) { error("expired") }
        f.answered(20, true)
        assertFalse(f.takeReady(20, true, true))
        f.playbackEnded(19, true)
        assertFalse(f.takeReady(20, true, true))
        f.playbackEnded(20, true)
        assertFalse(f.takeReady(20, false, true))
        assertTrue(f.takeReady(20, true, true))
        assertFalse(f.takeReady(20, true, true))
    }

    @Test fun silenceClosesExactlyOnceEightSecondsAfterListening() = runTest {
        val closed = mutableListOf<Long>()
        val f = AssistantFollowUp(this) { closed.add(it) }
        f.opening(3)
        advanceTimeBy(750)
        f.listening(3)
        advanceTimeBy(7_999)
        f.listening(3) // a duplicate callback may not extend the deadline
        runCurrent()
        assertTrue(closed.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(3L), closed)
        assertFalse(f.capturing(3))
        advanceTimeBy(90_000)
        assertEquals(1, closed.size)
    }

    @Test fun questionBeginningAtLastInstantCanFinishAndContinue() = runTest {
        val f = AssistantFollowUp(this) { error("cut off") }
        f.opening(6)
        f.listening(6)
        advanceTimeBy(7_999)
        f.speechDetected(6)
        advanceTimeBy(3_000)
        assertTrue(f.capturing(6))
        f.finalReceived(6)
        f.answered(6,true)
        f.playbackEnded(6,true)
        assertTrue(f.takeReady(6,true,true))
        assertFalse(f.takeReady(6,true,true))
    }

    @Test fun interruptedSpeechOrOptOutCannotRearm() = runTest {
        val f = AssistantFollowUp(this) { error("expired") }
        f.answered(1,true)
        f.playbackEnded(1,false)
        f.playbackEnded(1,true)
        assertFalse(f.takeReady(1,true,true))
        f.answered(2,true)
        f.playbackEnded(2,true)
        assertFalse(f.takeReady(2,true,false))
        assertFalse(f.takeReady(2,true,true))
    }

    @Test fun backOrDisconnectInvalidatesLateCallbacks() = runTest {
        val f = AssistantFollowUp(this) { error("late close") }
        f.opening(11)
        f.listening(11)
        f.cancel()
        f.speechDetected(11)
        f.playbackEnded(11,true)
        advanceTimeBy(12_000)
        assertFalse(f.capturing(11))
        assertFalse(f.takeReady(11,true,true))
    }

    @Test fun hubSilenceOrFailureClosesWithoutRetry() = runTest {
        val f = AssistantFollowUp(this) { error("second close") }
        f.opening(7)
        f.listening(7)
        assertFalse(f.stopWithoutQuestion(6))
        assertTrue(f.stopWithoutQuestion(7))
        assertFalse(f.stopWithoutQuestion(7))
        advanceTimeBy(40_000)
        assertFalse(f.takeReady(7,true,true))
    }

    @Test fun silentAnswerWaitsForReadingTimeout() = runTest {
        val f = AssistantFollowUp(this) { error("expired") }
        f.answered(8,false)
        f.playbackEnded(8,true)
        assertFalse(f.takeReady(8,true,true))
        f.readingEnded(8)
        assertTrue(f.takeReady(8,true,true))
    }

    @Test fun missingStartOrStuckUtteranceIsBounded() = runTest {
        val closed=mutableListOf<Long>()
        val f = AssistantFollowUp(this) { closed.add(it) }
        f.opening(1)
        advanceTimeBy(4_001)
        f.listening(1)
        f.opening(2)
        f.listening(2)
        f.speechDetected(2)
        advanceTimeBy(40_000)
        f.speechDetected(2)
        advanceTimeBy(5_001)
        assertEquals(listOf(1L,2L),closed)
    }

    @Test fun lostOutputOrDelayedProcessingNeverOpensLater() = runTest {
        val f = AssistantFollowUp(this) { error("expired") }
        f.answered(3,true)
        advanceTimeBy(120_001)
        f.playbackEnded(3,true)
        assertFalse(f.takeReady(3,true,true))
        f.answered(4,true)
        f.playbackEnded(4,true)
        advanceTimeBy(4_001)
        assertFalse(f.takeReady(4,true,true))
    }
}
