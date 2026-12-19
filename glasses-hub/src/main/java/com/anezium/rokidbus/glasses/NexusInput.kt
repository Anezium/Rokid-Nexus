package com.anezium.rokidbus.glasses

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.anezium.rokidbus.glasses.input.InputArbiter
import com.anezium.rokidbus.glasses.input.InputContext
import com.anezium.rokidbus.glasses.input.InputDecision
import com.anezium.rokidbus.glasses.input.KeyEventAdapter
import com.anezium.rokidbus.glasses.input.LauncherBackend
import com.anezium.rokidbus.glasses.input.LauncherBackendSelection
import com.anezium.rokidbus.glasses.input.RawKeyEvent
import com.anezium.rokidbus.glasses.input.RoutedIntent
import com.anezium.rokidbus.glasses.session.SessionEvent
import com.anezium.rokidbus.glasses.session.SessionState

/**
 * Every key of the glasses goes through one [InputArbiter]: the accessibility filter, the ring,
 * the late replay of unclassified contacts, and the key dispatch of the Nexus windows. This is
 * the arbiter's Android side: it reads the hub's state and hands each routed key to its owner.
 */
internal object NexusInput {
    private val main = Handler(Looper.getMainLooper())
    private var service: AccessibilityService? = null

    /** The Android event being decided, for the owners that still take a `KeyEvent`. */
    private var current: KeyEvent? = null
    private val arbiter = InputArbiter(AndroidInputContext)
    private val tick = Runnable(::onTick)

    @Volatile
    var backend: LauncherBackend = LauncherBackend.DEFAULT
        private set

    @Volatile
    private var selection: LauncherBackendSelection? = null

    /** What a negotiated bundle selects when nobody chose; fixed for the life of the process. */
    @Volatile
    private var bundleDefault = LauncherBackend.BUNDLE_DEFAULT

    /** Plan 028a §8.3 over the persisted choices and last announced bundle, never the live link. */
    private fun selection(context: Context): LauncherBackendSelection =
        selection ?: synchronized(this) {
            selection ?: LauncherBackendSelection(ActivityPresentationSettings.backendStore(context), ::switchTo, bundleDefault)
                .also { selection = it }
        }

    /**
     * For tests: the state of a new process whose bundle default is [default], so an offline boot
     * can be driven through the host. Nothing is resolved until the service connects.
     */
    internal fun restartProcess(default: LauncherBackend) {
        synchronized(this) {
            bundleDefault = default
            selection = null
            backend = LauncherBackend.DEFAULT
        }
    }

    fun onServiceConnected(service: AccessibilityService) {
        this.service = service
        // A boot before the phone connects resolves from what the last announcement left.
        backend = selection(service).current()
        ActivityController.onLauncherBackendChanged()
        log("Launcher backend=${backend.name}")
    }

    /**
     * The phone announced its capabilities: [value] is its explicit backend, null for no opinion,
     * and [negotiatedBundleVersion] the launcher bundle both hubs share by this announcement. Both
     * are recorded apart from the glasses' own choice, which the phone's outranks without erasing.
     * A link loss never comes here, so it never moves the launcher or aborts an open session.
     */
    fun onPhoneAnnounced(context: Context, value: String?, negotiatedBundleVersion: Int) {
        selection(context).onPhoneAnnounced(value, negotiatedBundleVersion)
    }

    fun onServiceDestroyed() {
        main.removeCallbacks(tick)
        arbiter.reset()
        arbiter.forgetPresses()
        service = null
    }

    /** A key the accessibility filter sees, before any window does. */
    fun onKey(event: KeyEvent): Boolean = decide(event) { arbiter.onKey(it) }

    /** A key delivered to a Nexus window: only a press the filter never routed is decided here. */
    fun onWindowKey(event: KeyEvent): Boolean = decide(event) { arbiter.onWindowKey(it) }

    /** The ring bridge's launcher action: the session the temple's triple tap opens, or its close. */
    fun toggleSession(): String {
        if (service == null) return "show failed: accessibility service not connected"
        if (NexusSession.state != SessionState.Closed) {
            NexusSession.dispatch(SessionEvent.Abort)
            return "hidden"
        }
        return if (openSession()) "shown" else "not opened: refused by the session"
    }

    /** Opens the session launcher or keeps an open one; false means no session launcher is up. */
    fun openSession(): Boolean {
        if (backend != LauncherBackend.SESSION || service == null) return false
        if (NexusSession.state == SessionState.Closed) {
            NexusSession.dispatch(SessionEvent.TripleTap(SystemClock.uptimeMillis(), arbiter.underneath()))
        }
        return NexusSession.state != SessionState.Closed
    }

    /** The glasses' own explicit choice: stored as `launcher.backend`, applied unless the phone's outranks it. */
    fun setBackend(context: Context, next: LauncherBackend) {
        val effective = selection(context).onGlassesChoice(next)
        if (effective != next) log("Launcher backend ${next.name} stored; the phone's explicit ${effective.name} applies")
    }

    /**
     * Switches the launcher backend. The active one closes first, so at most one launcher ever
     * has a window and only the new one receives the global gesture. No setting is touched.
     */
    private fun switchTo(next: LauncherBackend) {
        runOnMain {
            if (next == backend) return@runOnMain
            when (backend) {
                LauncherBackend.LEGACY -> if (LauncherOverlayRenderer.isShown()) LauncherOverlayRenderer.hide()
                LauncherBackend.SESSION -> NexusSession.dispatch(SessionEvent.Abort)
            }
            backend = next
            arbiter.reset()
            scheduleTick()
            ActivityController.onLauncherBackendChanged()
            log("Launcher backend=${next.name}")
        }
    }

    private inline fun decide(event: KeyEvent, route: (RawKeyEvent) -> InputDecision): Boolean {
        val outer = current
        current = event
        try {
            return route(event.toRawKeyEvent()).consumed
        } finally {
            current = outer
            scheduleTick()
        }
    }

    private fun onTick() {
        arbiter.onTick(SystemClock.uptimeMillis())
        scheduleTick()
    }

    private fun scheduleTick() {
        main.removeCallbacks(tick)
        arbiter.nextDeadlineMs()?.let { main.postAtTime(tick, it) }
    }

    private fun openLegacyLauncher(): Boolean {
        val context = service ?: return false
        if (!LauncherOverlayRenderer.isShown()) LauncherOverlayRenderer.show(context)
        return true
    }

    /**
     * The ring's existing precedence. Claimed keys change notice state. While the band owns the
     * ring, every other R08 key stops here as a no-op so neither the bridge nor an underlying
     * Nexus layer can drive hidden native UI. It is asked before the launcher because the band
     * is drawn on top of it: a paged notice that arrives over an open launcher is what the
     * wearer is reading, and turning its pages must not scroll a tile row they cannot see.
     */
    private fun deliverRingKey(keyCode: Int, eventTimeMs: Long) {
        when {
            NoticeController.claimsRingKey(keyCode) -> NoticeController.handleRingKey(keyCode, eventTimeMs)
            NoticeController.ownsRingInput() -> Unit
            LauncherOverlayRenderer.isShown() -> LauncherOverlayRenderer.handleRingKey(keyCode, eventTimeMs)
            SurfaceController.activeSurface() != null -> SurfaceController.handleRingKey(keyCode, eventTimeMs)
            else -> Unit
        }
    }

    private object AndroidInputContext : InputContext {
        override val backend: LauncherBackend get() = NexusInput.backend
        override val editableFocused: Boolean get() = SurfaceController.hasFocusedEditableSurface()
        override val sessionGate: Boolean get() = NexusSession.state is SessionState.Opening
        override val sessionOpen: Boolean
            get() = NexusSession.state.let { it != SessionState.Closed && it !is SessionState.Opening }
        override val sessionGeneration: Long get() = NexusSession.generation

        // The plan's armed notice: interactive, action-bearing, paged or backdrop. It reads false
        // while the camera overlay or an open session suppresses the band.
        override val noticeArmed: Boolean get() = NoticeController.ownsRingInput()
        override val captureActive: Boolean get() = NexusSession.captureActive
        override val legacyShown: Boolean get() = LauncherOverlayRenderer.isShown()
        override val surfaceOwnsKeys: Boolean get() = SurfaceController.activeSurface() != null
        override val activeSurfaceId: String? get() = SurfaceController.activeSurface()?.surfaceId
        override val nativeInFront: Boolean get() = !surfaceOwnsKeys && !legacyShown

        override fun noticeHandles(event: RawKeyEvent): Boolean =
            current?.let(NoticeKeyDispatcher::handleKeyEvent) == true

        override fun deliver(intent: RoutedIntent): Boolean = when (intent) {
            is RoutedIntent.ToSession -> {
                NexusSession.dispatch(intent.event)
                true
            }
            is RoutedIntent.ToLegacyLauncher ->
                if (intent.open) openLegacyLauncher() else current?.let(LauncherOverlayRenderer::handleKeyEvent) == true
            is RoutedIntent.ToSurface ->
                if (intent.unclassifiedContact) {
                    // Deliberately never the notice: a band is answered once, and this contact
                    // was never classified as a tap by the firmware.
                    SurfaceController.forwardSurfaceInput(TripleTapDetector.KEYCODE_NOTIFICATION, KeyEvent.ACTION_DOWN)
                } else {
                    current?.let(SurfaceController::handleKeyEvent) == true
                }
            is RoutedIntent.ToRing -> {
                deliverRingKey(intent.key.keyCode, intent.key.eventTime)
                true
            }
            is RoutedIntent.ToNotice, RoutedIntent.PassThrough -> false
        }
    }
}

private fun KeyEvent.toRawKeyEvent(): RawKeyEvent =
    KeyEventAdapter.from(keyCode, action, repeatCount, eventTime, downTime, deviceId, device?.name)
