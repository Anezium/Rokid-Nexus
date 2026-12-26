package com.anezium.rokidbus.client.plugin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.anezium.rokidbus.client.HubTarget
import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.client.R
import com.anezium.rokidbus.shared.BusConstants
import com.anezium.rokidbus.shared.ComposerToolContext
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.QuickActionPolicyContract
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import com.anezium.rokidbus.shared.plugin.PluginDescriptor
import com.anezium.rokidbus.shared.plugin.PluginDescriptorParseResult
import com.anezium.rokidbus.shared.plugin.PluginDescriptorParser
import com.anezium.rokidbus.shared.plugin.PluginOpenTypes
import com.anezium.rokidbus.shared.skills.SkillCatalog
import com.anezium.rokidbus.shared.skills.SkillCatalogEntry
import com.anezium.rokidbus.shared.skills.SkillCatalogParseResult
import com.anezium.rokidbus.shared.skills.SkillCatalogParser
import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillLimits
import com.anezium.rokidbus.shared.skills.SkillResultEnvelope
import org.json.JSONObject

abstract class NexusPluginService : Service(), NexusPluginCallbacks {
    private val localBinder = Binder()
    private var client: NexusPluginClient? = null
    private var descriptor: PluginDescriptor? = null
    private var sessionOpen = false
    private var audioSessionActive = false
    private var ongoingWorkHeld = false
    private var sessionForegroundActive = false
    private var sessionForegroundStopRequested = false
    private val foregroundHandler = Handler(Looper.getMainLooper())
    private val foregroundExpiry = Runnable { refreshSessionForeground() }

    private fun refreshSessionForeground() {
        if (Looper.myLooper() != foregroundHandler.looper) {
            foregroundHandler.post(foregroundExpiry)
            return
        }
        foregroundHandler.removeCallbacks(foregroundExpiry)
        if (client?.hasForegroundDemand == true) {
            if (!sessionForegroundActive) startSessionForeground()
            client?.foregroundLeaseRemainingMs?.let { foregroundHandler.postDelayed(foregroundExpiry, it) }
        } else if (sessionForegroundStopRequested || (!sessionOpen && !audioSessionActive && !ongoingWorkHeld)) {
            stopNexusSessionForeground()
        }
    }

    protected val nexusClient: NexusPluginClient?
        get() = client

    protected open val hubTarget: HubTarget = HubTarget.PHONE

    protected val isNexusSessionOpen: Boolean
        get() = sessionOpen

    protected fun nexusSurfaceSession(localSurfaceId: String): NexusSurfaceSession? =
        client?.surfaceSession(localSurfaceId)

    protected fun nexusInkSurfaceSession(localSurfaceId: String): NexusInkSurfaceSession? =
        client?.inkSurfaceSession(localSurfaceId)

    protected fun nexusAudioSession(callbacks: NexusAudioCallbacks): NexusAudioSession? =
        client?.audioSession(
            object : NexusAudioCallbacks {
                override fun onAudioStarted(format: NexusAudioFormat) {
                    audioSessionActive = true
                    promoteNexusSessionForeground()
                    callbacks.onAudioStarted(format)
                }

                override fun onAudioFrame(pcm: ByteArray, seq: Long, elapsedRealtimeMs: Long) {
                    callbacks.onAudioFrame(pcm, seq, elapsedRealtimeMs)
                }

                override fun onAudioStopped(reason: NexusAudioStopReason) {
                    audioSessionActive = false
                    try {
                        callbacks.onAudioStopped(reason)
                    } finally {
                        refreshSessionForeground()
                    }
                }
            },
        )

    protected fun nexusSpeechSession(callbacks: NexusSpeechCallbacks): NexusSpeechSession? =
        client?.speechSession(callbacks)

    protected fun nexusTtsSession(callbacks: NexusTtsCallbacks): NexusTtsSession? =
        client?.ttsSession(callbacks)
    /** Asks which way the assist button goes; answered on [onNexusAssistantTakeover]. */
    protected fun requestNexusAssistantTakeover(): NexusSdkResult =
        client?.requestAssistantTakeover() ?: NexusSdkResult.NOT_REGISTERED

    /** Hands the assist button to this plugin (`true`) or back to Rokid (`false`). */
    protected fun setNexusAssistantTakeover(enabled: Boolean): NexusSdkResult =
        client?.setAssistantTakeover(enabled) ?: NexusSdkResult.NOT_REGISTERED

    protected fun nexusSnapshotSession(callbacks: NexusSnapshotCallbacks): NexusSnapshotSession? =
        client?.snapshotSession(callbacks)

    override fun onCreate() {
        super.onCreate()
        val descriptor = readOwnDescriptor()
        if (descriptor == null) {
            Log.e(TAG, "Plugin service descriptor is invalid")
            stopSelf()
            return
        }
        this.descriptor = descriptor
        client = NexusPluginClient.create(
            context = applicationContext,
            pluginId = descriptor.id,
            callbacks = this,
            hubTarget = hubTarget,
        ).also { created ->
            created.foregroundDemandChanged = ::refreshSessionForeground
            created.ownSkillCatalog = loadOwnSkillCatalog(descriptor)
            created.connect()
        }
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onDestroy() {
        client?.foregroundDemandChanged = null
        foregroundHandler.removeCallbacks(foregroundExpiry)
        client?.releaseAudioSession()
        client?.releaseSpeechSession()
        client?.releaseTtsSession()
        client?.releaseSnapshotSession()
        client?.close()
        client = null
        sessionOpen = false
        audioSessionActive = false
        ongoingWorkHeld = false
        stopNexusSessionForeground()
        super.onDestroy()
    }

    final override fun onOpen() = onOpen(PluginOpenTypes.OPEN)

    final override fun onOpen(openType: String) = onOpen(openType, null)

    final override fun onOpen(openType: String, context: ComposerToolContext?) {
        sessionOpen = true
        promoteNexusSessionForeground()
        onNexusOpen(openType, context)
    }

    final override fun onClose() {
        client?.releaseAudioSession()
        client?.releaseSpeechSession()
        client?.releaseTtsSession()
        client?.releaseSnapshotSession()
        try {
            onNexusClose()
        } finally {
            sessionOpen = false
            refreshSessionForeground()
        }
    }

    final override fun onBackground() {
        client?.releaseSpeechSession()
        client?.releaseTtsSession()
        client?.releaseSnapshotSession()
        sessionOpen = false
        try {
            onNexusBackground()
        } finally {
            refreshSessionForeground()
        }
    }

    final override fun onInput(event: NexusInputEvent) = onNexusInput(event)
    final override fun onLinkState(state: Int) = onNexusLinkState(state)
    final override fun onGlassesAiButton(active: Boolean) = onNexusGlassesAiButton(active)
    final override fun onNoticeInput(event: NexusInputEvent) = onNexusNoticeInput(event)
    final override fun onNoticeAction(id: String) = onNexusNoticeAction(id)
    final override fun onNoticeClosed(reason: NexusNoticeCloseReason) = onNexusNoticeClosed(reason)
    final override fun onActivityAction(id: String) = onNexusActivityAction(id)
    final override fun onActivityCommand(command: NexusActivityCommand): NexusActivityCommandResult? =
        onNexusActivityCommand(command)
    final override fun onActivityClosed(reason: String) = onNexusActivityClosed(reason)
    final override fun onRenderedMapsChanged() = onNexusRenderedMapsChanged()
    final override fun onSurfaceTextCommitted(surfaceId: String, text: String, cancelled: Boolean) =
        onNexusSurfaceTextCommitted(surfaceId, text, cancelled)
    final override fun onInkReady(surfaceId: String) = onNexusInkReady(surfaceId)
    final override fun onInkAction(surfaceId: String, actionId: String, dataset: JSONObject) =
        onNexusInkAction(surfaceId, actionId, dataset)
    final override fun onInkClosed(surfaceId: String, reason: NexusInkCloseReason) =
        onNexusInkClosed(surfaceId, reason)
    final override fun onInkError(surfaceId: String, problems: List<NexusInkProblem>) =
        onNexusInkError(surfaceId, problems)
    final override fun onRegistrationState(result: Int) {
        if (result == PluginRegistrationResult.APPROVED) {
            onNexusRegistrationState(result)
            return
        }
        client?.releaseAudioSession()
        client?.releaseSpeechSession()
        client?.releaseTtsSession()
        client?.releaseSnapshotSession()
        sessionOpen = false
        try {
            onNexusRegistrationState(result)
        } finally {
            refreshSessionForeground()
        }
    }
    final override fun onAssistantTakeover(enabled: Boolean) = onNexusAssistantTakeover(enabled)
    final override fun onAssistantTakeoverError(code: String) = onNexusAssistantTakeoverError(code)
    final override fun onSkillInvoked(invocation: NexusSkillInvocation) = onNexusSkillInvoked(invocation)
    final override fun onSkillCancelled(invocation: NexusSkillInvocation) = onNexusSkillCancelled(invocation)
    final override fun onSkillCatalog(entries: List<SkillCatalogEntry>, errorCode: String?) =
        onNexusSkillCatalog(entries, errorCode)
    final override fun onSkillResult(result: SkillResultEnvelope) = onNexusSkillResult(result)
    final override fun onMessage(path: String, id: String, payload: JSONObject) =
        onNexusMessage(path, id, payload)

    // Page demand shares the session notification without opening or closing an immersion.
    final override fun onPageRequest(request: NexusPageRequest): NexusPage = onNexusPageRequest(request)
    final override fun onPageAction(action: NexusPageAction): NexusPageResult = onNexusPageAction(action)
    final override fun onPageVisibility(visibility: NexusPageVisibility) = onNexusPageVisibility(visibility)
    final override fun onPageClosed(closed: NexusPageClosed) = onNexusPageClosed(closed)
    final override fun onBinary(path: String, id: String, payload: JSONObject, data: ByteArray) =
        onNexusBinaryMessage(path, id, payload, data)

    protected abstract fun onNexusOpen()

    /**
     * [onNexusOpen] with why the hub opened this plugin, one of [PluginOpenTypes]: a launcher
     * pick is [PluginOpenTypes.OPEN], a background return is [PluginOpenTypes.RESUME], and the
     * assist button is [PluginOpenTypes.AI_ASSIST]. The default forwards to [onNexusOpen];
     * override this one instead to tell them apart.
     */
    protected open fun onNexusOpen(openType: String) = onNexusOpen()

    /**
     * [onNexusOpen] with the [context] of a [PluginOpenTypes.COMPOSER_TOOL] open: which
     * conversation page, thread and tool launched this immersion (the Photo button of one chat,
     * say), so it can come back to that thread. Null for every other open type. The default
     * forwards to [onNexusOpen] with the type alone.
     */
    protected open fun onNexusOpen(openType: String, context: ComposerToolContext?) = onNexusOpen(openType)

    /** The last surface detached while this service's active microphone lease remains alive. */
    protected open fun onNexusBackground() = Unit
    protected abstract fun onNexusClose()
    protected abstract fun onNexusInput(event: NexusInputEvent)
    protected open fun onNexusLinkState(state: Int) = Unit

    /**
     * The wearer answered this plugin's interactive notice with the one gesture
     * a band without actions offers. Fires once per question; a notice takes
     * exactly one answer.
     */
    protected open fun onNexusNoticeInput(event: NexusInputEvent) = Unit

    /**
     * The wearer picked one of this plugin's notice actions, by its id. Fires
     * in place of [onNexusNoticeInput] whenever the band carries actions, and
     * likewise once per question.
     */
    protected open fun onNexusNoticeAction(id: String) = Unit

    /** This plugin's notice is gone, once, whatever ended it. */
    protected open fun onNexusNoticeClosed(reason: NexusNoticeCloseReason) = Unit

    /** The wearer fired one of this plugin's current activity actions. */
    protected open fun onNexusActivityAction(id: String) = Unit

    /**
     * A launcher-bundle activity command; see [NexusPluginCallbacks.onActivityCommand]. The default
     * forwards to [onNexusActivityAction] and returns null, which the glasses show as unconfirmed.
     */
    protected open fun onNexusActivityCommand(command: NexusActivityCommand): NexusActivityCommandResult? {
        onNexusActivityAction(command.actionId)
        return null
    }

    /** This plugin's activity ended, once, whatever ended it. */
    protected open fun onNexusActivityClosed(reason: String) = Unit
    protected open fun onNexusRenderedMapsChanged() = Unit

    /** The wearer submitted or cancelled a card's [NexusCard.editable] field. */
    protected open fun onNexusSurfaceTextCommitted(
        surfaceId: String,
        text: String,
        cancelled: Boolean,
    ) = Unit

    protected open fun onNexusInkReady(surfaceId: String) = Unit
    protected open fun onNexusInkAction(surfaceId: String, actionId: String, dataset: JSONObject) = Unit
    protected open fun onNexusInkClosed(surfaceId: String, reason: NexusInkCloseReason) = Unit
    protected open fun onNexusInkError(surfaceId: String, problems: List<NexusInkProblem>) = Unit

    protected open fun onNexusGlassesAiButton(active: Boolean) = Unit

    /** See [NexusPluginClient.requestAssistantTakeover]; `assistant` grant only. */
    protected open fun onNexusAssistantTakeover(enabled: Boolean) = Unit
    protected open fun onNexusAssistantTakeoverError(code: String) = Unit
    protected open fun onNexusRegistrationState(result: Int) = Unit

    /**
     * One invocation of an operation this plugin declared in its skill catalog. Answer it once
     * through [invocation], keeping network work inside [NexusSkillInvocation.remainingMs]. The
     * plugin is not opened for it and must not use it as a reason to show anything. The default
     * refuses the call as unsupported.
     */
    protected open fun onNexusSkillInvoked(invocation: NexusSkillInvocation) {
        invocation.fail(SkillErrorCodes.UNSUPPORTED_OPERATION)
    }

    /** The hub cancelled [invocation]: stop what remains, then answer it with what is known. */
    protected open fun onNexusSkillCancelled(invocation: NexusSkillInvocation) = Unit

    /** See [NexusPluginClient.requestSkillCatalog]; `skills_client` grant only. */
    protected open fun onNexusSkillCatalog(entries: List<SkillCatalogEntry>, errorCode: String?) = Unit

    /** See [NexusPluginClient.invokeSkill]; `skills_client` grant only. */
    protected open fun onNexusSkillResult(result: SkillResultEnvelope) = Unit
    protected open fun onNexusMessage(path: String, id: String, payload: JSONObject) = Unit

    /**
     * One of this plugin's pages, for the glasses' Nexus session. Needs the
     * `rokidbus.plugin.pages` metadata; the default answers that the page is unavailable.
     * Return quickly from the main thread: the whole answer, cold start included, must reach
     * the glasses within eight seconds of the wearer's selection.
     */
    protected open fun onNexusPageRequest(request: NexusPageRequest): NexusPage = NexusPage.Unavailable

    /** A confirmed action on one of this plugin's pages; the default rejects it. */
    protected open fun onNexusPageAction(action: NexusPageAction): NexusPageResult = NexusPageResult.rejected()
    protected open fun onNexusPageVisibility(visibility: NexusPageVisibility) = Unit
    protected open fun onNexusPageClosed(closed: NexusPageClosed) = Unit
    protected open fun onNexusBinaryMessage(
        path: String,
        id: String,
        payload: JSONObject,
        data: ByteArray,
    ) = Unit

    /**
     * Re-promotes the single plugin-service notification with any foreground types needed by
     * the active plugin feature. The glasses session special-use type is always included on
     * Android 14+, and failures are deliberately non-fatal so the plugin can keep operating in
     * a degraded state when the OS rejects a foreground-service transition.
     */
    protected fun promoteNexusSessionForeground(
        additionalTypes: Int = 0,
        onFailure: ((Throwable) -> Unit)? = null,
    ): Boolean = startSessionForeground(additionalTypes, onFailure).also { started ->
        if (started) sessionForegroundStopRequested = false
    }

    private fun startSessionForeground(
        additionalTypes: Int = 0,
        onFailure: ((Throwable) -> Unit)? = null,
    ): Boolean {
        if (!sessionOpen && !audioSessionActive && !ongoingWorkHeld && client?.hasForegroundDemand != true) return false
        return runCatching {
            createSessionNotificationChannel()
            val notification = buildSessionNotification()
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    startForeground(
                        SESSION_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or additionalTypes,
                    )
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && additionalTypes != 0 -> {
                    startForeground(SESSION_NOTIFICATION_ID, notification, additionalTypes)
                }
                else -> startForeground(SESSION_NOTIFICATION_ID, notification)
            }
        }.fold(
            onSuccess = {
                sessionForegroundActive = true
                true
            },
            onFailure = { failure ->
                if (onFailure != null) {
                    onFailure(failure)
                } else {
                    Log.w(TAG, "Glasses session foreground start rejected: ${failure.javaClass.simpleName}")
                }
                false
            },
        )
    }

    /**
     * Keeps this service running in the foreground, under its one session notification, for an
     * ongoing process the wearer explicitly started through this plugin and follows on the
     * glasses as an activity, such as journey guidance. The service is started as well as bound,
     * so it outlives the hub's binding; the plugin's registration, and with it its activity,
     * lives as long as the hold.
     *
     * This is the narrow exception to dormancy described in the plugin contract: hold it only
     * while that process runs, never to poll or to wait, and call [releaseNexusOngoingWork] the
     * moment it ends. Returns whether the foreground promotion succeeded.
     */
    protected fun holdNexusOngoingWork(additionalTypes: Int = 0): Boolean {
        ongoingWorkHeld = true
        client?.ongoingWork = true
        runCatching { startService(Intent(this, javaClass)) }
            .onFailure { Log.w(TAG, "Ongoing work start rejected: ${it.javaClass.simpleName}") }
        return promoteNexusSessionForeground(additionalTypes)
    }

    /** Ends [holdNexusOngoingWork]. The service returns to ordinary hub-owned binding. */
    protected fun releaseNexusOngoingWork() {
        if (!ongoingWorkHeld) return
        ongoingWorkHeld = false
        client?.ongoingWork = false
        if (!sessionOpen) client?.visionSession?.get()?.stop()
        if ((sessionOpen && !sessionForegroundStopRequested) || audioSessionActive || client?.hasForegroundDemand == true) {
            startSessionForeground()
        } else {
            stopNexusSessionForeground()
        }
        stopSelf()
    }

    protected val isNexusOngoingWorkHeld: Boolean
        get() = ongoingWorkHeld

    protected fun stopNexusSessionForeground() {
        sessionForegroundStopRequested = true
        if (client?.hasForegroundDemand == true) {
            startSessionForeground()
            return
        }
        sessionForegroundActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createSessionNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                SESSION_CHANNEL_ID,
                "Glasses session",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    }

    private fun buildSessionNotification(): Notification =
        Notification.Builder(this, SESSION_CHANNEL_ID)
            .setContentTitle(descriptor?.displayName ?: applicationInfo.loadLabel(packageManager))
            .setContentText("Active on your glasses")
            .setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: R.drawable.ic_plugin_bus)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun loadOwnSkillCatalog(descriptor: PluginDescriptor): SkillCatalog? {
        val resourceId = descriptor.skillsCatalogResId ?: return null
        val bytes = runCatching {
            resources.openRawResource(resourceId).use { input ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (buffer.size() <= SkillLimits.MAX_CATALOG_BYTES) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
        }.getOrNull() ?: return null
        return when (val parsed = SkillCatalogParser.parse(bytes)) {
            is SkillCatalogParseResult.Valid -> parsed.catalog
            is SkillCatalogParseResult.Invalid -> {
                Log.e(TAG, "Own skill catalog is invalid: ${parsed.reason}")
                null
            }
        }
    }

    private fun readOwnDescriptor(): PluginDescriptor? {
        val component = ComponentName(this, javaClass)
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getServiceInfo(
                    component,
                    PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
            }
        }.getOrNull() ?: return null
        val metadata = buildMap<String, String?> {
            val bundle = info.metaData
            METADATA_KEYS.forEach { key ->
                if (bundle?.containsKey(key) == true) put(key, bundle.get(key)?.toString())
            }
        }
        return (PluginDescriptorParser.parse(metadata) as? PluginDescriptorParseResult.Valid)?.descriptor
    }

    companion object {
        private const val TAG = "NexusPluginService"
        private const val SESSION_CHANNEL_ID = "nexus_glasses_session"
        private const val SESSION_NOTIFICATION_ID = 40
        private val METADATA_KEYS = listOf(
            BusConstants.META_PLUGIN_ID,
            BusConstants.META_PLUGIN_DISPLAY_NAME,
            BusConstants.META_PLUGIN_API_VERSION,
            BusConstants.META_PLUGIN_CAPABILITIES,
            BusConstants.META_PLUGIN_RECEIVE_PREFIXES,
            BusConstants.META_PLUGIN_SETTINGS_ACTIVITY,
            BusConstants.META_PLUGIN_LAUNCHABLE,
            PageSurfaceContract.META_PLUGIN_PAGES,
            QuickActionPolicyContract.META_PLUGIN_QUICK_ACTIONS,
            BusConstants.META_PLUGIN_SKILLS,
            BusConstants.META_PLUGIN_SKILLS_CLIENT,
        )
    }
}
