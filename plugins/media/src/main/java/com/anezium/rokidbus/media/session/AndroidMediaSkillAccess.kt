package com.anezium.rokidbus.media.session

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.anezium.rokidbus.plugin.media.MediaTransportOutcome
import com.anezium.rokidbus.plugin.media.MediaSkillAccess
import com.anezium.rokidbus.plugin.media.MediaSkillSession
import com.anezium.rokidbus.plugin.media.MediaSkills
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Skill calls use their own short-lived controller callback and never start the HUD monitor.
 * This class deliberately knows nothing of [MediaDeckMonitorHub], the activity publisher or
 * Media Deck's preferences: a skill reference names one session token, and a selection made
 * through it reaches only that token, freshly found among the live controllers. Nothing here can
 * retarget the HUD's player, turn on "Show in activities", subscribe a watcher, or touch the
 * revisions the activity offered as commands.
 */
internal class AndroidMediaSkillAccess(context: Context) : MediaSkillAccess {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(this.context, MediaDeckNotificationListenerService::class.java)
    private val main = Handler(Looper.getMainLooper())

    override fun hasAccess(): Boolean = isMediaDeckListenerEnabled(context)

    private fun controllers(): List<MediaController> = manager?.getActiveSessions(listener).orEmpty()

    override fun sessions(includeMetadata: Boolean): List<MediaSkillSession> {
        val controllers = controllers()
        val refs = references.forTokens(controllers.map { it.sessionToken }, SystemClock.elapsedRealtime())
        return controllers.mapIndexed { index, controller ->
            val ref = refs[index]
            val metadata = if (includeMetadata) controller.metadata else null
            val playback = controller.playbackState
            MediaSkillSession(ref, player(controller.packageName), state(playback),
                metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?.takeIf(String::isNotBlank) ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf(String::isNotBlank)
                    ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                canPlay = canPlay(playback?.state, playback?.actions ?: 0L))
        }
    }

    override fun transport(operation: String, reference: String, remainingMs: () -> Long, cancelled: () -> Boolean): MediaTransportOutcome {
        val token = references.token(reference) ?: return MediaTransportOutcome.STALE
        val result = AtomicReference<MediaTransportOutcome?>()
        val dispatch = AtomicReference(Dispatch.READY)
        val sentAt = AtomicLong(0L)
        val done = CountDownLatch(1)
        var controller: MediaController? = null
        val targetState = when (operation) {
            MediaSkills.PAUSE -> PlaybackState.STATE_PAUSED
            MediaSkills.RESUME -> PlaybackState.STATE_PLAYING
            else -> null
        }
        var observedState: Int? = null
        var originalQueueId: Long? = null
        var originalTrack: Track? = null
        val callback = object : MediaController.Callback() {
            private fun confirm(state: Int?) {
                result.compareAndSet(null, MediaTransportOutcome.Confirmed(MediaPlayback.phaseOf(state)))
                done.countDown()
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (dispatch.get() != Dispatch.SENT || state == null) return
                observedState = state.state
                if (state.state == targetState) confirm(state.state)
                else if (targetState == null && originalQueueId != null &&
                    state.activeQueueItemId != MediaSession.QueueItem.UNKNOWN_ID.toLong() &&
                    state.activeQueueItemId != originalQueueId) confirm(state.state)
                else if (operation == MediaSkills.PAUSE && state.state == PlaybackState.STATE_STOPPED) {
                    result.compareAndSet(null, MediaTransportOutcome.ACCEPTED)
                    done.countDown()
                }
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (dispatch.get() == Dispatch.SENT && originalTrack?.changedTo(track(metadata)) == true) {
                    confirm(observedState)
                }
            }

            override fun onSessionDestroyed() {
                result.compareAndSet(null, if (dispatch.get().sent)
                    MediaTransportOutcome.UNKNOWN else MediaTransportOutcome.STALE)
                done.countDown()
            }
        }
        val start = Runnable {
            try {
                when {
                    cancelled() -> result.set(MediaTransportOutcome.CANCELLED)
                    remainingMs() <= DEADLINE_MARGIN_MS -> result.set(MediaTransportOutcome.DEADLINE)
                    !hasAccess() -> result.set(MediaTransportOutcome.SETUP_REQUIRED)
                    else -> {
                        val target = controllers().find { it.sessionToken == token }
                        if (target == null) result.set(MediaTransportOutcome.STALE)
                        else {
                            val current = target.playbackState
                            when {
                                atTarget(operation, current?.state) -> result.set(MediaTransportOutcome.ALREADY_AT_TARGET)
                                current == null || !supports(operation, current.actions) ->
                                    result.set(MediaTransportOutcome.UNSUPPORTED)
                                !hasAccess() -> result.set(MediaTransportOutcome.SETUP_REQUIRED)
                                controllers().none { it.sessionToken == token } -> result.set(MediaTransportOutcome.STALE)
                                cancelled() -> result.set(MediaTransportOutcome.CANCELLED)
                                remainingMs() <= DEADLINE_MARGIN_MS -> result.set(MediaTransportOutcome.DEADLINE)
                                else -> {
                                    target.registerCallback(callback, main)
                                    controller = target
                                    if (targetState == null) {
                                        observedState = current.state
                                        originalQueueId = current.activeQueueItemId.takeUnless { it == MediaSession.QueueItem.UNKNOWN_ID.toLong() }
                                        originalTrack = track(target.metadata)
                                    }
                                    if (cancelled()) result.set(MediaTransportOutcome.CANCELLED)
                                    else if (remainingMs() <= DEADLINE_MARGIN_MS) result.set(MediaTransportOutcome.DEADLINE)
                                    else if (dispatch.compareAndSet(Dispatch.READY, Dispatch.SENDING)) {
                                        when (operation) {
                                            MediaSkills.PAUSE -> target.transportControls.pause()
                                            MediaSkills.RESUME -> target.transportControls.play()
                                            MediaSkills.NEXT -> target.transportControls.skipToNext()
                                            MediaSkills.PREVIOUS -> target.transportControls.skipToPrevious()
                                        }
                                        sentAt.set(SystemClock.elapsedRealtime())
                                        dispatch.set(Dispatch.SENT)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: SecurityException) {
                result.set(MediaTransportOutcome.SETUP_REQUIRED)
            } catch (_: Exception) {
                result.set(if (dispatch.get().sent)
                    MediaTransportOutcome.UNKNOWN else MediaTransportOutcome.UNAVAILABLE)
            }
            if (result.get() != null) done.countDown()
        }
        main.post(start)
        try {
            while (result.get() == null && !cancelled()) {
                val wait = (remainingMs() - DEADLINE_MARGIN_MS).coerceAtMost(100L)
                if (wait <= 0) break
                if (dispatch.get() == Dispatch.SENT &&
                    SystemClock.elapsedRealtime() - sentAt.get() >= CONFIRMATION_MS) break
                if (done.await(wait, TimeUnit.MILLISECONDS)) break
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            dispatch.compareAndSet(Dispatch.READY, Dispatch.ABORTED)
            main.removeCallbacks(start)
            main.post { controller?.unregisterCallback(callback) }
        }
        return result.get() ?: when (dispatch.get()) {
            Dispatch.SENT -> MediaTransportOutcome.ACCEPTED
            Dispatch.SENDING -> MediaTransportOutcome.UNKNOWN
            else -> if (cancelled()) MediaTransportOutcome.CANCELLED else MediaTransportOutcome.DEADLINE
        }
    }

    @Suppress("DEPRECATION")
    private fun player(packageName: String): String = runCatching {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault("").trim().ifBlank { packageName.substringAfterLast('.') }.take(80)

    private fun state(playback: PlaybackState?): String = MediaSkills.stateOf(MediaPlayback.phaseOf(playback?.state))

    private fun track(metadata: MediaMetadata?) = Track(
        metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf(String::isNotBlank),
        metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf(String::isNotBlank)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf(String::isNotBlank),
    )

    internal data class Track(val id: String?, val title: String?) {
        fun changedTo(other: Track): Boolean = when {
            id != null && other.id != null -> id != other.id
            else -> title != null && other.title != null && title != other.title
        }
    }

    companion object {
        fun canPlay(state: Int?, actions: Long): Boolean =
            (state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED) &&
                supports(MediaSkills.RESUME, actions)

        fun atTarget(operation: String, state: Int?): Boolean = when (operation) {
            MediaSkills.RESUME -> MediaPlayback.phaseOf(state) == MediaPlaybackPhase.PLAYING
            MediaSkills.PAUSE -> state == PlaybackState.STATE_PAUSED
            else -> false
        }

        fun supports(operation: String, actions: Long): Boolean {
            val mask = when (operation) {
                MediaSkills.PAUSE -> PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
                MediaSkills.RESUME -> PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE
                MediaSkills.NEXT -> PlaybackState.ACTION_SKIP_TO_NEXT
                MediaSkills.PREVIOUS -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
                else -> return false
            }
            return actions and mask != 0L
        }

        // A headless skill lease destroys its Service after each call; refs live until process death.
        private val references = MediaSkillReferences<MediaSession.Token>()
        const val DEADLINE_MARGIN_MS = 250L
        const val CONFIRMATION_MS = 2_500L
    }

    private enum class Dispatch(val sent: Boolean) { READY(false), SENDING(true), SENT(true), ABORTED(false) }
}
