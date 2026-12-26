package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusNotice
import com.anezium.rokidbus.client.plugin.NexusNoticeCloseReason
import com.anezium.rokidbus.client.plugin.NexusNoticeUpdate
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.NoticeSurfaceContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The turn as the wearer reads it: their words while they are recognised, then the written reply
 * in the same band, with the question kept as a one-line footer.
 *
 * A turn starts with a show, which also restarts the band's 90-second lifetime, and goes on with
 * patches. A show over a band that is already up does not play its entrance again on the glasses.
 *
 * The band covers the MIC and CAM pin, so its title carries the same cue while it is up.
 *
 * Main thread only, like the controller that owns it.
 */
internal class LiveNoticeBand(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val show: (NexusNotice) -> NexusSdkResult,
    update: (NexusNoticeUpdate) -> NexusSdkResult,
    hide: () -> NexusSdkResult,
    /** What the glasses are capturing right now, "MIC · CAM", or empty. */
    private val cue: () -> String,
    /** Whether the reply is still being heard. */
    private val speaking: () -> Boolean,
) {
    private enum class Phase { NONE, QUESTION, ANSWER, MESSAGE, CHOICE }

    private val pacer = AssistantNoticePacer(scope, show, update, hide, UPDATE_INTERVAL_MS) { shownAt = null }
    private var phase = Phase.NONE
    private var label = ""
    private var current: NexusNotice? = null
    private var shownAt: Long? = null
    private var turnOpen = false
    private var fresh = false
    private var quote = ""
    private var answered = ""
    /** The wearer sent this turn's band away: it stays away until the next turn. */
    private var dismissed = false
    /** Another plugin took the slot: only the finished reply asks for it back. */
    private var replaced = false
    private var hold: Job? = null

    fun question(text: String) {
        if (phase == Phase.CHOICE || text.isBlank()) return
        // Recognition can end after the reply has started. The reply keeps the band.
        if (turnOpen && phase == Phase.ANSWER) return quote(text)
        begin()
        phase = Phase.QUESTION
        quote = text
        put("You", liveTail(text, QUESTION_CHARS), "", STREAM_TTL_MS)
    }

    /** The recognised question of a reply that already finished. */
    fun lateQuestion(text: String, answer: String) {
        if (phase == Phase.ANSWER && answered == answer) quote(text)
    }

    fun answer(text: String, complete: Boolean) {
        val body = liveText(text)
        if (phase == Phase.CHOICE || body.isEmpty()) return
        begin()
        phase = Phase.ANSWER
        answered = text
        val ttl = if (complete) readingMs(body) else STREAM_TTL_MS
        put("Assistant", body, footer(quote), ttl, complete)
        if (complete) {
            turnOpen = false
            holdWhileSpeaking(ttl)
        }
    }

    /** Gives the last reply its reading time again; a newer turn is never replaced by it. */
    fun repeat(text: String) {
        if (turnOpen || answered != text) return
        val question = quote
        begin()
        quote = question
        answer(text, complete = true)
    }

    /** A short status in the footer; false when no turn is on screen to carry it. */
    fun status(text: String): Boolean {
        val notice = current ?: return false
        if (shownAt == null || phase != Phase.QUESTION && phase != Phase.ANSWER) return false
        val line = liveText(text).take(NoticeSurfaceContract.MAX_FOOTER_CHARS)
        if (line.isEmpty()) return false
        put(label, notice.body.orEmpty(), line, notice.ttlMs ?: STREAM_TTL_MS)
        return true
    }

    /** An error outlives the turn it ended; false while a choice holds the band. */
    fun message(text: String): Boolean {
        if (phase == Phase.CHOICE) return false
        reset()
        phase = Phase.MESSAGE
        fresh = true
        put("Live", text, "", null)
        return true
    }

    /** Leaves at once: nothing of the turn may overtake the question it is waiting on. */
    fun choice(model: NexusNotice) {
        reset()
        pacer.dropWaiting()
        phase = Phase.CHOICE
        shownAt = now()
        current = model.copy(transient = true, footer = cue().ifEmpty { null })
        sent(show(current!!))
    }

    fun choiceMade() {
        if (phase == Phase.CHOICE) phase = Phase.NONE
    }

    /** The title follows the sensors while the band covers their pin. */
    fun refreshCue() {
        val notice = current ?: return
        if (shownAt == null) return
        if (phase == Phase.CHOICE) {
            val footer = cue()
            if (notice.footer.orEmpty() == footer) return
            current = notice.copy(footer = footer)
            sent(pacer.update(NexusNoticeUpdate(footer = footer)))
        } else {
            val title = titled(label)
            if (notice.title == title) return
            current = notice.copy(title = title)
            sent(pacer.update(NexusNoticeUpdate(title = title)))
        }
    }

    /** Barge-in takes the turn's text away, never a choice or an error the wearer still needs. */
    fun interrupted() {
        if (phase == Phase.QUESTION || phase == Phase.ANSWER) hide()
    }

    fun hide() {
        if (shownAt != null) pacer.hide() else pacer.dropWaiting()
        reset()
        phase = Phase.NONE
        current = null
        shownAt = null
    }

    /** The wearer tapped the band: they have read it. */
    fun tapped() {
        if (phase == Phase.CHOICE || shownAt == null) return
        pacer.hide()
        gone()
        dismissed = true
    }

    fun closed(reason: NexusNoticeCloseReason) {
        if (phase == Phase.CHOICE) phase = Phase.NONE
        if (shownAt == null) return
        pacer.dropWaiting()
        gone()
        dismissed = reason == NexusNoticeCloseReason.USER
        replaced = reason == NexusNoticeCloseReason.REPLACED
    }

    /** The hub turned a message away after the SDK accepted it. */
    fun rejected() {
        val notice = current ?: return
        if (shownAt != null) sent(pacer.show(notice))
    }

    private fun quote(text: String) {
        quote = text
        val notice = current ?: return
        if (shownAt != null) put(label, notice.body.orEmpty(), footer(text), notice.ttlMs ?: STREAM_TTL_MS)
    }

    private fun begin() {
        if (turnOpen) return
        reset()
        turnOpen = true
        fresh = true
    }

    private fun reset() {
        hold?.cancel()
        turnOpen = false
        fresh = false
        quote = ""
        dismissed = false
        replaced = false
    }

    private fun gone() {
        hold?.cancel()
        shownAt = null
    }

    private fun put(label: String, body: String, footer: String, ttlMs: Long?, complete: Boolean = false) {
        this.label = label
        val previous = current
        // Interactive is what makes the glasses hold their display, which otherwise sleeps after
        // five seconds: a hands-free turn has no key press to light it.
        val next = NexusNotice(title = titled(label), body = body, footer = footer.ifEmpty { null },
            interactive = true, ttlMs = ttlMs, transient = phase != Phase.MESSAGE)
        current = next
        if (dismissed || replaced && !complete) return
        val since = shownAt
        if (previous == null || since == null || fresh || now() - since >= RENEW_AFTER_MS) {
            fresh = false
            replaced = false
            shownAt = now()
            sent(pacer.show(next))
        } else if (next != previous) {
            sent(pacer.update(NexusNoticeUpdate(
                title = next.title.takeIf { it != previous.title },
                body = next.body.takeIf { it != previous.body },
                footer = footer.takeIf { it != previous.footer.orEmpty() },
                ttlMs = ttlMs,
            )))
        }
    }

    /** A reply longer to hear than to read stays up to its last word, and a moment after. */
    private fun holdWhileSpeaking(readingMs: Long) {
        if (shownAt == null) return
        val readUntil = now() + readingMs
        hold = scope.launch {
            while (speaking()) {
                delay(HOLD_INTERVAL_MS)
                if (shownAt == null) return@launch
                pacer.update(NexusNoticeUpdate(ttlMs = (readUntil - now()).coerceAtLeast(SPOKEN_GRACE_MS)))
            }
        }
    }

    private fun sent(result: NexusSdkResult) {
        if (result != NexusSdkResult.SENT) shownAt = null
    }

    private fun titled(label: String) = listOf(label, cue()).filter(String::isNotEmpty).joinToString(" · ")

    private fun footer(question: String) =
        if (question.isBlank()) "" else "“${liveTail(question, NoticeSurfaceContract.MAX_FOOTER_CHARS - 2)}”"

    internal companion object {
        const val UPDATE_INTERVAL_MS = 280L
        /** About seven lines of the band's large text: one page. */
        const val QUESTION_CHARS = 200
        const val STREAM_TTL_MS = 15_000L
        const val RENEW_AFTER_MS = 75_000L
        const val HOLD_INTERVAL_MS = 3_000L
        const val SPOKEN_GRACE_MS = 4_000L
        private const val READING_PER_CHAR_MS = 75L
        private const val READING_MIN_MS = 8_000L

        fun readingMs(body: String) =
            (body.length * READING_PER_CHAR_MS).coerceIn(READING_MIN_MS, NoticeSurfaceContract.MAX_TTL_MS)
    }
}

private val LIVE_WHITESPACE = Regex("\\s+")

private fun liveText(text: String) = text.replace(LIVE_WHITESPACE, " ").trim()

/** The last [max] characters, from a word's start where the script has spaces. */
internal fun liveTail(text: String, max: Int): String {
    val line = liveText(text)
    if (line.length <= max) return line
    val tail = line.takeLast(max - 2)
    val word = tail.substringAfter(' ', tail).ifEmpty { tail }
    return "… " + word.dropWhile(Char::isLowSurrogate)
}
