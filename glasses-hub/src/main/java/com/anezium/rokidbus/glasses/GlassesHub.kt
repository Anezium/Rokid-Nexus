package com.anezium.rokidbus.glasses

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import com.anezium.rokidbus.client.IBusCallback
import com.anezium.rokidbus.client.IBusService
import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.client.ui.NexusGlyphs
import com.anezium.rokidbus.client.ui.NexusPluginIcons
import com.anezium.rokidbus.glasses.page.HubIconSource
import com.anezium.rokidbus.shared.ActivitySurfaceContract
import com.anezium.rokidbus.shared.AmbientPreferencesContract
import com.anezium.rokidbus.shared.AnimationScales
import com.anezium.rokidbus.shared.BusCapabilityBits
import com.anezium.rokidbus.shared.BusConstants
import com.anezium.rokidbus.shared.BusEnvelope
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.ComposeContract
import com.anezium.rokidbus.shared.EditableSurfaceContract
import com.anezium.rokidbus.shared.FrameProtocol
import com.anezium.rokidbus.shared.RenderedMapContract
import com.anezium.rokidbus.shared.SppKeyProvisioning
import com.anezium.rokidbus.shared.GlassesAccessibilityCheckContract
import com.anezium.rokidbus.shared.GlassesHubCapabilitiesContract
import com.anezium.rokidbus.shared.GlassesKeyboardContract
import com.anezium.rokidbus.shared.GlassesKeyboardReply
import com.anezium.rokidbus.shared.GlassesRepairContract
import com.anezium.rokidbus.shared.GlyphContract
import com.anezium.rokidbus.shared.LauncherInteractiveContract
import com.anezium.rokidbus.shared.ImageSurfaceContract
import com.anezium.rokidbus.ink.InkWire
import com.anezium.rokidbus.shared.LinkStateBits
import com.anezium.rokidbus.shared.GlassesFilesContract
import com.anezium.rokidbus.shared.NativeAppContract
import com.anezium.rokidbus.shared.PhoneHubCapabilities
import com.anezium.rokidbus.shared.PhoneHubCapabilitiesContract
import com.anezium.rokidbus.shared.NoticeSurfaceContract
import com.anezium.rokidbus.shared.PinSurfaceContract
import com.anezium.rokidbus.shared.RemoteInputContract
import com.anezium.rokidbus.shared.RemoteNavigationContract
import com.anezium.rokidbus.shared.RemotePointerContract
import com.anezium.rokidbus.shared.SetupNoteContract
import com.anezium.rokidbus.shared.SetupNoteMessage
import com.anezium.rokidbus.shared.SetupPairingOfferContract
import com.anezium.rokidbus.shared.SetupStage
import com.anezium.rokidbus.shared.TtsContract
import com.anezium.rokidbus.shared.WirelessAdbAction
import com.anezium.rokidbus.shared.WirelessAdbContract
import com.anezium.rokidbus.shared.WirelessAdbReply
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.plugin.PathRules
import com.anezium.rokidbus.shared.GlassesFilesHotspotPolicy
import com.anezium.rokidbus.shared.GlassesFilesRequest
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val MANUAL_CONNECT_PORT_WAIT_MS = 2_000L

internal fun SelfArmManualAction.connectPortWaitTimeoutMs(): Long =
    if (this == SelfArmManualAction.OPEN_WIRELESS_DEBUGGING ||
        this == SelfArmManualAction.OPEN_PAIRING_DIALOG
    ) {
        MANUAL_CONNECT_PORT_WAIT_MS
    } else {
        0L
    }

object GlassesHub {
    private const val LOCAL_BINARY_MAX_BYTES = 512 * 1024
    private const val WIRELESS_ADB_REQUEST_SLOTS = 2
    internal const val LOHS_REVERSE_JOIN_TIMEOUT_MS = 15_000L

    data class LauncherEntry(
        val id: String,
        val displayName: String,
        val iconKey: String? = null,
        /** The page version the phone vouches this approved plugin provides; 0 for none. */
        val pageSessionVersion: Int = 0,
        /** False for a page provider without a full app (bundle v7): its row opens its pages, never an immersion. */
        val launchable: Boolean = true,
    )

    private data class Registration(
        val clientId: String,
        val prefixes: List<String>,
        val uid: Int,
        val trusted: Boolean,
        val callbackBinder: IBinder,
        val callback: IBusCallback,
        val deathRecipient: IBinder.DeathRecipient,
    )

    private val started = AtomicBoolean(false)
    private val audioBusIngressLogged = AtomicBoolean(false)
    private val registrations = CopyOnWriteArrayList<Registration>()
    private val launcherListeners = CopyOnWriteArrayList<(List<LauncherEntry>) -> Unit>()
    private val pluginGlyphCache = PluginGlyphCache()
    @Volatile private var filesHotspotBatch: String? = null
    private var filesHotspotLease: GlassesFilesHotspotJoin.Lease? = null
    private val filesHotspotCleanup = GlassesFilesHotspotCleanup()
    @Volatile private var filesHotspotTouchedAt = 0L
    @Volatile private var phoneFilesHotspotSupported = false
    @Volatile private var wifiOwnership: GlassesWifiOwnership? = null
    // A lambda, not a method reference: the :camera process also loads this object, and a
    // reference would drag MediaSyncEngine's class init (and its executor thread) in with it.
    private val cameraSessionTracker = CameraSessionTracker { active ->
        MediaSyncEngine.onCameraSessionChanged(active)
        appContext?.let { context ->
            wifiRequestExecutor.execute {
                if (active) {
                    cancelPendingWifiDisable("camera_session_opened")
                    GlassesFilesService.onCameraStarted()
                    filesHotspotBatch?.let { endFilesHotspot(context, it) }
                } else {
                    reconcileWifiOwnership(
                        context = context,
                        trigger = "camera_session_closed",
                        cameraGraceRequested = true,
                    )
                }
            }
        }
    }
    private val autoEnrollAttempted = AtomicBoolean(false)
    private val wifiEnableA11yInFlight = AtomicBoolean(false)
    private val wifiEnableReleasePending = AtomicBoolean(false)
    private val wifiRequestExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "RokidNexusWifi").apply { isDaemon = true }
    }
    private val setupCapabilitiesExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "RokidNexusSetupCapabilities").apply { isDaemon = true }
    }
    private val filesHotspotCleanupExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "RokidNexusFilesCleanup").apply { isDaemon = true }
    }
    private val wirelessAdbExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RokidNexusWirelessAdb").apply { isDaemon = true }
    }
    private val manualConnectPortReporter = SelfArmConnectPortReporter(
        waitForPort = { timeoutMs ->
            SelfArmWirelessAdbController.waitForWirelessPort(timeoutMs)
        },
    )
    private val wirelessAdbSlots = Semaphore(WIRELESS_ADB_REQUEST_SLOTS, true)
    private val setupCapabilitiesLock = Any()
    private var wifiDisableFuture: ScheduledFuture<*>? = null
    private var setupCapabilitiesFuture: ScheduledFuture<*>? = null
    private var manualSetupScreenLock: PowerManager.WakeLock? = null
    @Volatile private var launcherEntries: List<LauncherEntry> = emptyList()
    @Volatile private var appContext: Context? = null
    @Volatile private var cxrUp = false
    @Volatile private var phoneConnected = false
    @Volatile private var remotePhoneCapabilities = PhoneHubCapabilities(0, null)
    @Volatile private var remoteRenderedMaps = false
    /** The last announcement negotiated the launcher bundle; a link loss does not change it. */
    @Volatile private var launcherBundleAnnounced = false

    private val aidl = object : IBusService.Stub() {
        override fun apiVersion(): Int = BusConstants.API_VERSION

        override fun register(clientId: String, pathPrefixes: Array<out String>, cb: IBusCallback) {
            val callingUid = Binder.getCallingUid()
            if (callingUid != Process.myUid() && !isDebuggableBuild()) {
                log("legacy client registration rejected status=release_external")
                return
            }
            val cleanPrefixes = pathPrefixes.mapNotNull(PathRules::normalizeAbsolute)
            if (cleanPrefixes.size != pathPrefixes.size) return
            if (callingUid != Process.myUid()) {
                log("legacy client registration allowed status=debug_compatibility")
            }
            addRegistration(clientId, cleanPrefixes, callingUid, cb)
        }

        override fun unregister(cb: IBusCallback) {
            removeRegistrationsByBinder(cb.asBinder(), "client_unregister")
        }

        override fun send(path: String, id: String, payload: ByteArray) {
            val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrElse { JSONObject() }
            routeLocal(BusEnvelope(path = path, id = id, payload = json), Binder.getCallingUid())
        }

        override fun sendBinary(path: String, id: String, meta: ByteArray, data: ByteArray) {
            val json = runCatching { JSONObject(String(meta, Charsets.UTF_8)) }.getOrElse { JSONObject() }
            routeLocal(BusEnvelope(path = path, id = id, payload = json, binary = data), Binder.getCallingUid())
        }

        override fun linkState(): Int = this@GlassesHub.linkState()

        override fun capabilities(): Int =
            supportedPhoneCapabilities(remotePhoneCapabilities.features)

        override fun registerPlugin(packageName: String, pluginId: String, cb: IBusCallback): Int =
            PluginRegistrationResult.DENIED

        /** Nothing is ever approved here, since [registerPlugin] denies everything. */
        override fun approvedCapabilities(pluginId: String): String = ""
    }

    fun start(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        GlassesKeyboardKeeper.start(applicationContext)
        AmbientPreferences.start(applicationContext)
        RemoteInputHubBridge.initialize { path, payload ->
            sendRemote(BusEnvelope(path = path, payload = payload)) == null
        }
        RemotePointerHubBridge.initialize { path, payload ->
            sendRemote(BusEnvelope(path = path, payload = payload)) == null
        }
        if (wifiOwnership == null) {
            synchronized(this) {
                if (wifiOwnership == null) {
                    wifiOwnership = GlassesWifiOwnership(GlassesWifiLeaseStore(applicationContext))
                }
            }
        }
        if (started.compareAndSet(false, true)) {
            log("Glasses hub starting")
            wirelessAdbExecutor.execute {
                WirelessAdbController.restorePairingExpiry(applicationContext)
            }
            SppServerManager.ensureStarted(context.applicationContext)
            com.anezium.rokidbus.glasses.audio.GlassesAudioRelayServer.ensureStarted(context.applicationContext)
            CxrBusBridge.start(context.applicationContext)
            // Rokid's firmware blocks MY_PACKAGE_REPLACED (and other manifest broadcasts)
            // to third-party apps, so BootReceiver cannot re-arm accessibility after an
            // update. Every process entry point funnels through here — including the
            // launcher's boot auto-open — making this the reliable re-arm hook.
            AccessibilityRearmWatcher.start(context.applicationContext, "hub_start")
            MediaSyncEngine.start(context.applicationContext)
            GlassesFilesService.start(context.applicationContext)
            requestWifiOwnershipReconciliation(applicationContext, "hub_start")
            filesHotspotCleanupExecutor.execute {
                SelfArmCommandBridgeClient.cleanupFilesNetworks(applicationContext)
            }
        }
    }

    fun binder(context: Context): IBinder {
        start(context)
        return aidl
    }

    fun onSppConnected(connected: Boolean) {
        phoneConnected = connected || CxrBusBridge.isUp()
        NexusSession.onPhoneLink(phoneConnected)
        ActivityController.onPhoneLink(phoneConnected)
        // CXR stayed: only the pages that needed SPP are lost.
        if (!connected && phoneConnected) {
            NexusSession.onDataPlaneLost()
            // Geometry and heading only travel over SPP: a map frozen at its last fix would keep
            // claiming a live position while the text guidance moves on.
            RouteLive.clear()
        }
        if (!phoneConnected) {
            clearRemotePhoneCapabilities()
            AssistantDisplayEpisode.end(DisplayHoldReleaseReason.LINK_LOSS)
            RemotePointerHubBridge.onLinkLost()
            SurfaceController.onPhoneLinkLost()
            NoticeController.onPhoneLinkLost()
            RouteLive.clear()
            AmbientPreferences.onLinkLost()
        }
        notifyLinkState()
        if (connected) {
            TtsController.onPhoneLinkAvailable()
            announceRendererCapabilities()
            RemoteInputHubBridge.onLinkAvailable()
        }
    }

    fun onCxrState(connected: Boolean) {
        cxrUp = connected
        phoneConnected = connected || SppServerManager.isConnected()
        NexusSession.onPhoneLink(phoneConnected)
        ActivityController.onPhoneLink(phoneConnected)
        if (!phoneConnected) {
            clearRemotePhoneCapabilities()
            AssistantDisplayEpisode.end(DisplayHoldReleaseReason.LINK_LOSS)
            RemotePointerHubBridge.onLinkLost()
            SurfaceController.onPhoneLinkLost()
            NoticeController.onPhoneLinkLost()
            RouteLive.clear()
            AmbientPreferences.onLinkLost()
        }
        notifyLinkState()
        if (connected) {
            TtsController.onPhoneLinkAvailable()
            announceRendererCapabilities()
            RemoteInputHubBridge.onLinkAvailable()
        }
    }

    fun onRemoteEnvelope(envelope: BusEnvelope) {
        if (envelope.path == com.anezium.rokidbus.shared.GlassesRepairHotspotContract.PATH) {
            SelfArmHotspotRecovery.onEnvelope(envelope)
            return
        }
        if (BusPaths.isAudioRelayPath(envelope.path)) {
            if (audioBusIngressLogged.compareAndSet(false, true)) log("Dropped audio relay traffic on bus ingress")
            return
        }
        if (SppKeyProvisioning.isReserved(envelope.path)) return
        // File chunks arrive dozens per second; the SPP reader already logs each frame.
        if (envelope.path != GlassesFilesContract.DATA_PATH) log("remote RX ${envelope.path} id=${envelope.id}")
        if (GlassesFilesContract.isFilesPath(envelope.path)) {
            // A user-driven transfer is foreign traffic to photo sync, which backs off around it.
            MediaSyncEngine.trafficMonitor.note(envelope.path)
            // Anything else in the subtree is dropped here, never handed to local subscribers.
            if (!GlassesFilesService.handle(envelope)) log("files route dropped path=${envelope.path}")
            return
        }
        // Page answers go to the session alone, before any generic route; no plugin subscribes to them.
        if (PathRules.isPagePath(envelope.path)) {
            if (envelope.binary == null) {
                NexusSession.onRemotePage(PathRules.normalizeAbsolute(envelope.path) ?: envelope.path, envelope.payload)
            }
            return
        }
        if (envelope.path == RemoteInputContract.COMMAND_PATH ||
            envelope.path == RemoteNavigationContract.REQUEST_PATH
        ) {
            val handled = envelope.binary == null &&
                RemoteInputHubBridge.handle(envelope.path, envelope.payload)
            if (!handled) sendRemote(errorEnvelope(envelope.id, "INVALID_CORE_REQUEST"))
            return
        }
        if (envelope.path == RemotePointerContract.COMMAND_PATH) {
            val handled = envelope.binary == null && RemotePointerHubBridge.handle(envelope.payload)
            if (!handled) sendRemote(errorEnvelope(envelope.id, "INVALID_CORE_REQUEST"))
            return
        }
        if (envelope.path == NativeAppContract.REQUEST_PATH) {
            val context = appContext
            val handled = context != null && envelope.binary == null &&
                NativeAppsController.handle(context, envelope.payload) { payload ->
                    sendRemote(
                        BusEnvelope(
                            path = NativeAppContract.RESULT_PATH,
                            id = envelope.id,
                            payload = payload,
                        ),
                    ) == null
                }
            if (!handled) sendRemote(errorEnvelope(envelope.id, "INVALID_NATIVE_APP_REQUEST"))
            return
        }
        if (envelope.path == BusPaths.HUB_CAPABILITIES) {
            updateRemotePhoneCapabilities(envelope.payload)
            return
        }
        // Launcher-bundle traffic from the phone reaches the session alone, never anyone else. A
        // policy may arrive before the phone's capabilities do, so it is kept either way: the
        // quick gate itself requires the negotiated bundle, and a result matches only a command
        // these glasses sent, which they send only over the bundle.
        if (envelope.path == BusPaths.CORE_POLICY_QUICK_ACTIONS || envelope.path == BusPaths.ACTIVITY_RESULT ||
            envelope.path == BusPaths.CORE_LAUNCHER_FAVOURITES
        ) {
            when {
                envelope.binary != null -> log("launcher bundle message dropped path=${envelope.path}")
                envelope.path == BusPaths.ACTIVITY_RESULT -> NexusSession.onActivityResult(envelope.payload)
                envelope.path == BusPaths.CORE_LAUNCHER_FAVOURITES -> NexusSession.onLauncherFavourites(envelope.payload, appContext)
                else -> NexusSession.onQuickActionPolicy(envelope.payload)
            }
            return
        }
        // Navigation geometry and heading (owner stamped by the phone) and the ambient preferences
        // (trusted hub-to-hub): each has one consumer here, and each gates on the bundle itself.
        if (envelope.path == BusPaths.ACTIVITY_GEOMETRY || envelope.path == BusPaths.ACTIVITY_HEADING ||
            envelope.path == AmbientPreferencesContract.SIZES_PATH || envelope.path == AmbientPreferencesContract.POLICY_PATH
        ) {
            when {
                envelope.binary != null -> log("launcher bundle message dropped path=${envelope.path}")
                envelope.path == BusPaths.ACTIVITY_GEOMETRY -> RouteLive.onGeometry(envelope.payload)
                envelope.path == BusPaths.ACTIVITY_HEADING -> RouteLive.onHeading(envelope.payload)
                envelope.path == AmbientPreferencesContract.SIZES_PATH -> AmbientPreferences.onSizes(envelope.payload)
                else -> AmbientPreferences.onPolicy(envelope.payload)
            }
            return
        }
        // Notification history and composer traffic: the session alone. The phone stamped the
        // withdraw's owner; the purge and the capture engines are trusted hub-to-hub routes.
        if (envelope.path == BusPaths.NOTICE_WITHDRAW || envelope.path == BusPaths.CORE_NOTICE_PURGE ||
            envelope.path in ComposeContract.phoneToGlassesPaths
        ) {
            when {
                envelope.binary != null -> log("launcher bundle message dropped path=${envelope.path}")
                envelope.path == BusPaths.NOTICE_WITHDRAW -> NexusSession.onNoticeWithdraw(envelope.payload)
                envelope.path == BusPaths.CORE_NOTICE_PURGE -> NexusSession.onNoticePurge(envelope.payload)
                else -> NexusSession.onCompose(envelope.path, envelope.payload)
            }
            return
        }
        if (envelope.path == BusPaths.GLASSES_SELFARM_MANUAL) {
            handleManualSelfArmRequest(envelope)
            return
        }
        if (envelope.path == BusPaths.GLASSES_SETUP_PAIRING_RESULT) {
            val validation = SetupPairingOfferContract.validateResult(envelope.payload)
            if (validation !is SetupPairingOfferContract.ResultValidationResult.Valid) {
                log("phone-assisted pairing result ignored reason=INVALID_RESULT")
                return
            }
            val dispatched = appContext?.let { context ->
                RokidBusAccessibilityService.onPhoneAssistedPairingResult(
                    context,
                    validation.result,
                )
            } == true
            if (!dispatched) {
                log("phone-assisted pairing result ignored reason=NO_LIVE_SERVICE")
            }
            return
        }
        if (envelope.path == BusPaths.GLASSES_ASSISTANT_DISMISS) {
            val serviceConnected = RokidBusAccessibilityService.requestNativeAssistantDismiss()
            log("native assistant dismiss armed serviceConnected=$serviceConnected")
            return
        }
        if (envelope.path == BusPaths.GLASSES_REPAIR_CONFIG) {
            val context = appContext
            val enabled = GlassesRepairContract.autoRepairFromConfig(envelope.payload)
            if (context == null || enabled == null) {
                log("glassesRepairConfig ignored reason=invalid_payload_or_no_context")
                return
            }
            SelfArmBootRepairStore.setAutoRepairEnabled(context, enabled)
            SelfArmHotspotRecovery.configured(context, envelope.payload)
            log("glassesRepairConfig autoRepair=$enabled")
            return
        }
        if (envelope.path == BusPaths.GLASSES_REPAIR_REQUEST) {
            val context = appContext
            if (context == null) {
                sendRemote(errorEnvelope(envelope.id, "HUB_NOT_READY"))
                return
            }
            val pairingAware = GlassesRepairContract.requestIsPairingAware(envelope.payload)
            val mode = GlassesRepairContract.modeFromRequest(envelope.payload)
            val onRepairResult: (String) -> Unit = { verdict ->
                val result = GlassesRepairContract.resultForRequester(verdict, pairingAware)
                // Read in the same call that started the pairing, so it names that run.
                val pairingSessionId = SelfArmOnboardingStore.currentActiveSessionId(context)
                    .takeIf {
                        pairingAware &&
                            result == GlassesRepairContract.RESULT_PAIRING_PENDING &&
                            SelfArmOnboardingStore.isPairingRequested(context, it)
                    }
                val error = sendRemote(
                    BusEnvelope(
                        path = BusPaths.GLASSES_REPAIR_REPLY,
                        id = envelope.id,
                        payload = GlassesRepairContract.replyToJson(
                            result,
                            mode = mode.takeIf { pairingAware },
                            pairingSessionId = pairingSessionId,
                        ),
                    ),
                )
                log("glassesRepair result=$result verdict=$verdict replyError=${error ?: "none"}")
            }
            if (mode != GlassesRepairContract.MODE_REPAIR ||
                !SelfArmHotspotRecovery.start(context, automatic = false, onRepairResult)) {
                SelfArmBootRepairCoordinator.runOwnerRepair(context, mode = mode, onResult = onRepairResult)
            }
            return
        }
        if (envelope.path == BusPaths.GLASSES_ACCESSIBILITY_CHECK_REQUEST) {
            val context = appContext
            if (context == null) {
                sendRemote(errorEnvelope(envelope.id, "HUB_NOT_READY"))
                return
            }
            val scan = scanAccessibilityServices(context)
            val animationScales = AnimationScales.read(context.contentResolver)
            val error = sendRemote(
                BusEnvelope(
                    path = BusPaths.GLASSES_ACCESSIBILITY_CHECK_REPLY,
                    id = envelope.id,
                    payload = GlassesAccessibilityCheckContract.replyToJson(
                        scan.foreign,
                        scan.nexusEnabled,
                        animationScales,
                    ),
                ),
            )
            log(
                "accessibilityCheck foreign=${scan.foreign.size} " +
                    "nexusEnabled=${scan.nexusEnabled} " +
                    "animationScalesOff=${animationScales.disabled.size} replyError=${error ?: "none"}",
            )
            return
        }
        if (envelope.path == BusPaths.GLASSES_KEYBOARD_REQUEST) {
            GlassesKeyboardKeeper.post { handleKeyboardRequest(envelope) }
            return
        }
        if (envelope.path == BusPaths.WIRELESS_ADB_REQUEST) {
            handleWirelessAdbRequest(envelope)
            return
        }
        MediaSyncEngine.trafficMonitor.note(envelope.path)
        if (envelope.path == BusPaths.MEDIA_SYNC_CONFIG) {
            MediaSyncEngine.onConfig(envelope.payload)
            return
        }
        if (envelope.path == BusPaths.MEDIA_SYNC_TRIGGER) {
            MediaSyncEngine.onTriggerRequest()
            return
        }
        if (BusPaths.isMediaSyncTransferPath(envelope.path)) {
            MediaSyncEngine.onTransferEnvelope(envelope.path, envelope.payload)
            return
        }
        if (PhoneBatteryController.handleEnvelope(envelope)) return
        appContext?.let { context ->
            if (TtsController.handleEnvelope(context, envelope)) return
            if (PinController.handlePinEnvelope(envelope)) return
            if (NoticeController.handleNoticeEnvelope(context, envelope)) return
            if (ActivityController.handleActivityEnvelope(context, envelope)) return
            if (SurfaceController.handleSurfaceEnvelope(context, envelope)) return
        }
        if (envelope.path == BusPaths.LAUNCHER_LIST) {
            updateLauncherEntries(envelope.payload)
            return
        }
        if (envelope.path == BusPaths.LAUNCHER_GLYPHS) {
            updateLauncherGlyphs(envelope.payload)
            return
        }
        if (deliverLocal(envelope)) return
        if (envelope.path == BusPaths.ERROR) {
            log("dropping undeliverable remote error id=${envelope.id}")
            return
        }
        if (envelope.binary != null) {
            log("dropping undeliverable binary ${envelope.path} id=${envelope.id}; no live registration")
            return
        }
        val context = appContext
        if (context != null && GlassesClientSupervisor.enqueue(context, envelope)) return
        sendRemote(errorEnvelope(envelope.id, "NO_LOCAL_CLIENT"))
    }

    private fun handleWirelessAdbRequest(envelope: BusEnvelope) {
        val pluginId = WirelessAdbContract.pluginId(envelope.payload)
        val action = WirelessAdbContract.requestAction(envelope.payload)
        if (pluginId == null || action == null || envelope.binary != null) {
            log("wireless ADB request rejected reason=INVALID_REQUEST")
            if (pluginId != null) {
                sendWirelessAdbReply(
                    envelope.id,
                    pluginId,
                    WirelessAdbReply(
                        action = action ?: WirelessAdbAction.STATUS,
                        success = false,
                        wifiConnected = false,
                        enabled = false,
                        pairingActive = false,
                        errorCode = "INVALID_REQUEST",
                        message = "The wireless debugging request was invalid.",
                    ),
                )
            }
            return
        }
        val context = appContext
        if (context == null) {
            sendWirelessAdbReply(
                envelope.id,
                pluginId,
                WirelessAdbReply(
                    action = action,
                    success = false,
                    wifiConnected = false,
                    enabled = false,
                    pairingActive = false,
                    errorCode = "HUB_NOT_READY",
                    message = "The glasses hub is not ready.",
                ),
            )
            return
        }
        if (!wirelessAdbSlots.tryAcquire()) {
            sendWirelessAdbReply(
                envelope.id,
                pluginId,
                WirelessAdbReply(
                    action = action,
                    success = false,
                    wifiConnected = SelfArmWirelessAdbController.isWifiNetworkReady(context),
                    enabled = SelfArmWirelessAdbController.readWirelessPort() > 0 &&
                        SelfArmWirelessAdbController.isEnabled(context),
                    pairingActive = WirelessAdbController.isPairingActive(),
                    errorCode = "WIRELESS_ADB_BUSY",
                    message = "Another wireless debugging request is still running.",
                ),
            )
            return
        }
        wirelessAdbExecutor.execute {
            try {
                val result = runCatching {
                    WirelessAdbController.handle(context.applicationContext, action)
                }.getOrElse { failure ->
                    log("wireless ADB action=${action.wireValue} failed type=${failure.javaClass.simpleName}")
                    WirelessAdbReply(
                        action = action,
                        success = false,
                        wifiConnected = SelfArmWirelessAdbController.isWifiNetworkReady(context),
                        enabled = SelfArmWirelessAdbController.readWirelessPort() > 0 &&
                            SelfArmWirelessAdbController.isEnabled(context),
                        pairingActive = WirelessAdbController.isPairingActive(),
                        errorCode = "INTERNAL_ERROR",
                        message = "Wireless debugging failed unexpectedly.",
                    )
                }
                sendWirelessAdbReply(envelope.id, pluginId, result)
                log(
                    "wireless ADB action=${action.wireValue} success=${result.success} " +
                        "code=${result.errorCode ?: "none"}",
                )
            } finally {
                wirelessAdbSlots.release()
            }
        }
    }

    private fun sendWirelessAdbReply(requestId: String, pluginId: String, reply: WirelessAdbReply) {
        val error = sendRemote(
            BusEnvelope(
                path = BusPaths.WIRELESS_ADB_REPLY,
                id = requestId,
                payload = WirelessAdbContract.reply(pluginId, reply),
            ),
        )
        if (error != null) log("wireless ADB reply failed code=$error")
    }

    fun deliverQueued(envelope: BusEnvelope): Boolean =
        deliverLocal(envelope)

    fun debugWake(context: Context, path: String): String {
        start(context)
        val envelope = BusEnvelope(path = path, payload = JSONObject().put("debugWake", true))
        return "wakeQueued=${GlassesClientSupervisor.enqueue(context.applicationContext, envelope)} path=$path"
    }

    fun debugPhoneWakeEcho(context: Context): String {
        start(context)
        val envelope = BusEnvelope(
            path = BusPaths.PROBE_ECHO,
            payload = JSONObject().put("message", "hello from glasses phone wake probe"),
        )
        val error = sendRemote(envelope)
        return if (error == null) {
            "phoneWakeEchoSent=true path=${BusPaths.PROBE_ECHO} id=${envelope.id}"
        } else {
            "phoneWakeEchoSent=false path=${BusPaths.PROBE_ECHO} id=${envelope.id} code=$error"
        }
    }

    fun observeLauncher(listener: (List<LauncherEntry>) -> Unit): () -> Unit {
        launcherListeners += listener
        listener(allLauncherEntries())
        return { launcherListeners.remove(listener) }
    }

    /** [toolContext] rides along when a composer tool opened the plugin: the page, thread and tool it came from. */
    fun openLauncherEntry(pluginId: String, toolContext: com.anezium.rokidbus.shared.ComposerToolContext? = null): String {
        if (pluginId.isBlank()) return "launcherOpen=false reason=blank"
        if (pluginId == CAMERA_LAUNCHER_ID) {
            val context = appContext ?: return "launcherOpen=false reason=hub_not_started"
            return runCatching {
                context.startActivity(
                    Intent(context, CameraActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                "launcherOpen=true pluginId=$pluginId"
            }.getOrElse { "launcherOpen=false pluginId=$pluginId code=ACTIVITY_START_FAILED" }
        }
        val error = sendRemote(
            BusEnvelope(
                path = BusPaths.LAUNCHER_OPEN,
                payload = JSONObject().put("pluginId", pluginId).apply {
                    toolContext?.let { put(com.anezium.rokidbus.shared.ComposerToolContract.FIELD_CONTEXT, com.anezium.rokidbus.shared.ComposerToolContract.encode(it)) }
                },
            ),
        )
        return if (error == null) {
            "launcherOpen=true pluginId=$pluginId"
        } else {
            "launcherOpen=false pluginId=$pluginId code=$error"
        }
    }

    internal fun launcherEntryOpensSurface(pluginId: String): Boolean = pluginId != CAMERA_LAUNCHER_ID

    /** A plugin's catalog name, or null when it is not in the launcher catalog. */
    internal fun launcherDisplayName(pluginId: String): String? =
        allLauncherEntries().firstOrNull { it.id == pluginId }?.displayName

    fun launcherDrawable(context: Context, entry: LauncherEntry): Drawable {
        NexusPluginIcons.drawableForBuiltIn(entry.iconKey)?.let { resourceId ->
            return requireNotNull(context.getDrawable(resourceId))
        }
        entry.iconKey?.let { iconKey ->
            pluginGlyphCache.drawableFor(entry.id, iconKey)?.let { return it }
        }
        return requireNotNull(
            context.getDrawable(NexusPluginIcons.drawableFor(entry.iconKey, entry.id)),
        )
    }

    /**
     * Activity verbs use the platform vocabulary first, then the owner's
     * registered glyphs, then the required `dot` fallback.
     */
    internal fun activityGlyphDrawable(
        context: Context,
        ownerPluginId: String,
        glyph: String,
    ): Drawable {
        if (NexusGlyphs.isBuiltIn(glyph)) {
            return requireNotNull(context.getDrawable(NexusGlyphs.drawableFor(glyph)))
        }
        pluginGlyphCache.drawableFor(ownerPluginId, glyph)?.let { return it }
        return requireNotNull(context.getDrawable(NexusGlyphs.drawableFor(null)))
    }

    fun sendSurfaceInput(payload: JSONObject): String? =
        sendRemote(BusEnvelope(path = BusPaths.SURFACE_INPUT, payload = payload))

    fun sendSurfaceTextCommitted(payload: JSONObject): String? =
        sendRemote(BusEnvelope(path = BusPaths.SURFACE_TEXT_COMMITTED, payload = payload))

    fun sendInkEvent(payload: JSONObject): String? =
        sendRemote(BusEnvelope(path = BusPaths.INK_EVENT, payload = payload))

    fun resendCapabilitiesNow() {
        synchronized(setupCapabilitiesLock) {
            setupCapabilitiesFuture?.cancel(false)
            setupCapabilitiesFuture = null
        }
        val transportBits = LinkStateBits.CXR_CONTROL_UP or LinkStateBits.SPP_DATA_UP
        if (linkState() and transportBits != 0) announceRendererCapabilities()
    }

    /**
     * Sends one note to the phone, where the setup journal keeps it.
     *
     * Fire and forget: a note is a diagnostic, and losing one to a link that happens to be down is
     * strictly better than making setup wait on it or retry it.
     */
    internal fun onSetupNote(message: SetupNoteMessage) {
        runCatching {
            sendRemote(
                BusEnvelope(
                    path = BusPaths.GLASSES_SETUP_NOTE,
                    payload = SetupNoteContract.toJson(message),
                ),
            )
        }
    }

    internal fun onSetupProgressChanged(reportedStage: String?) {
        val stage = SetupStage.normalize(reportedStage).ifBlank {
            appContext?.let { context -> SelfArmOnboardingStore.snapshot(context).stage }.orEmpty()
        }
        if (SetupStage.isTerminal(stage)) {
            resendCapabilitiesNow()
            return
        }
        synchronized(setupCapabilitiesLock) {
            setupCapabilitiesFuture?.cancel(false)
            setupCapabilitiesFuture = setupCapabilitiesExecutor.schedule(
                {
                    synchronized(setupCapabilitiesLock) {
                        setupCapabilitiesFuture = null
                    }
                    val transportBits = LinkStateBits.CXR_CONTROL_UP or LinkStateBits.SPP_DATA_UP
                    if (linkState() and transportBits != 0) announceRendererCapabilities()
                },
                SETUP_CAPABILITIES_DEBOUNCE_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun announceRendererCapabilities() {
        val context = appContext ?: return
        val onboarding = SelfArmOnboardingStore.snapshot(context)
        val ttsAvailable = TtsController.isServiceAvailable(context)
        val onboardingState = SelfArmOnboardingStateMachine.evaluate(onboarding)
        val setupStage = when (onboardingState.stage) {
            SelfArmOnboardingState.Stage.COMPLETE -> SetupStage.COMPLETE
            SelfArmOnboardingState.Stage.FAILED -> SetupStage.FAILED
            SelfArmOnboardingState.Stage.MANUAL_REQUIRED -> SetupStage.MANUAL_REQUIRED
            SelfArmOnboardingState.Stage.WAITING_FOR_WIFI -> SetupStage.WAITING_FOR_WIFI
            SelfArmOnboardingState.Stage.ENABLE_ACCESSIBILITY -> SetupStage.WAITING_FOR_ACCESSIBILITY
            else -> SetupStage.normalize(onboarding.stage)
        }
        val capabilities = GlassesHubCapabilitiesContract.create(
            features = BusCapabilityBits.IMAGE_SURFACE or
                BusCapabilityBits.PIN_SURFACE or
                BusCapabilityBits.NOTICE_SURFACE or
                BusCapabilityBits.ACTIVITY_SURFACE or
                BusCapabilityBits.ACTIVITY_EXTRAS or
                BusCapabilityBits.INK_SURFACE or
                BusCapabilityBits.EDITABLE_SURFACE or
                BusCapabilityBits.GLASSES_FILES or
                BusCapabilityBits.GLASSES_FILES_LANE or
                BusCapabilityBits.GLASSES_FILES_HOTSPOT or
                BusCapabilityBits.LAUNCHER_INTERACTIVE or
                BusCapabilityBits.RENDERED_MAP or
                BusCapabilityBits.GLASSES_AUDIO_RELAY or
                (if (ttsAvailable) BusCapabilityBits.TTS else 0),
            imageSurfaceVersion = ImageSurfaceContract.VERSION,
            pinSurfaceVersion = PinSurfaceContract.VERSION,
            noticeSurfaceVersion = NoticeSurfaceContract.VERSION,
            activitySurfaceVersion = ActivitySurfaceContract.VERSION,
            inkSurfaceVersion = InkWire.VERSION,
            editableSurfaceVersion = EditableSurfaceContract.VERSION,
            activityExtrasVersion = ActivitySurfaceContract.EXTRAS_VERSION,
            maxImageBytes = ImageSurfaceContract.MAX_IMAGE_BYTES,
            versionName = BuildConfig.VERSION_NAME,
            setupComplete = onboardingState.stage == SelfArmOnboardingState.Stage.COMPLETE,
            setupFailureState = onboarding.failureState,
            setupFailureDiagnostic = onboarding.failureDiagnostic,
            setupSessionId = onboarding.sessionId,
            setupStage = setupStage,
            setupRunning = onboarding.setupRunning,
            setupRequiresUserAction = SetupStage.requiresUserAction(setupStage),
            setupSupportCode = GlassesHubCapabilitiesContract.deriveSetupSupportCode(
                onboarding.sessionId,
            ),
            setupCompletionMode = onboarding.completionMode,
            coreReady = onboarding.coreReady,
            maintenanceReady = onboarding.maintenanceReady,
            ttsVersion = if (ttsAvailable) TtsContract.VERSION else 0,
            pageSessionVersion = GLASSES_PAGE_SESSION_VERSION,
            launcherInteractiveVersion = LauncherInteractiveContract.VERSION,
        )
        val error = sendRemote(
            BusEnvelope(
                path = BusPaths.HUB_CAPABILITIES,
                payload = GlassesHubCapabilitiesContract.toJson(capabilities),
            ),
        )
        if (error == null) {
            log(
                "renderer capabilities announced imageVersion=${ImageSurfaceContract.VERSION} " +
                    "pinVersion=${PinSurfaceContract.VERSION} " +
                    "activityVersion=${ActivitySurfaceContract.VERSION} " +
                    "inkVersion=${InkWire.VERSION} " +
                    "ttsVersion=${if (ttsAvailable) TtsContract.VERSION else 0}",
            )
        } else {
            log("renderer capability announcement failed code=$error")
        }
    }

    private fun routeLocal(envelope: BusEnvelope, senderUid: Int) {
        if (SppKeyProvisioning.isReserved(envelope.path)) return
        if (GlassesFilesContract.isFilesPath(envelope.path)) {
            // Explorer traffic only ever comes from the phone hub over the transport.
            log("blocked local file explorer send uid=$senderUid")
            return
        }
        val allowed = senderUid == Process.myUid() ||
            (isDebuggableBuild() && registrations.any { it.uid == senderUid })
        if (!allowed) {
            log("local send rejected status=unregistered_or_release_external")
            return
        }
        if (BusPaths.isProtectedCameraPath(envelope.path) && !isTrustedUid(senderUid)) {
            log("blocked untrusted protected camera send uid=$senderUid")
            return
        }
        if (BusPaths.isProtectedMediaSyncPath(envelope.path) && !isTrustedUid(senderUid)) {
            log("blocked untrusted protected media sync send uid=$senderUid")
            return
        }
        if (envelope.path == BusPaths.CAMERA_SESSION_STATE) {
            // The camera session lives in the :camera process; this envelope is the only way the
            // main process can know a session is live, which photo sync must never fight.
            cameraSessionTracker.onSessionState(
                envelope.payload.optString("sessionId"),
                envelope.payload.optString("state"),
            )
        }
        if (envelope.path == BusPaths.GLASSES_SELFARM_MANUAL) {
            if (!isTrustedUid(senderUid)) {
                log("blocked untrusted manual self-arm request uid=$senderUid")
                return
            }
            handleManualSelfArmRequest(envelope)
            return
        }
        if (envelope.path == BusPaths.GLASSES_WIFI_REQUEST) {
            if (!isTrustedUid(senderUid)) {
                log("blocked untrusted glasses Wi-Fi request uid=$senderUid")
                return
            }
            if (envelope.payload.optString("action") == "join") {
                val sessionId = envelope.payload.optString("sessionId")
                val ssid = envelope.payload.optString("ssid")
                val passphrase = envelope.payload.optString("passphrase")
                val security = WifiConnectSecurity.fromCommandKeyword(
                    envelope.payload.optString("security", WifiConnectSecurity.WPA2.commandKeyword),
                )
                if (sessionId.isBlank() || ssid.isBlank() || ssid.length > 128 || security == null ||
                    !security.isValidPassphrase(passphrase)
                ) {
                    log("glassesWifiJoin rejected reason=invalid_payload")
                    return
                }
                val context = appContext
                if (context == null) {
                    log("glassesWifiJoin applied=false reason=no_context")
                    return
                }
                wifiRequestExecutor.execute {
                    wifiEnableReleasePending.set(false)
                    cancelPendingWifiDisable("camera_join")
                    handleGlassesWifiRequest(context, sessionId)
                    val applied = runCatching {
                        SelfArmCommandBridgeClient.connectWifiNetwork(
                            context,
                            ssid,
                            passphrase,
                            security,
                            timeoutMs = LOHS_REVERSE_JOIN_TIMEOUT_MS,
                        )
                    }.onFailure {
                        logError("glassesWifiJoin bridge failed", it)
                    }.getOrDefault(false)
                    log("glassesWifiJoin applied=$applied")
                }
                return
            }
            val rawEnabled = envelope.payload.opt("enabled")
            val sessionId = envelope.payload.optString("sessionId")
            if (rawEnabled !is Boolean) {
                log("glassesWifiRequest rejected reason=invalid_payload")
                return
            }
            val context = appContext
            if (context == null) {
                log(
                    "glassesWifiRequest enabled=$rawEnabled " +
                        "hubOwned=${wifiOwnership?.isHubOwned() == true} applied=false",
                )
                return
            }
            wifiRequestExecutor.execute {
                if (rawEnabled) {
                    if (sessionId.isBlank()) {
                        log("glassesWifiRequest enabled=true rejected reason=missing_session_id")
                        return@execute
                    }
                    wifiEnableReleasePending.set(false)
                    cancelPendingWifiDisable("camera_request")
                    handleGlassesWifiRequest(context, sessionId)
                } else {
                    if (!deferWifiDisableUntilAccessibilityEnableCompletes()) {
                        reconcileWifiOwnership(
                            context = context,
                            trigger = "camera_release",
                            cameraGraceRequested = true,
                        )
                    }
                }
            }
            return
        }
        if (deliverLocal(envelope, excludeUid = senderUid)) return
        val errorCode = sendRemote(envelope)
        if (errorCode != null) {
            deliverLocal(errorEnvelope(envelope.id, errorCode))
        }
    }

    private fun deliverLocal(envelope: BusEnvelope, excludeUid: Int? = null): Boolean {
        val payload = envelope.payload.toString().toByteArray(Charsets.UTF_8)
        val binary = envelope.binary
        var delivered = false
        registrations.forEach { registration ->
            if (excludeUid != null && registration.uid == excludeUid) return@forEach
            if (BusPaths.isProtectedCameraPath(envelope.path) && !registration.trusted) return@forEach
            if (registration.prefixes.any { PathRules.matchesPrefix(envelope.path, it) }) {
                if (binary != null && binary.size > LOCAL_BINARY_MAX_BYTES) {
                    log("drop local binary ${envelope.path} id=${envelope.id} bytes=${binary.size} over cap=$LOCAL_BINARY_MAX_BYTES")
                    delivered = true
                    return@forEach
                }
                runCatching {
                    if (binary == null) {
                        registration.callback.onMessage(envelope.path, envelope.id, payload)
                    } else {
                        registration.callback.onBinaryMessage(envelope.path, envelope.id, payload, binary)
                    }
                    delivered = true
                    GlassesClientSupervisor.touch()
                }.onFailure {
                    removeRegistration(registration)
                }
            }
        }
        return delivered
    }

    private data class AccessibilityScan(val foreign: List<String>, val nexusEnabled: Boolean)

    /**
     * Anything enabled in this setting besides Nexus's own service is a foreign
     * one. [AccessibilityScan.nexusEnabled] is reported alongside the foreign
     * list, not folded into it: an empty foreign list means "only Nexus's own
     * service" only when Nexus's service is actually one of the enabled ones —
     * otherwise it means nothing at all is enabled, the worst case this check
     * exists to catch, and the two must not read the same to the owner.
     */
    private fun scanAccessibilityServices(context: Context): AccessibilityScan {
        val own = ComponentName(context, RokidBusAccessibilityService::class.java)
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        val enabled = raw.orEmpty().split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return AccessibilityScan(
            foreign = enabled
                // unflattenFromString expands the "pkg/.ClassName" shorthand the setting can hold
                // (besides the fully qualified "pkg/pkg.ClassName") into a real package + class
                // pair, so both forms of Nexus's own entry compare equal instead of one reading
                // as foreign.
                .filter { ComponentName.unflattenFromString(it) != own },
            nexusEnabled = enabled.any { ComponentName.unflattenFromString(it) == own },
        )
    }

    private fun handleKeyboardRequest(envelope: BusEnvelope) {
        val context = appContext
        if (context == null) {
            sendRemote(errorEnvelope(envelope.id, "HUB_NOT_READY"))
            return
        }
        val request = GlassesKeyboardContract.fromRequest(envelope.payload)
        if (request == null) {
            sendRemote(errorEnvelope(envelope.id, "INVALID_ACTION"))
            return
        }
        val action = request.action
        request.keep?.let { GlassesKeyboardKeeper.setKeepEnabled(context, it) }
        val canSwitch = RemoteInputImeProvisioner.canConfigure(context)
        val error = when {
            action != GlassesKeyboardContract.ACTION_USE_NEXUS -> null
            !canSwitch -> GlassesKeyboardContract.ERROR_PERMISSION_MISSING
            !RemoteInputImeProvisioner.selectNexus(context) -> GlassesKeyboardContract.ERROR_FAILED
            else -> null
        }
        val selected = RemoteInputImeProvisioner.selectedMethod(context)
        val reply = GlassesKeyboardReply(
            nexusSelected = RemoteInputImeProvisioner.isNexus(
                selected,
                RemoteInputImeProvisioner.nexusComponent(context),
            ),
            canSwitch = canSwitch,
            keepNexus = GlassesKeyboardKeeper.isKeepEnabled(context),
            currentPackage = RemoteInputImeProvisioner.methodPackage(selected),
            error = error,
        )
        val replyError = sendRemote(
            BusEnvelope(
                path = BusPaths.GLASSES_KEYBOARD_REPLY,
                id = envelope.id,
                payload = GlassesKeyboardContract.replyToJson(reply),
            ),
        )
        log(
            "keyboard action=$action keep=${reply.keepNexus} nexusSelected=${reply.nexusSelected} " +
                "current=${reply.currentPackage ?: "none"} error=${error ?: "none"} " +
                "replyError=${replyError ?: "none"}",
        )
    }

    private fun handleManualSelfArmRequest(envelope: BusEnvelope) {
        val action = SelfArmManualAction.fromWireValue(envelope.payload.optString("action"))
        if (action == null) {
            log("manual self-arm request rejected reason=invalid_action")
            sendRemote(errorEnvelope(envelope.id, "INVALID_ACTION"))
            return
        }
        if (action == SelfArmManualAction.OPEN_ACCESSIBILITY_SETTINGS) {
            handleOpenAccessibilitySettings(envelope, action)
            return
        }
        val armed = action == SelfArmManualAction.CLOSE && envelope.payload.optBoolean("armed", false)
        val context = appContext
        if (action == SelfArmManualAction.CLOSE) manualConnectPortReporter.clear()
        // Reading a pairing code off the glasses and typing it on the phone takes longer than the
        // screen stays on, and the display going dark dismisses the pairing dialog — which cancels
        // the pairing the wearer was halfway through. Hold the screen for the manual flow, and give
        // it back the moment the flow closes.
        if (context != null) {
            when (action) {
                SelfArmManualAction.CLOSE -> {
                    releaseManualSetupScreen()
                }
                else -> holdManualSetupScreen(context)
            }
        }
        if (context != null && action.requiresDeveloperOptions() &&
            !SelfArmWirelessAdbController.areDeveloperOptionsUsable(context)
        ) {
            log("manual self-arm action=${action.wireValue} rejected reason=developer_options_disabled")
            sendRemote(errorEnvelope(envelope.id, "DEVELOPER_OPTIONS_DISABLED"))
            return
        }
        val accepted = context != null && RokidBusAccessibilityService.requestManualAction(
            context,
            action,
            armed,
        ) { completed ->
            log("manual self-arm action=${action.wireValue} completed=$completed armed=$armed")
            if (action == SelfArmManualAction.CLOSE) return@requestManualAction
            if (!completed) {
                val code = if (action == SelfArmManualAction.ENABLE_DEVELOPER_OPTIONS) {
                    "DEVELOPER_OPTIONS_ENABLE_FAILED"
                } else if (
                    action == SelfArmManualAction.OPEN_WIRELESS_DEBUGGING ||
                    action == SelfArmManualAction.OPEN_PAIRING_DIALOG
                ) {
                    "WIRELESS_DEBUGGING_UNAVAILABLE"
                } else {
                    "SETTINGS_UNAVAILABLE"
                }
                sendRemote(errorEnvelope(envelope.id, code))
                return@requestManualAction
            }
            manualConnectPortReporter.begin(envelope.id, action.wireValue)
            // The accessibility callback runs on its main handler. Polling adbd belongs on the
            // existing Wireless ADB worker, even with a short bounded deadline.
            wirelessAdbExecutor.execute {
                manualConnectPortReporter.initialReport(action.connectPortWaitTimeoutMs())
                    ?.let(::sendManualConnectPortReport)
            }
        }
        log("manual self-arm action=${action.wireValue} accepted=$accepted armed=$armed")
        // Only the owner leaving the pairing screen sets this; the engine's own failure CLOSE does
        // not, because the glasses may still finish a pairing whose phone-side step failed. It
        // runs even when no accessibility service took the CLOSE: the persisted intent is what
        // a reconnecting service would otherwise resume. It ends only the session it names: the
        // one the screen started, never a run started elsewhere or the one that replaced it.
        if (context != null &&
            action == SelfArmManualAction.CLOSE &&
            !armed &&
            envelope.payload.optBoolean("abandonPairing", false)
        ) {
            RokidBusAccessibilityService.abandonSelfPairing(
                context,
                envelope.payload.optString("abandonSessionId"),
            )
        }
        if (!accepted) {
            sendRemote(errorEnvelope(envelope.id, "ACCESSIBILITY_UNAVAILABLE"))
            return
        }
        // Completion (and therefore acknowledgement) is asynchronous for the six-tap action.
    }

    internal fun reportWirelessConnectPort(port: Int) {
        manualConnectPortReporter.pushKnownPort(port)?.let(::sendManualConnectPortReport)
    }

    internal fun reportPhoneAssistedConnectPort(
        correlation: SelfArmPhonePairingCorrelation,
        port: Int,
    ): Boolean {
        if (port !in 1..65535) return false
        return sendRemote(
            BusEnvelope(
                path = BusPaths.GLASSES_SELFARM_MANUAL_REPLY,
                id = correlation.offerId,
                payload = JSONObject()
                    .put("version", 1)
                    .put("accepted", true)
                    .put("connectPortUpdate", true)
                    .put("sessionId", correlation.sessionId)
                    .put("offerId", correlation.offerId)
                    .put("connectPort", port),
            ),
        ) == null
    }

    private fun sendManualConnectPortReport(report: SelfArmConnectPortReport) {
        val payload = JSONObject()
            .put("version", 1)
            .put("action", report.action)
            .put("accepted", true)
            .putOpt("connectPort", report.connectPort)
        if (report.updateOnly) {
            payload
                .put("connectPortUpdate", true)
                .put("forId", report.requestId)
        }
        sendRemote(
            BusEnvelope(
                path = BusPaths.GLASSES_SELFARM_MANUAL_REPLY,
                id = report.requestId,
                payload = payload,
            ),
        )
    }

    private fun SelfArmManualAction.requiresDeveloperOptions(): Boolean =
        this == SelfArmManualAction.OPEN_DEVELOPER_OPTIONS ||
            this == SelfArmManualAction.OPEN_WIRELESS_DEBUGGING ||
            this == SelfArmManualAction.OPEN_PAIRING_DIALOG

    /**
     * Opens the Accessibility settings screen without going through the AccessibilityService: the
     * whole point of this action is to let the user grant accessibility when it is still off.
     */
    private fun handleOpenAccessibilitySettings(envelope: BusEnvelope, action: SelfArmManualAction) {
        val context = appContext
        if (context == null) {
            sendRemote(errorEnvelope(envelope.id, "SETTINGS_UNAVAILABLE"))
            return
        }
        if (!RokidBusAccessibilityService.isLive()) {
            // Bring the glasses back to Nexus the moment the user flips the toggle. Skipped when
            // the service is already connected so the flag cannot go stale and fire on a later
            // service reconnect.
            SelfArmOnboardingStore.markAwaitingAccessibility(context)
        }
        val opened = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        log("manual self-arm action=${action.wireValue} opened=$opened")
        if (!opened) {
            sendRemote(errorEnvelope(envelope.id, "SETTINGS_UNAVAILABLE"))
            return
        }
        sendRemote(
            BusEnvelope(
                path = BusPaths.GLASSES_SELFARM_MANUAL_REPLY,
                id = envelope.id,
                payload = JSONObject()
                    .put("version", 1)
                    .put("action", action.wireValue)
                    .put("accepted", true),
            ),
        )
    }

    private fun addRegistration(
        clientId: String,
        prefixes: List<String>,
        uid: Int,
        callback: IBusCallback,
    ): Boolean {
        removeRegistrationsByBinder(callback.asBinder())
        val callbackBinder = callback.asBinder()
        val deathRecipient = IBinder.DeathRecipient {
            removeRegistrationsByBinder(callbackBinder, "binder_death")
        }
        if (runCatching { callbackBinder.linkToDeath(deathRecipient, 0) }.isFailure) return false
        registrations += Registration(
            clientId,
            prefixes,
            uid,
            isTrustedUid(uid),
            callbackBinder,
            callback,
            deathRecipient,
        )
        runCatching { callback.onLinkState(linkState()) }
        appContext?.let { GlassesClientSupervisor.onClientRegistered(it, prefixes) }
        return true
    }

    private fun removeRegistrationsByBinder(callbackBinder: IBinder, reason: String = "replacement") {
        registrations.filter { it.callbackBinder == callbackBinder }.forEach { registration ->
            removeRegistration(registration, reason)
        }
    }

    private fun removeRegistration(registration: Registration, reason: String = "callback_failure") {
        if (!registrations.remove(registration)) return
        runCatching { registration.callbackBinder.unlinkToDeath(registration.deathRecipient, 0) }
        if (registration.clientId == CAMERA_CLIENT_ID) {
            val reset = cameraSessionTracker.reset()
            appContext?.let { context ->
                wifiRequestExecutor.execute {
                    reconcileWifiOwnership(
                        context = context,
                        trigger = "camera_${reason}",
                        cameraGraceRequested = true,
                    )
                }
            }
            log("camera client disconnected reason=$reason trackerReset=$reset")
        }
    }

    private fun isDebuggableBuild(): Boolean =
        appContext?.applicationInfo?.flags?.let { flags ->
            flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        } == true

    private fun updateLauncherEntries(payload: JSONObject) {
        val array = payload.optJSONArray("plugins") ?: JSONArray()
        val entries = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index)
                if (item != null) {
                    val id = item.optString("id")
                    if (id.isNotBlank()) {
                        add(
                            LauncherEntry(
                                id = id,
                                displayName = item.optString("displayName", id),
                                iconKey = item.optString("iconKey").takeIf { it.isNotBlank() },
                                pageSessionVersion = PageSurfaceContract.parseSessionVersion(
                                    item.opt(PageSurfaceContract.CAPABILITY_FIELD_PAGE_SESSION_VERSION),
                                ),
                                launchable = item.optBoolean("launchable", true),
                            ),
                        )
                    }
                }
            }
        }
        launcherEntries = entries
        notifyLauncherEntries()
        log("launcher list synced count=${entries.size}")
    }

    private fun updateLauncherGlyphs(payload: JSONObject) {
        val pluginId = payload.optString("pluginId")
        if (pluginId.isBlank()) {
            log("launcher glyphs rejected reason=INVALID_PLUGIN_ID")
            return
        }
        val array = payload.optJSONArray("glyphs")
        if (array == null) {
            log("launcher glyphs rejected id=$pluginId reason=INVALID_GLYPH_ARRAY")
            return
        }
        val entries = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index)
                if (item == null) {
                    log("launcher glyphs rejected id=$pluginId reason=INVALID_GLYPH_ENTRY")
                    return
                }
                add("${item.optString("name")}|${item.optString("pathData")}")
            }
        }
        when (val result = GlyphContract.parse(entries)) {
            is GlyphContract.ParseResult.Valid -> {
                pluginGlyphCache.put(pluginId, result.glyphs)
                notifyLauncherEntries()
                log("launcher glyphs synced id=$pluginId count=${result.glyphs.size}")
            }
            is GlyphContract.ParseResult.Invalid -> {
                log("launcher glyphs rejected id=$pluginId reason=${result.reason}")
            }
        }
    }

    private fun sendRemote(envelope: BusEnvelope): String? {
        // Everything that is not our own bulk transfer buys the link a quiet window.
        MediaSyncEngine.trafficMonitor.note(envelope.path)
        if (envelope.binary != null) {
            if (!SppServerManager.isConnected()) return "NO_DATA_PLANE"
            return if (SppServerManager.send(envelope)) null else "NO_DATA_PLANE"
        }
        val bytes = FrameProtocol.toJsonBytes(envelope)
        GlassesOutboundTransportPolicy.order(
            sppConnected = SppServerManager.isConnected(),
            cxrUp = CxrBusBridge.isUp(),
            payloadBytes = bytes.size,
        ).forEach { transport ->
            val sent = when (transport) {
                GlassesOutboundTransport.SPP -> SppServerManager.send(envelope)
                GlassesOutboundTransport.CXR -> CxrBusBridge.send(envelope)
            }
            if (sent) return null
        }
        return if (bytes.size > BusConstants.CXR_CONTROL_MAX_BYTES) "NO_DATA_PLANE" else "NO_LINK"
    }

    private fun linkState(): Int {
        var state = 0
        if (cxrUp) state = state or LinkStateBits.CXR_CONTROL_UP
        if (SppServerManager.isConnected()) state = state or LinkStateBits.SPP_DATA_UP
        if (phoneConnected) state = state or LinkStateBits.GLASSES_BT_BONDED_OR_PHONE_CONNECTED
        return state
    }

    private fun notifyLinkState() {
        val state = linkState()
        // CXR is enough for control JSON, but every photo session needs the SPP data plane. Using
        // the aggregate CXR-or-SPP state loses the rising edge when SPP returns while CXR stayed up.
        MediaSyncEngine.onLinkStateChanged(MediaSyncLinkPolicy.isDataPlaneUp(state))
        GlassesFilesService.onLinkStateChanged(MediaSyncLinkPolicy.isDataPlaneUp(state))
        if (state == 0) filesHotspotBatch?.let(::releaseFilesHotspot)
        registrations.forEach { registration ->
            runCatching { registration.callback.onLinkState(state) }
                .onFailure { removeRegistration(registration) }
        }
    }

    /**
     * Hub-to-hub send for in-process features; returns true when the envelope reached a transport.
     * A non-null [binary] forces SPP, which is the only transport that carries bytes.
     */
    internal fun sendToPhone(
        path: String,
        payload: JSONObject,
        binary: ByteArray? = null,
    ): Boolean = sendRemote(BusEnvelope(path = path, payload = payload, binary = binary)) == null

    internal fun isCameraSessionActive(): Boolean = cameraSessionTracker.isActive()

    internal fun isPhoneConnected(): Boolean = phoneConnected

    /**
     * The launcher-bundle version both hubs run over the current link, 0 when either lacks it or
     * the link is down; a disconnect resets the phone's side. Nothing of the bundle acts below 1.
     */
    internal fun launcherInteractiveVersion(): Int =
        if (phoneConnected) PhoneHubCapabilitiesContract.negotiatedLauncherInteractiveVersion(remotePhoneCapabilities) else 0

    internal fun launcherInteractiveActive(): Boolean = LauncherInteractiveContract.isActive(launcherInteractiveVersion())

    internal fun renderedMapsActive(): Boolean = launcherInteractiveActive() && remoteRenderedMaps && SppServerManager.isConnected()

    /**
     * The link went while the bundle was negotiated and no announcement has come since: what the
     * bundle validated may still be shown, read-only. Nothing may act on it, and the next
     * announcement, whatever it negotiates, ends it.
     */
    internal fun launcherBundleHeldThroughLoss(): Boolean = launcherBundleAnnounced && !launcherInteractiveActive()

    /** Both hubs on session/page v1 over the current link; a disconnect resets the phone's side. */
    internal fun pageSessionSupported(): Boolean =
        phoneConnected &&
            PageSurfaceContract.negotiatedSessionVersion(
                GLASSES_PAGE_SESSION_VERSION,
                remotePhoneCapabilities.pageSessionVersion,
            ) == PageSurfaceContract.VERSION

    internal fun isWifiHubOwned(): Boolean {
        val context = appContext ?: return wifiOwnership?.isHubOwned() == true
        return wifiOwnership?.isHubOwned() == true ||
            SelfArmSetupWifiOwnershipStore.isNexusOwned(context)
    }

    internal fun supportsPhoneAssistedSetup(): Boolean =
        supportsPhoneAssistedSetup(remotePhoneCapabilities.features)

    /**
     * Keeps the glasses display awake for the manual setup flow. Bounded by a timeout as well as by
     * the closing action, so a flow abandoned halfway can never leave the screen on for good.
     */
    private fun holdManualSetupScreen(context: Context) {
        if (manualSetupScreenLock?.isHeld == true) return
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        manualSetupScreenLock = runCatching {
            @Suppress("DEPRECATION")
            power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "RokidNexus:manualSetup",
            ).apply { acquire(MANUAL_SETUP_SCREEN_TIMEOUT_MS) }
        }.onFailure { logError("manual setup screen hold failed", it) }.getOrNull()
    }

    private fun releaseManualSetupScreen() {
        val lock = manualSetupScreenLock ?: return
        manualSetupScreenLock = null
        runCatching { if (lock.isHeld) lock.release() }
            .onFailure { logError("manual setup screen release failed", it) }
    }

    /**
     * Releases a camera session the `:camera` process never closed — it crashed or was
     * force-stopped. Callers must have established that the process is genuinely gone; this only
     * clears the main process' belief and never reaches into `:camera`.
     */
    internal fun resetCameraSession() {
        if (cameraSessionTracker.reset()) log("camera session reset: :camera process is gone")
    }

    /**
     * Runs [block] on the thread every Wi-Fi handover goes through, so a repair's last look at
     * who owns the radio and its disable cannot interleave with one. False when it cannot be
     * queued; the caller then has to finish without it.
     */
    internal fun runSerializedWithWifiHandovers(block: () -> Unit): Boolean =
        runCatching { wifiRequestExecutor.execute(block) }
            .onFailure { logError("glassesWifi serialized task rejected", it) }
            .isSuccess

    internal fun sendRepairHotspot(envelope: BusEnvelope): String? = sendRemote(envelope)

    internal fun acquireRecoveryWifi(context: Context, id: String) {
        wifiRequestExecutor.execute {
            if (!SelfArmHotspotRecovery.isCurrent(id)) return@execute
            cancelPendingWifiDisable("hotspot_recovery")
            handleGlassesWifiRequest(context, id)
        }
    }

    internal fun requestWifiOwnershipReconciliation(context: Context, trigger: String) {
        val applicationContext = context.applicationContext
        wifiRequestExecutor.execute {
            reconcileWifiOwnership(applicationContext, trigger, cameraGraceRequested = false)
        }
    }

    internal fun releaseRecoveryWifi(context: Context) {
        wifiRequestExecutor.execute {
            if (!deferWifiDisableUntilAccessibilityEnableCompletes()) {
                reconcileWifiOwnership(context, "hotspot_recovery_finished", cameraGraceRequested = false)
            }
        }
    }

    internal fun onSetupSessionTerminal(context: Context, sessionId: String) {
        SelfArmSetupWifiOwnershipStore.discardUnissued(context, sessionId)
        requestWifiOwnershipReconciliation(context, "setup_terminal:$sessionId")
    }

    private fun updateRemotePhoneCapabilities(payload: JSONObject) {
        val released = launcherBundleHeldThroughLoss()
        val advertised = PhoneHubCapabilitiesContract.parse(payload)
        remoteRenderedMaps = RenderedMapContract.negotiated(advertised.features, BusCapabilityBits.RENDERED_MAP)
        phoneFilesHotspotSupported = advertised.features and BusCapabilityBits.GLASSES_FILES_HOTSPOT != 0
        val next = PhoneHubCapabilitiesContract.create(
            features = supportedPhoneCapabilities(advertised.features),
            cameraConsumerName = advertised.cameraConsumerName,
            activityAlwaysExpanded = advertised.activityAlwaysExpanded,
            hudTopInsetDp = advertised.hudTopInsetDp,
            hudPositionAuto = advertised.hudPositionAuto,
            pageSessionVersion = advertised.pageSessionVersion,
            launcherInteractiveVersion = advertised.launcherInteractiveVersion,
            launcherBackend = advertised.launcherBackend,
            pageTextSize = advertised.pageTextSize,
        )
        // Whatever this announcement negotiates is the truth from now on, an older phone's included.
        launcherBundleAnnounced = LauncherInteractiveContract.isActive(PhoneHubCapabilitiesContract.negotiatedLauncherInteractiveVersion(next))
        appContext?.let {
            ActivityController.setAlwaysExpanded(it, next.activityAlwaysExpanded)
            HudTopInset.set(
                context = it,
                manualDp = next.hudTopInsetDp,
                auto = next.hudPositionAuto,
            )
            HudTextSize.set(it, next.pageTextSize)
            // Every announcement states the phone's backend choice, absent meaning no opinion, and
            // the bundle it negotiates; the launcher default follows this, never the live link.
            NexusInput.onPhoneAnnounced(it, next.launcherBackend, PhoneHubCapabilitiesContract.negotiatedLauncherInteractiveVersion(next))
        }
        val previous = remotePhoneCapabilities
        if (next == previous) {
            // Still an answer: an older phone's all-default announcement equals what a link loss
            // cleared to, and the collection that loss kept at the bundle's size must follow it.
            ActivityController.onLauncherNegotiated(launcherInteractiveVersion())
            if (released) NexusSession.onLauncherNegotiated()
            return
        }
        remotePhoneCapabilities = next
        log(
            "phone capabilities cameraConsumerReady=" +
                (next.features and BusCapabilityBits.CAMERA_CONSUMER_READY != 0) +
                " phoneAssistedSetup=${supportsPhoneAssistedSetup(next.features)}",
        )
        if (next.features != previous.features) notifyLinkState()
        if (next.launcherInteractiveVersion != previous.launcherInteractiveVersion) {
            onLauncherNegotiation()
        } else {
            // A reconnect to the same or an older phone re-sizes a collection a link loss kept.
            ActivityController.onLauncherNegotiated(launcherInteractiveVersion())
            if (released) NexusSession.onLauncherNegotiated()
        }
        if (next.pageSessionVersion != previous.pageSessionVersion) {
            // A version-only change: the session and the catalog follow it, and nothing replays.
            NexusSession.onPageSupport(pageSessionSupported())
            notifyLauncherEntries()
        } else if (cameraLauncherEntry(next) != cameraLauncherEntry(previous)) {
            notifyLauncherEntries()
        }
    }

    private fun allLauncherEntries(): List<LauncherEntry> =
        listOfNotNull(cameraLauncherEntry(remotePhoneCapabilities)) +
            launcherEntries.filterNot { it.id == CAMERA_LAUNCHER_ID }

    private fun cameraLauncherEntry(capabilities: PhoneHubCapabilities): LauncherEntry? {
        val ready = capabilities.features and BusCapabilityBits.CAMERA_CONSUMER_READY != 0
        val consumerName = capabilities.cameraConsumerName
        return if (ready && consumerName != null) {
            LauncherEntry(CAMERA_LAUNCHER_ID, consumerName, iconKey = "lens")
        } else {
            null
        }
    }

    private fun notifyLauncherEntries() {
        HubIconSource.invalidate()
        val visibleEntries = allLauncherEntries()
        launcherListeners.forEach { listener ->
            runCatching { listener(visibleEntries) }
        }
    }

    private fun clearRemotePhoneCapabilities() {
        SelfArmHotspotRecovery.onPeerLost()
        val previous = remotePhoneCapabilities
        phoneFilesHotspotSupported = false
        remotePhoneCapabilities = PhoneHubCapabilities(0, null)
        if (cameraLauncherEntry(previous) != null) notifyLauncherEntries()
        if (previous.launcherInteractiveVersion != 0) onLauncherNegotiation(linkLost = true)
    }

    /** The activity tier and the session follow the negotiated launcher bundle as it changes. */
    private fun onLauncherNegotiation(linkLost: Boolean = false) {
        val version = launcherInteractiveVersion()
        log("launcher bundle negotiated version=$version")
        ActivityController.onLauncherNegotiated(version, linkLost)
        NexusSession.onLauncherNegotiated()
    }

    private fun errorEnvelope(id: String, code: String): BusEnvelope =
        BusEnvelope(
            path = BusPaths.ERROR,
            id = id,
            payload = JSONObject().put("code", code).put("forId", id),
        )

    private fun isTrustedUid(uid: Int): Boolean {
        val context = appContext ?: return false
        return context.packageManager.checkSignatures(uid, Process.myUid()) ==
            PackageManager.SIGNATURE_MATCH
    }

    internal fun joinFilesHotspot(
        offer: GlassesFilesRequest.HotspotOffer,
        joined: (java.net.InetAddress?, String?) -> Unit,
    ) {
        val context = appContext ?: return joined(null, null)
        wifiRequestExecutor.execute {
            if (!phoneFilesHotspotSupported || cameraSessionTracker.isActive()) {
                joined(null, null)
                return@execute
            }
            val credentials = offer.credentials
            val security = WifiConnectSecurity.fromCommandKeyword(credentials.security)
            if (!credentials.isValid() || security == null) {
                joined(null, null)
                return@execute
            }
            val previousLease = filesWifiLease(context)
            val previousAddress = previousLease?.address
            if (previousAddress != null && offer.clientNetwork?.contains(previousAddress.hostAddress.orEmpty()) == true) {
                joined(null, null)
                return@execute
            }
            val retainedLease = filesHotspotLease.takeIf { filesHotspotBatch == offer.batchId }
            filesHotspotBatch?.takeIf { it != offer.batchId }?.let { endFilesHotspot(context, it) }
            if (filesHotspotBatch != offer.batchId) filesHotspotLease = null
            filesHotspotBatch = offer.batchId
            touchFilesHotspot()
            cancelPendingWifiDisable("files_hotspot")
            wifiEnableReleasePending.set(false)
            val joinDeadline = SystemClock.elapsedRealtime() + 20_000L
            handleGlassesWifiRequest(context, offer.batchId, allowAccessibilityFallback = false)
            var lastAttempt: Long? = null
            var targetConfirmed = retainedLease != null
            var address: java.net.InetAddress? = null
            var gatewayAddress: String? = null
            while (!cameraSessionTracker.isActive() && SystemClock.elapsedRealtime() < joinDeadline) {
                val lease = filesWifiLease(context)
                if (GlassesFilesHotspotJoin.isJoined(targetConfirmed, previousAddress, lease, offer.clientNetwork, retainedLease)) {
                    filesHotspotLease = lease
                    address = lease?.address
                    gatewayAddress = lease?.gateway?.hostAddress
                    break
                }
                val now = SystemClock.elapsedRealtime()
                if (GlassesFilesHotspotJoin.shouldConnect(now, joinDeadline, lastAttempt)) {
                    lastAttempt = now
                    targetConfirmed = runCatching {
                        SelfArmCommandBridgeClient.connectWifiNetwork(context, credentials.ssid,
                            credentials.passphrase, security,
                            timeoutMs = joinDeadline - now,
                            joined = {
                                cameraSessionTracker.isActive() || GlassesFilesHotspotJoin.isJoined(
                                    true, previousAddress, filesWifiLease(context), offer.clientNetwork, retainedLease)
                            },
                            onSubmitted = { filesHotspotCleanup.onConnectSubmitted(offer.batchId) },
                            requireTargetConfirmation = true)
                    }.getOrDefault(false)
                    continue
                }
                Thread.sleep(100L)
            }
            joined(address, gatewayAddress)
            wifiRequestExecutor.schedule({ expireFilesHotspot(offer.batchId) },
                GlassesFilesHotspotPolicy.IDLE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun filesWifiLease(context: Context): GlassesFilesHotspotJoin.Lease? = runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val network = connectivity.allNetworks.firstOrNull { candidate ->
            connectivity.getNetworkCapabilities(candidate)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null
        val properties = connectivity.getLinkProperties(network) ?: return null
        val address = properties.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress } ?: return null
        val gateway = properties.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway as? Inet4Address
        GlassesFilesHotspotJoin.Lease(address, gateway)
    }.getOrNull()

    internal fun touchFilesHotspot() {
        filesHotspotTouchedAt = SystemClock.elapsedRealtime()
    }

    private fun expireFilesHotspot(batchId: String) {
        if (filesHotspotBatch != batchId) return
        val remaining = GlassesFilesHotspotPolicy.IDLE_MS -
            (SystemClock.elapsedRealtime() - filesHotspotTouchedAt)
        if (remaining > 0) {
            wifiRequestExecutor.schedule({ expireFilesHotspot(batchId) }, remaining, TimeUnit.MILLISECONDS)
        } else {
            releaseFilesHotspot(batchId)
        }
    }

    internal fun releaseFilesHotspot(batchId: String) {
        val context = appContext ?: return
        wifiRequestExecutor.execute { endFilesHotspot(context, batchId) }
    }

    private fun endFilesHotspot(context: Context, batchId: String) {
        if (filesHotspotBatch != batchId) return
        val lease = filesHotspotLease
        filesHotspotBatch = null
        filesHotspotLease = null
        filesHotspotCleanup.finish(batchId, reconcile = {
            // The batch already spent its idle grace; the shared owner still protects camera/setup.
            reconcileWifiOwnership(context, "files_hotspot_release", cameraGraceRequested = false,
                cameraGraceSatisfied = true)
        }, forget = {
            val deadline = SystemClock.elapsedRealtime() + GlassesFilesHotspotCleanup.WAIT_MS
            filesHotspotCleanupExecutor.schedule({ forgetFilesHotspot(context, lease, deadline) },
                2_000L, TimeUnit.MILLISECONDS)
        })
        filesHotspotCleanupExecutor.execute { SelfArmCommandBridgeClient.cleanupFilesNetworks(context) }
    }

    private fun forgetFilesHotspot(context: Context, lease: GlassesFilesHotspotJoin.Lease?, deadline: Long) {
        val radioOff = runCatching { !context.getSystemService(WifiManager::class.java).isWifiEnabled }.getOrDefault(false)
        if (!radioOff && lease != null && filesWifiLease(context) == lease) {
            if (SystemClock.elapsedRealtime() < deadline) {
                filesHotspotCleanupExecutor.schedule({ forgetFilesHotspot(context, lease, deadline) },
                    500L, TimeUnit.MILLISECONDS)
            } else log("files hotspot forget applied=false")
            return
        }
        val applied = runCatching { SelfArmCommandBridgeClient.cleanupFilesNetworks(context) }.getOrDefault(false)
        log("files hotspot forget applied=$applied")
    }

    private fun scheduleGlassesWifiDisable(context: Context, trigger: String) {
        if (wifiDisableFuture != null) {
            log("glassesWifiGrace scheduled=false trigger=$trigger reason=already_pending")
            return
        }
        log("glassesWifiGrace scheduled=true trigger=$trigger delayMs=$WIFI_DISABLE_GRACE_MS")
        wifiDisableFuture = wifiRequestExecutor.schedule(
            {
                wifiDisableFuture = null
                reconcileWifiOwnership(
                    context = context,
                    trigger = "${trigger}_grace_elapsed",
                    cameraGraceRequested = false,
                    cameraGraceSatisfied = true,
                )
            },
            WIFI_DISABLE_GRACE_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun cancelPendingWifiDisable(trigger: String) {
        val cancelled = wifiDisableFuture?.cancel(false) == true
        wifiDisableFuture = null
        if (cancelled) log("glassesWifiGrace cancelled trigger=$trigger")
    }

    private fun handleGlassesWifiRequest(context: Context, sessionId: String, allowAccessibilityFallback: Boolean = true) {
        SelfArmBootRepairCoordinator.revokeWifiObligation("camera_request")
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager == null) {
            log("glassesWifiRequest enabled=true hubOwned=${wifiOwnership?.isHubOwned() == true} applied=false")
            return
        }
        val wifiCurrentlyEnabled = runCatching { wifiManager.isWifiEnabled }
            .onFailure { logError("glassesWifiRequest state read failed", it) }
            .getOrNull()
        if (wifiCurrentlyEnabled == null) {
            log("glassesWifiRequest enabled=true hubOwned=${wifiOwnership?.isHubOwned() == true} applied=false")
            return
        }
        val ownership = wifiOwnership ?: return
        val result = ownership.acquire(
            sessionId = sessionId,
            wifiCurrentlyEnabled = wifiCurrentlyEnabled,
            requestWifiEnable = {
                val applied = runCatching { SelfArmCommandBridgeClient.setWifiEnabled(context, true) }
                    .onFailure { logError("glassesWifiRequest bridge failed", it) }
                    .getOrDefault(false)
                // Camera-owned Wi-Fi acquisition must not start the onboarding-only
                // wireless-debugging bootstrap; it gets only the Wi-Fi toggle mode.
                applied || (allowAccessibilityFallback && attemptWifiAccessibilityEnable(context))
            },
        )
        log("glassesWifiRequest enabled=true hubOwned=${result.hubOwned} applied=${result.applied}")
    }

    /**
     * A native app that needs the network is being opened. Bring Wi-Fi up through the self-armed
     * bridge (accessibility automation as the fallback) and hand the radio to the wearer: a camera
     * lease still pending its grace period must not switch it off under the app.
     */
    internal fun ensureWifiForNativeApp(context: Context, packageName: String) {
        if (!NativeAppWifiPolicy.needsWifi(packageName)) return
        val appContext = context.applicationContext
        wifiRequestExecutor.execute {
            cancelPendingWifiDisable("native_app:$packageName")
            val handedOver = wifiOwnership?.handOverToUser() == true
            // A running repair's claim goes the same way: the wearer now wants this radio.
            SelfArmBootRepairCoordinator.revokeWifiObligation("native_app:$packageName")
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val alreadyEnabled = runCatching { wifiManager?.isWifiEnabled }
                .onFailure { logError("nativeAppWifi state read failed", it) }
                .getOrNull()
            if (alreadyEnabled == true) {
                log("nativeAppWifi package=$packageName applied=false reason=already_on handedOver=$handedOver")
                return@execute
            }
            val viaBridge = runCatching { SelfArmCommandBridgeClient.setWifiEnabled(appContext, true) }
                .onFailure { logError("nativeAppWifi bridge failed", it) }
                .getOrDefault(false)
            val applied = viaBridge || attemptWifiAccessibilityEnable(appContext)
            log("nativeAppWifi package=$packageName applied=$applied viaBridge=$viaBridge handedOver=$handedOver")
        }
    }

    private fun attemptWifiAccessibilityEnable(context: Context): Boolean {
        val attempted = wifiEnableA11yInFlight.compareAndSet(false, true)
        val serviceConnected = attempted && RokidBusAccessibilityService.requestWifiEnable(context)
        if (attempted && !serviceConnected) wifiEnableA11yInFlight.set(false)
        log("glassesWifi a11y-enable attempted=$attempted serviceConnected=$serviceConnected")
        return serviceConnected
    }

    private fun deferWifiDisableUntilAccessibilityEnableCompletes(): Boolean {
        wifiEnableReleasePending.set(true)
        if (wifiEnableA11yInFlight.get()) {
            log("glassesWifi a11y-enable release deferred=true")
            return true
        }
        wifiEnableReleasePending.set(false)
        return false
    }

    internal fun onWifiEnableAutomationFinished(enabled: Boolean) {
        val requested = wifiEnableA11yInFlight.getAndSet(false)
        val releasePending = wifiEnableReleasePending.getAndSet(false)
        if (!enabled) {
            appContext?.let { context ->
                requestWifiOwnershipReconciliation(context, "camera_a11y_enable_failed")
            }
        }
        if (enabled && requested && releasePending) {
            appContext?.let { context ->
                wifiRequestExecutor.execute {
                    reconcileWifiOwnership(
                        context = context,
                        trigger = "camera_release_after_a11y_enable",
                        cameraGraceRequested = true,
                    )
                }
            }
        }
        log(
            "glassesWifi a11y-enable completed requested=$requested " +
                "enabled=$enabled releasePending=$releasePending",
        )
    }

    private fun reconcileWifiOwnership(
        context: Context,
        trigger: String,
        cameraGraceRequested: Boolean,
        cameraGraceSatisfied: Boolean = false,
    ) {
        val ownership = wifiOwnership ?: return
        if (filesHotspotBatch != null || SelfArmHotspotRecovery.isActive) return
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiEnabled = wifiManager?.let { manager ->
            runCatching { manager.isWifiEnabled }
                .onFailure { logError("glassesWifi reconcile state read failed", it) }
                .getOrNull()
        }
        val setupEnableRequestActive =
            SelfArmSetupWifiOwnershipStore.isEnableRequestInFlight(context)
        if (wifiEnabled == false) {
            val cameraEnableRequestActive =
                ownership.isEnableRequestPossiblyInFlight() ||
                    wifiEnableA11yInFlight.get() ||
                    cameraSessionTracker.isActive()
            if (setupEnableRequestActive || cameraEnableRequestActive) {
                log(
                    "glassesWifi reconcile trigger=$trigger action=none " +
                        "setupEnableRequestActive=$setupEnableRequestActive " +
                        "cameraEnableRequestActive=$cameraEnableRequestActive",
                )
                return
            }
            cancelPendingWifiDisable("radio_observed_off")
            ownership.observeRadioState(wifiEnabled = false)
            SelfArmSetupWifiOwnershipStore.clearAfterRadioDisabled(context)
            log("glassesWifi reconcile trigger=$trigger result=already_off")
            return
        }
        val action = WifiOwnershipReconciliationPolicy.decide(
            cameraLeaseOwned = ownership.isHubOwned(),
            setupWifiOwned = SelfArmSetupWifiOwnershipStore.isNexusOwned(context),
            cameraSessionActive = cameraSessionTracker.isActive(),
            setupSessionActive = SelfArmOnboardingStore.isWifiStillNeededBySetup(context),
            mediaSyncSessionActive = MediaSyncEngine.isSessionActive(),
            selfArmOperationActive = SelfArmController.isOperationRunning(),
            setupEnableRequestActive = setupEnableRequestActive,
            cameraGraceRequested = cameraGraceRequested,
            cameraGracePending = wifiDisableFuture != null,
            cameraGraceSatisfied = cameraGraceSatisfied,
        )
        when (action) {
            WifiOwnershipReconciliationAction.NONE ->
                log("glassesWifi reconcile trigger=$trigger action=none")
            WifiOwnershipReconciliationAction.SCHEDULE_CAMERA_GRACE ->
                scheduleGlassesWifiDisable(context, trigger)
            WifiOwnershipReconciliationAction.DISABLE_NOW ->
                disableWifiOwnedByNexus(context, ownership, wifiManager, trigger)
        }
    }

    private fun disableWifiOwnedByNexus(
        context: Context,
        ownership: GlassesWifiOwnership,
        wifiManager: WifiManager?,
        trigger: String,
    ) {
        if (wifiManager == null) {
            log("glassesWifi disable trigger=$trigger observedOff=false reason=no_wifi_manager")
            return
        }
        val viaBridge = runCatching { SelfArmCommandBridgeClient.setWifiEnabled(context, false) }
            .onFailure { logError("glassesWifi disable bridge call failed", it) }
            .getOrDefault(false)
        val fallbackApplied = !viaBridge && SelfArmController.setWifiEnabled(context, false)
        val observedOff = awaitWifiDisabled(wifiManager)
        if (observedOff) {
            ownership.observeRadioState(wifiEnabled = false)
            SelfArmSetupWifiOwnershipStore.clearAfterRadioDisabled(context)
        }
        log(
            "glassesWifi disable trigger=$trigger viaBridge=$viaBridge " +
                "fallbackApplied=$fallbackApplied observedOff=$observedOff",
        )
    }

    private fun awaitWifiDisabled(wifiManager: WifiManager): Boolean {
        val deadline = System.nanoTime() + WIFI_DISABLE_OBSERVE_TIMEOUT_MS * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (runCatching { !wifiManager.isWifiEnabled }.getOrDefault(false)) return true
            try {
                Thread.sleep(WIFI_STATE_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return runCatching { !wifiManager.isWifiEnabled }.getOrDefault(false)
    }

    private fun attemptWifiAutoEnroll(context: Context) {
        if (SelfArmLocalAdbBootstrapper.isBootstrapComplete(context)) return
        if (!SelfArmOnboardingStore.isSetupRequested(context)) {
            log("glassesWifi auto-enroll skipped: wireless setup was not explicitly requested")
            return
        }
        val attempted = autoEnrollAttempted.compareAndSet(false, true)
        val serviceConnected = attempted && RokidBusAccessibilityService.requestWirelessBootstrap(context)
        log("glassesWifi auto-enroll attempted=$attempted serviceConnected=$serviceConnected")
    }

    private const val WIFI_DISABLE_GRACE_MS = 40_000L
    private const val WIFI_DISABLE_OBSERVE_TIMEOUT_MS = 3_000L
    private const val WIFI_STATE_POLL_MS = 50L
    private const val SETUP_CAPABILITIES_DEBOUNCE_MS = 250L
    /** Long enough to read a code and type it on the phone; short enough to never strand the screen. */
    private const val MANUAL_SETUP_SCREEN_TIMEOUT_MS = 5 * 60_000L
    private const val CAMERA_LAUNCHER_ID = "camera"

    /**
     * The session/page version these glasses announce: what lets a phone route pages here. The
     * pages stay unreachable on the LEGACY backend whatever is negotiated.
     */
    private const val GLASSES_PAGE_SESSION_VERSION = PageSurfaceContract.VERSION
    private const val CAMERA_CLIENT_ID = "glasses-camera-domain"
}
