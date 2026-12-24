package com.anezium.rokidbus.plugin.kakaotalk

import android.os.Handler
import android.os.Looper
import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageAction
import com.anezium.rokidbus.client.plugin.NexusPageActionMode
import com.anezium.rokidbus.client.plugin.NexusPageClosed
import com.anezium.rokidbus.client.plugin.NexusPageRequest
import com.anezium.rokidbus.client.plugin.NexusPageResult
import com.anezium.rokidbus.client.plugin.NexusPageVisibility
import com.anezium.rokidbus.client.plugin.NexusPluginService
import com.anezium.rokidbus.plugin.kakaotalk.nativebridge.mobile.Mobile
import com.anezium.rokidbus.shared.LinkStateBits
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class KakaoPluginService : NexusPluginService() {
    private val main = Handler(Looper.getMainLooper())
    private val requests = linkedMapOf<String, NexusPageRequest>()
    private val visible = mutableSetOf<String>()
    private val loaded = mutableSetOf<String>()
    private val answers = linkedMapOf<Triple<Long, Int, String>, NexusPageResult>()
    private var revision = 0L
    private var snapshot = KakaoSnapshot()
    private var session: Session? = null

    private inner class Session {
        private val refreshQueued = AtomicBoolean()
        val engine = Mobile.newEngine {
            if (refreshQueued.compareAndSet(false, true)) main.postDelayed({
                refreshQueued.set(false)
                if (session === this) readSnapshot(this)
            }, 200)
        }
    }

    override fun onNexusOpen() = Unit
    override fun onNexusInput(event: NexusInputEvent) = Unit
    override fun onNexusClose() { if (requests.isEmpty()) end() }

    override fun onNexusPageRequest(request: NexusPageRequest): NexusPage {
        requests[request.pageId] = request
        if (session == null) start()
        return render(request.pageId, request.minimumRevision ?: -1)
    }

    private fun start() {
        val active = Session()
        session = active
        snapshot = KakaoSnapshot()
        val path = kakaoProfilePath(this)
        worker.execute {
            val status = when {
                !Mobile.hasProfile(path) -> KakaoStatus.UNLINKED
                runCatching { active.engine.connect(path) }.isSuccess -> KakaoStatus.READY
                active.engine.signedOut() -> KakaoStatus.SIGNED_OUT
                else -> KakaoStatus.OFFLINE
            }
            if (status != KakaoStatus.READY) active.engine.close()
            main.post {
                if (session !== active) return@post
                if (status == KakaoStatus.READY) readSnapshot(active)
                else {
                    snapshot = KakaoSnapshot(status)
                    publish()
                }
            }
        }
    }

    private fun readSnapshot(active: Session) {
        worker.execute {
            val updated = runCatching { KakaoSnapshot.read(active.engine.snapshot()) }
                .getOrElse { KakaoSnapshot(KakaoStatus.OFFLINE) }
            main.post {
                if (session !== active || updated == snapshot) return@post
                snapshot = updated
                publish()
                visible.toList().forEach(::loadHistory)
                if (updated.status == KakaoStatus.OFFLINE) worker.execute { active.engine.close() }
            }
        }
    }

    private fun loadHistory(page: String) {
        val active = session ?: return
        val chat = KakaoPages.chat(page, snapshot) ?: return
        if (snapshot.status != KakaoStatus.READY || !loaded.add(chat.id)) return
        worker.execute {
            active.engine.loadHistory(chat.id)
            main.post { if (session === active) readSnapshot(active) }
        }
    }

    override fun onNexusPageVisibility(visibility: NexusPageVisibility) {
        val request = requests[visibility.pageId] ?: return
        if (request.sessionGeneration != visibility.sessionGeneration || request.frameIndex != visibility.frameIndex) return
        if (visibility.visible) {
            if (!visible.add(visibility.pageId)) return
            publish(visibility.pageId)
            loadHistory(visibility.pageId)
        } else visible -= visibility.pageId
    }

    override fun onNexusPageClosed(closed: NexusPageClosed) {
        val request = requests[closed.pageId] ?: return
        if (request.sessionGeneration != closed.sessionGeneration || request.frameIndex != closed.frameIndex) return
        requests.remove(closed.pageId)
        visible -= closed.pageId
        if (requests.isEmpty()) end()
    }

    override fun onNexusRegistrationState(result: Int) {
        if (result != PluginRegistrationResult.APPROVED) end()
    }

    override fun onNexusLinkState(state: Int) {
        if (state and (LinkStateBits.CXR_CONTROL_UP or LinkStateBits.SPP_DATA_UP) == 0) end()
    }

    override fun onNexusPageAction(action: NexusPageAction): NexusPageResult {
        if (action.actionId != KakaoPages.SEND || action.mode != NexusPageActionMode.COMPOSE ||
            action.typed != NexusActionType.ComposeSend) return NexusPageResult.rejected()

        val key = Triple(action.sessionGeneration, action.frameIndex, action.invocationId)
        answers[key]?.let { return it }
        val request = requests[action.pageId]
        val active = session
        val chat = KakaoPages.chat(action.pageId, snapshot)
        if (request == null || request.sessionGeneration != action.sessionGeneration ||
            request.frameIndex != action.frameIndex || action.pageId !in visible || active == null ||
            chat == null || snapshot.status != KakaoStatus.READY) return authorityLost()
        val body = action.text?.trim().orEmpty()
        if (body.isBlank() || body.length > KakaoPages.MAX_REPLY_CHARS) return NexusPageResult.rejected("Empty or oversized message")

        val dispatch = KakaoDispatch()
        worker.execute {
            if (dispatch.start()) {
                dispatch.finish(runCatching { active.engine.send(chat.id, chat.title, body) }.getOrDefault("unconfirmed"))
            }
        }
        val result = when (dispatch.await()) {
            "sent" -> NexusPageResult.done("Handed to KakaoTalk")
            "recipient_changed" -> authorityLost()
            "not_sent" -> NexusPageResult.rejected("Not sent · the room or connection is unavailable", NexusPageResult.CODE_NOT_SENT)
            else -> NexusPageResult.rejected("Unconfirmed · check KakaoTalk before repeating")
        }
        answers[key] = result
        // The SDK already deduplicates action IDs. Keep this local outcome cache
        // bounded by the lifetime of the page session as an additional guard.
        while (answers.size > 128) answers.remove(answers.keys.first())
        readSnapshot(active)
        return result
    }

    private fun authorityLost() = NexusPageResult.stale("Reopen the KakaoTalk conversation before sending", NexusPageResult.CODE_AUTHORITY_LOST)

    private fun render(pageId: String, floor: Long = -1): NexusPage.Content {
        revision = maxOf(revision + 1, floor + 1)
        return KakaoPages.render(pageId, revision, snapshot, nexusClient?.supportsLauncherInteractive() == true)
    }

    private fun publish() { visible.toList().forEach(::publish) }
    private fun publish(pageId: String) {
        requests[pageId]?.let { nexusClient?.publishPage(it, render(pageId)) }
    }

    private fun end() {
        session?.let { active ->
            active.engine.cancel()
            worker.execute { active.engine.close() }
        }
        session = null
        requests.clear()
        visible.clear()
        loaded.clear()
        answers.clear()
        snapshot = KakaoSnapshot()
    }

    override fun onDestroy() {
        end()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        val worker = Executors.newSingleThreadExecutor()
    }
}

/** An expired, queued Send must never start after its reply deadline. */
internal class KakaoDispatch {
    private val completion = CountDownLatch(1)
    private var started = false
    private var expired = false
    private var result: String? = null

    @Synchronized fun start(): Boolean {
        if (started || expired) return false
        started = true
        return true
    }

    @Synchronized fun finish(outcome: String) {
        result = outcome
        completion.countDown()
    }

    fun await(timeoutMs: Long = 5500): String {
        try {
            completion.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return synchronized(this) {
            expired = true
            result ?: if (started) "unconfirmed" else "not_sent"
        }
    }
}
