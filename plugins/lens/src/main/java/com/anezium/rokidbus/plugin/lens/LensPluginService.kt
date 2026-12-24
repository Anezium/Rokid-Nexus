package com.anezium.rokidbus.plugin.lens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.client.plugin.NexusPluginService
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.client.camera.NexusCameraLink
import com.anezium.rokidbus.shared.CameraLinkEndpointOffer
import com.anezium.rokidbus.shared.CameraLinkOfferContract
import com.anezium.rokidbus.shared.CameraLinkPacket
import com.anezium.rokidbus.shared.CameraLinkPacketType
import com.anezium.rokidbus.shared.CameraOverlayContract
import com.anezium.rokidbus.shared.CameraSppPreview
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import com.google.mlkit.vision.text.Text
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface LensRuntimeHost {
    fun send(path: String, id: String, payload: JSONObject): Boolean
    fun log(message: String)
}

internal interface LensSessionEngine : AutoCloseable {
    fun message(path: String, id: String, payload: JSONObject)
    fun binary(path: String, id: String, payload: JSONObject, data: ByteArray) = Unit
}

internal fun interface LensSessionEngineFactory {
    fun create(): LensSessionEngine
}

internal fun paragraphLayoutJson(layout: LiveOverlayParagraphLayout): JSONObject =
    JSONObject()
        .put("kind", CameraOverlayContract.PARAGRAPH_LAYOUT_KIND)
        .put("version", CameraOverlayContract.PARAGRAPH_LAYOUT_VERSION)
        .put("medianLineHeight", layout.medianLineHeight)
        .put("growDown", layout.growDown)
        .apply { layout.column?.let { put("column", it) } }

internal fun normalizedParagraphLayoutJson(
    medianLineHeight: Float,
    growDown: Float,
    frameHeight: Int,
    column: Int,
): JSONObject {
    require(frameHeight > 0)
    return paragraphLayoutJson(
        LiveOverlayParagraphLayout(
            medianLineHeight = (medianLineHeight / frameHeight).coerceIn(0f, 1f),
            growDown = (growDown / frameHeight).coerceIn(0f, 1f),
            column = column.takeIf { it in 0..CameraOverlayContract.MAX_LAYOUT_COLUMN },
        ),
    )
}

internal fun frozenRemainingRotation(metadata: JSONObject): Int? {
    val key = when {
        metadata.has("remainingRotationDegrees") -> "remainingRotationDegrees"
        metadata.has("rotationDegrees") -> "rotationDegrees"
        metadata.has("rotation") -> "rotation"
        else -> return null
    }
    val value = metadata.opt(key) as? Number ?: return null
    val long = value.toLong()
    if (value.toDouble() != long.toDouble() || long !in Int.MIN_VALUE..Int.MAX_VALUE) return null
    val normalized = ((long.toInt() % 360) + 360) % 360
    return normalized.takeIf { it % 90 == 0 }
}

internal class LensLifecycle(private val factory: LensSessionEngineFactory) : AutoCloseable {
    private var engine: LensSessionEngine? = null

    @Synchronized
    fun open() {
        engine?.close()
        engine = factory.create()
    }

    @Synchronized
    fun message(path: String, id: String, payload: JSONObject) {
        engine?.message(path, id, payload)
    }

    @Synchronized
    fun binary(path: String, id: String, payload: JSONObject, data: ByteArray) {
        engine?.binary(path, id, payload, data)
    }

    @Synchronized
    override fun close() {
        engine?.close()
        engine = null
    }

    @Synchronized
    internal fun isActive(): Boolean = engine != null
}

class LensPluginService : NexusPluginService() {
    private val runtimeHost = object : LensRuntimeHost {
        override fun send(path: String, id: String, payload: JSONObject): Boolean =
            nexusClient?.send(path, id, payload) == true

        override fun log(message: String) {
            Log.i(TAG, message)
        }
    }
    private val lifecycle by lazy {
        LensLifecycle { LensCameraSession(applicationContext, runtimeHost) }
    }

    override fun onNexusOpen() = lifecycle.open()
    override fun onNexusClose() = lifecycle.close()
    override fun onNexusInput(event: NexusInputEvent) = Unit
    override fun onNexusMessage(path: String, id: String, payload: JSONObject) =
        lifecycle.message(path, id, payload)
    override fun onNexusBinaryMessage(
        path: String,
        id: String,
        payload: JSONObject,
        data: ByteArray,
    ) = lifecycle.binary(path, id, payload, data)

    override fun onNexusRegistrationState(result: Int) {
        if (result != PluginRegistrationResult.APPROVED) lifecycle.close()
    }

    override fun onDestroy() {
        lifecycle.close()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "NexusLens"
    }
}

internal class LensCameraSession(
    context: Context,
    private val host: LensRuntimeHost,
) : LensSessionEngine {
    private data class OcrLine(
        val source: String,
        val box: Rect,
        val medianLineHeight: Float,
        val growDown: Float,
        val column: Int,
    )

    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val seq = AtomicLong(0L)
    private val preferences = lensPreferences(appContext)
    private val translator: TranslationProvider = TranslationEngineRouter(appContext)
    private val frozenOcr = PhoneFrozenOcr()
    private val geminiVision = GeminiVisionReader(
        apiKeySupplier = { preferences.getString(LENS_TRANSLATION_PREF_GEMINI_API_KEY, "").orEmpty() },
        modelSupplier = {
            preferences.getString(LENS_TRANSLATION_PREF_GEMINI_MODEL, null) ?: LENS_GEMINI_MODEL_DEFAULT
        },
    )
    private val frozenExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lens-frozen-pipeline").apply { isDaemon = true }
    }
    private val pool = Nv21BufferPool()
    private val holder = LatestFrameHolder()
    private val overlayComposer = LiveOverlayComposer()
    private val sessionGeneration = AtomicLong(0L)
    private val activeFrozenBitmaps = ConcurrentHashMap.newKeySet<Bitmap>()
    private val activeFrozenTranslations = ConcurrentHashMap.newKeySet<TranslationCall>()
    private val frozenChunkAssembler = FrozenImageChunkAssembler()
    private val processedFrozenRequests = linkedSetOf<Pair<String, Long>>()
    private val liveTranslation = LiveTranslationScheduler(
        translator = translator,
        log = host::log,
        onUpdates = ::onLiveTranslations,
    )
    private val liveOcr: LiveOcrRunner
    private val frozenProcessingGate: FrozenProcessingGate
    private val decoder: LatestFrameDecoder
    private val imageLink: NexusCameraLink
    private val previewHandler = Handler(Looper.getMainLooper())
    private var pendingPreview: String? = null
    private val previewPull = Runnable { requestPreview() }
    private val firstFrameLogged = AtomicBoolean(false)
    @Volatile private var sessionId: String? = null
    @Volatile private var latestVisionRequest: Pair<String, Long>? = null
    @Volatile private var sessionStartedAtMs = 0L

    init {
        liveOcr = LiveOcrRunner(
            holder = holder,
            onRecognized = ::onLiveRecognized,
            onError = { host.log("live OCR failed") },
        )
        frozenProcessingGate = FrozenProcessingGate(
            pauseLive = liveOcr::pause,
            cancelLiveTranslations = liveTranslation::reset,
            resumeLive = liveOcr::resume,
        )
        decoder = LatestFrameDecoder(
            holder = holder,
            pool = pool,
            onFrameReady = {
                if (firstFrameLogged.compareAndSet(false, true)) {
                    host.log("cameraLinkStage stage=first_frame elapsedMs=${sessionElapsedMs()}")
                }
                frozenProcessingGate.runIfLive(liveOcr::kick)
            },
            onGeometry = { geometry ->
                val oriented = geometry.orientedSize
                host.log(
                    "decoder crop=${geometry.rasterWidth}x${geometry.rasterHeight} " +
                        "remainingRotation=${geometry.remainingRotationDegrees} " +
                        "oriented=${oriented.width}x${oriented.height}",
                )
            },
            onError = { message, failure ->
                host.log("$message type=${failure?.javaClass?.simpleName ?: "unknown"}")
            },
        )
        imageLink = NexusCameraLink(
            context = appContext,
            logger = host::log,
            onPacket = ::onLinkPacket,
            stageElapsedMs = ::sessionElapsedMs,
            onReverseOffer = ::sendReverseOffer,
        )
    }

    override fun message(path: String, id: String, payload: JSONObject) {
        if (closed.get()) return
        when (path) {
            BusPaths.CAMERA_SESSION_STATE -> handleSessionState(payload)
            BusPaths.CAMERA_LINK_OFFER -> handleLinkOffer(payload)
        }
    }

    override fun binary(path: String, id: String, payload: JSONObject, data: ByteArray) {
        if (closed.get()) return
        if (path == BusPaths.CAMERA_LINK_OFFER) {
            val session = sessionId ?: return
            val pending = pendingPreview ?: return
            if (CameraSppPreview.pullId(payload, session) != pending) return
            pendingPreview = null
            if (imageLink.isConnected || frozenProcessingGate.isActive) return
            val (config, frame) = CameraSppPreview.decode(data) ?: return
            if (!configureVideo(config, frame)) return
            host.log("cameraLinkStage stage=spp_preview bytes=" + data.size)
            previewHandler.removeCallbacks(previewPull)
            previewHandler.postDelayed(previewPull, CameraSppPreview.MIN_INTERVAL_MS)
            return
        }
        if (path != BusPaths.CAMERA_FREEZE_IMAGE_CHUNK) return
        val assembled = frozenChunkAssembler.accept(payload, data) ?: return
        if (assembled.metadata.sessionId != sessionId) return
        processFrozen(
            CameraLinkPacket(
                type = CameraLinkPacketType.FROZEN_IMAGE,
                requestId = assembled.metadata.requestId,
                meta = JSONObject()
                    .put("sessionId", assembled.metadata.sessionId)
                    .put("requestId", assembled.metadata.requestId)
                    .put("mimeType", "image/jpeg")
                    .put("width", assembled.metadata.width)
                    .put("height", assembled.metadata.height)
                    .put("rotationDegrees", assembled.metadata.rotationDegrees)
                    .toString(),
                payload = assembled.jpeg,
            ),
            transport = "spp",
        )
    }

    private fun handleSessionState(payload: JSONObject) {
        val incomingSession = payload.optString("sessionId")
        if (incomingSession.isBlank()) return
        when (payload.optString("state")) {
            "opened" -> {
                val config = payload.optJSONObject("config") ?: return
                if (config.optInt("protocolVersion") != 1 ||
                    config.optInt("width") !in 1..MAX_IMAGE_EDGE ||
                    config.optInt("height") !in 1..MAX_IMAGE_EDGE ||
                    config.optInt("fps") !in 1..60
                ) return
                sessionGeneration.incrementAndGet()
                sessionId = incomingSession
                resetPreview()
                if (config.opt(CameraSppPreview.CAPABILITY) == true) {
                    previewHandler.postDelayed(previewPull, 10_000L)
                }
                sessionStartedAtMs = SystemClock.elapsedRealtime()
                firstFrameLogged.set(false)
                frozenChunkAssembler.clear()
                synchronized(processedFrozenRequests) { processedFrozenRequests.clear() }
                liveTranslation.reset()
                overlayComposer.reset()
                liveOcr.resetPolicies()
                host.log("camera session opened")
            }
            "closed" -> if (sessionId == incomingSession) close()
        }
    }

    private fun resetPreview() {
        previewHandler.removeCallbacks(previewPull)
        pendingPreview = null
    }

    // Main-thread bus callbacks and this timer share a single outstanding pull.
    private fun requestPreview() {
        pendingPreview = null
        val session = sessionId ?: return
        if (closed.get() || imageLink.isConnected) return
        val network = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val capabilities = network.getNetworkCapabilities(network.activeNetwork)
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return
        if (!frozenProcessingGate.isActive) {
            val id = UUID.randomUUID().toString()
            if (host.send(BusPaths.CAMERA_LINK_OFFER, id, CameraSppPreview.request(session, id))) {
                pendingPreview = id
            }
        }
        // Allow a slow transfer to finish before replacing a lost request.
        previewHandler.postDelayed(previewPull, 6_000L)
    }

    private fun handleLinkOffer(payload: JSONObject) {
        val offer = CameraLinkOfferContract.decode(payload) ?: return
        if (offer.sessionId != sessionId) return
        imageLink.updateOffer(payload)
    }

    private fun sessionElapsedMs(): Long =
        (SystemClock.elapsedRealtime() - sessionStartedAtMs).coerceAtLeast(0L)

    private fun sendReverseOffer(offer: CameraLinkEndpointOffer): Boolean {
        if (closed.get() || sessionId != offer.sessionId) return false
        return host.send(
            BusPaths.CAMERA_LINK_OFFER,
            UUID.randomUUID().toString(),
            CameraLinkOfferContract.encode(offer),
        )
    }

    private fun configureVideo(packet: CameraLinkPacket, preview: CameraLinkPacket? = null): Boolean {
        val meta = runCatching { JSONObject(packet.meta) }.getOrNull() ?: return false
        if (meta.optString("mimeType") != "video/avc") return false
        val geometry = runCatching { LiveFrameGeometry.fromVideoConfigMetadata(meta) }
            .getOrNull() ?: return false
        val fps = meta.optInt("fps")
        if (geometry.rasterWidth !in 1..MAX_IMAGE_EDGE ||
            geometry.rasterHeight !in 1..MAX_IMAGE_EDGE || fps !in 1..60
        ) return false
        val oriented = geometry.orientedSize
        host.log(
            "video config raster=${geometry.rasterWidth}x${geometry.rasterHeight} " +
                "remainingRotation=${geometry.remainingRotationDegrees} " +
                "oriented=${oriented.width}x${oriented.height}",
        )
        decoder.configure(packet.payload, geometry, fps, preview)
        return true
    }

    private fun onLinkPacket(packet: CameraLinkPacket) {
        if (closed.get() || sessionId == null) return
        when (packet.type) {
            CameraLinkPacketType.VIDEO_CONFIG -> configureVideo(packet)
            CameraLinkPacketType.VIDEO_FRAME -> decoder.queue(packet)
            CameraLinkPacketType.FROZEN_IMAGE -> processFrozen(packet, transport = "wifi")
            else -> Unit
        }
    }

    private fun onLiveRecognized(
        frame: DecodedFrame,
        result: Text,
        script: OcrScript,
        continuation: () -> Unit,
    ) {
        val activeSession = sessionId
        if (closed.get() || activeSession == null || frozenProcessingGate.isActive) {
            continuation()
            return
        }
        val orientedSize = frame.geometry.orientedSize
        val targetLanguage = targetLanguage()
        val activeGeneration = sessionGeneration.get()
        val pending = runCatching {
            overlayComposer.observe(
                blocks = liveOcrBlocks(result),
                script = script,
                frameWidth = orientedSize.width,
                frameHeight = orientedSize.height,
                nowMs = SystemClock.elapsedRealtime(),
                targetLanguage = targetLanguage,
            )
        }.getOrElse {
            host.log("live overlay composition failed")
            continuation()
            return
        }
        overlayComposer.complete(pending, emptyMap())?.let { items ->
            if (!closed.get() && sessionId == activeSession && sessionGeneration.get() == activeGeneration) {
                sendLiveOverlay(activeSession, items)
            }
        }
        val candidates = overlayComposer.translationCandidates(pending, activeGeneration)
        continuation()
        frozenProcessingGate.runIfLive { liveTranslation.submit(candidates) }
    }

    private fun onLiveTranslations(updates: List<LiveTranslationUpdate>) {
        if (closed.get() || frozenProcessingGate.isActive || updates.isEmpty()) return
        val activeSession = sessionId ?: return
        val activeGeneration = sessionGeneration.get()
        val eligible = updates.filter { it.candidate.sessionGeneration == activeGeneration }
        val application = overlayComposer.applyTranslations(eligible, activeGeneration)
        host.log(
            "live translation callback candidates=${updates.size} requested=${eligible.size} " +
                "covered=${application.applied - application.fallback} fallback=${application.fallback} " +
                "stale=${application.rejected + updates.size - eligible.size}",
        )
        application.emitted?.let { items ->
            if (!closed.get() && sessionId == activeSession && sessionGeneration.get() == activeGeneration) {
                sendLiveOverlay(activeSession, items)
            }
        }
    }

    private fun processFrozen(packet: CameraLinkPacket, transport: String) {
        val meta = runCatching { JSONObject(packet.meta) }.getOrNull() ?: return
        val activeSession = sessionId ?: return
        val packetSession = meta.optString("sessionId")
        val requestId = meta.optLong("requestId", Long.MIN_VALUE)
        val width = meta.optInt("width")
        val height = meta.optInt("height")
        val rotation = frozenRemainingRotation(meta) ?: return
        val crop = meta.optJSONArray("crop")?.takeIf { it.length() == 4 }?.let {
            Rect(it.optInt(0), it.optInt(1), it.optInt(2), it.optInt(3))
        }
        if (packetSession != activeSession || requestId == Long.MIN_VALUE ||
            requestId != packet.requestId || meta.optString("mimeType") != "image/jpeg" ||
            width !in 1..MAX_IMAGE_EDGE || height !in 1..MAX_IMAGE_EDGE ||
            rotation !in setOf(0, 90, 180, 270) || packet.payload.isEmpty()
        ) return
        val requestKey = activeSession to requestId
        synchronized(processedFrozenRequests) {
            if (!processedFrozenRequests.add(requestKey)) return
            while (processedFrozenRequests.size > MAX_PROCESSED_FROZEN_REQUESTS) {
                processedFrozenRequests.remove(processedFrozenRequests.first())
            }
        }
        val frozenWork = runCatching { frozenProcessingGate.begin() }
            .getOrElse { return }
            ?: return
        val targetScript = liveOcr.activeScript().toPhoneOcrScript()
        val jpeg = packet.payload
        runCatching {
            logFrozenStage(
                stage = "frozen_received",
                requestId = requestId,
                detail = "transport=$transport bytes=${packet.payload.size}",
            )
            frozenExecutor.execute {
                val bitmap = runCatching { decodeFrozenJpeg(jpeg, width, height, crop, rotation) }
                    .getOrElse {
                        failFrozenProcessing(requestId, "decode", null, frozenWork, it)
                        return@execute
                    }
                runCatching {
                    logFrozenStage(
                        stage = "frozen_decoded",
                        requestId = requestId,
                        detail = "width=${bitmap.width} height=${bitmap.height}",
                    )
                    activeFrozenBitmaps += bitmap
                    if (closed.get()) {
                        finishFrozenProcessing(bitmap, frozenWork)
                        return@execute
                    }
                    if (geminiVisionEnabled()) {
                        readFrozenWithGemini(activeSession, requestId, bitmap, targetScript, frozenWork)
                    } else {
                        recognizeFrozenOnDevice(activeSession, requestId, bitmap, targetScript, frozenWork)
                    }
                }.onFailure {
                    failFrozenProcessing(requestId, "pipeline_start", bitmap, frozenWork, it)
                }
            }
        }.onFailure {
            failFrozenProcessing(requestId, "queue", null, frozenWork, it)
        }
    }

    private fun recognizeFrozenOnDevice(
        activeSession: String,
        requestId: Long,
        bitmap: Bitmap,
        targetScript: PhoneOcrScript,
        frozenWork: FrozenProcessingGate.Lease,
    ) {
        frozenOcr.recognize(
            bitmap = bitmap,
            targetScriptPlan = listOf(targetScript),
        ) { recognized ->
            if (closed.get()) {
                finishFrozenProcessing(bitmap, frozenWork)
                return@recognize
            }
            recognized.fold(
                onSuccess = { result ->
                    startFrozenTranslation(
                        activeSession = activeSession,
                        requestId = requestId,
                        bitmap = bitmap,
                        result = result,
                        frozenWork = frozenWork,
                    )
                },
                onFailure = {
                    failFrozenProcessing(requestId, "ocr", bitmap, frozenWork, it)
                },
            )
        }
    }

    private fun geminiVisionEnabled(): Boolean =
        preferences.getBoolean(LENS_PREF_GEMINI_VISION_FROZEN, false) &&
            preferences.getString(LENS_TRANSLATION_PREF_GEMINI_API_KEY, "").orEmpty().isNotBlank() &&
            !preferences.getString(LENS_TRANSLATION_PREF_ENGINE, null)
                .equals(TranslationEngine.MLKIT_OFFLINE.name, ignoreCase = true)

    /**
     * Gemini reads and translates the photo in one call, covering scripts the bundled ML Kit
     * recognizers cannot read (Thai, Arabic, Cyrillic...). Any failure, an empty reading
     * included, falls back to the on-device path so a quota or network error never costs the
     * user the frozen result they would have had without the option.
     */
    private fun readFrozenWithGemini(
        activeSession: String,
        requestId: Long,
        bitmap: Bitmap,
        targetScript: PhoneOcrScript,
        frozenWork: FrozenProcessingGate.Lease,
    ) {
        val jpeg = runCatching { encodeGeminiVisionJpeg(bitmap) }.getOrElse {
            logFrozenStage("frozen_vision_failed", requestId, "reason=encode fallback=on_device")
            recognizeFrozenOnDevice(activeSession, requestId, bitmap, targetScript, frozenWork)
            return
        }
        logFrozenStage("frozen_vision_start", requestId, "bytes=${jpeg.size}")
        val requestKey = activeSession to requestId
        latestVisionRequest = requestKey
        // Only the newest freeze is still on the glasses; an older photo still queued here
        // would hold live OCR paused and spend quota for a result nobody sees.
        fun superseded() = latestVisionRequest != requestKey || sessionId != activeSession
        lateinit var request: GeminiVisionReader.Request
        request = geminiVision.newRequest(
            jpeg = jpeg,
            width = bitmap.width,
            height = bitmap.height,
            targetLanguage = targetLanguage(),
            shouldSend = { !closed.get() && !superseded() && geminiVisionEnabled() },
        ) { result ->
            activeFrozenTranslations -= request
            if (closed.get() || sessionId != activeSession || superseded()) {
                finishFrozenProcessing(bitmap, frozenWork)
                return@newRequest
            }
            val paragraphs = result.getOrNull().orEmpty()
            if (paragraphs.isEmpty()) {
                val reason = (result.exceptionOrNull() as? GeminiVisionException)?.reason ?: "empty"
                logFrozenStage("frozen_vision_failed", requestId, "reason=$reason fallback=on_device")
                runCatching {
                    frozenExecutor.execute {
                        if (closed.get() || sessionId != activeSession) {
                            finishFrozenProcessing(bitmap, frozenWork)
                            return@execute
                        }
                        runCatching {
                            recognizeFrozenOnDevice(activeSession, requestId, bitmap, targetScript, frozenWork)
                        }.onFailure { failFrozenProcessing(requestId, "vision_fallback", bitmap, frozenWork, it) }
                    }
                }.onFailure { failFrozenProcessing(requestId, "vision_fallback", bitmap, frozenWork, it) }
                return@newRequest
            }
            try {
                val overlay = geminiVisionOverlay(paragraphs)
                val lines = overlay.paragraphs.map { paragraph ->
                    val box = paragraph.bounds
                    OcrLine(
                        source = paragraph.source,
                        box = Rect(box.left, box.top, box.right, box.bottom),
                        medianLineHeight = box.height.toFloat() / paragraph.lineCount,
                        // Frozen panels are budgeted viewport-wide on the glasses, so the
                        // live-only growth and column hints stay neutral here.
                        growDown = 0f,
                        column = -1,
                    )
                }
                logFrozenStage("frozen_vision_done", requestId, "items=${lines.size}")
                sendOverlay(
                    BusPaths.CAMERA_FREEZE_RESULT, activeSession, requestId,
                    lines, overlay.translations, bitmap.width, bitmap.height,
                )
            } finally {
                finishFrozenProcessing(bitmap, frozenWork)
            }
        }
        activeFrozenTranslations += request
        // close() may have snapshotted the active calls between the caller's closed check and
        // the registration above; it would never cancel this upload.
        if (closed.get()) {
            activeFrozenTranslations -= request
            request.cancel()
            finishFrozenProcessing(bitmap, frozenWork)
            return
        }
        request.start()
    }

    private fun startFrozenTranslation(
        activeSession: String,
        requestId: Long,
        bitmap: Bitmap,
        result: PhoneFrozenOcrResult,
        frozenWork: FrozenProcessingGate.Lease,
    ) {
        var translation: TranslationCall? = null
        runCatching {
            val lines = frozenOcrLines(result.text)
            logFrozenStage(
                stage = "frozen_ocr_done",
                requestId = requestId,
                detail = "script=${result.script.wireValue} items=${lines.size}",
            )
            val batch = FrozenTranslationBatch(
                translator = translator,
                requestPrefix = "freeze-$requestId",
                targetLanguage = targetLanguage(),
                mode = result.script.toRecognizerMode(),
                sources = lines.map(OcrLine::source),
                log = host::log,
                onComplete = { translations ->
                    try {
                        translation?.let { activeFrozenTranslations -= it }
                        logFrozenStage(
                            stage = "frozen_translated",
                            requestId = requestId,
                            detail = "requested=${lines.size} results=${translations.size}",
                        )
                        if (!closed.get() && sessionId == activeSession) {
                            sendOverlay(
                                BusPaths.CAMERA_FREEZE_RESULT, activeSession, requestId,
                                lines, translations, bitmap.width, bitmap.height,
                            )
                        }
                    } finally {
                        finishFrozenProcessing(bitmap, frozenWork)
                    }
                },
            )
            translation = batch
            activeFrozenTranslations += batch
            batch.start()
        }.onFailure { failure ->
            translation?.let {
                activeFrozenTranslations -= it
                it.cancel()
            }
            failFrozenProcessing(requestId, "translation_start", bitmap, frozenWork, failure)
        }
    }

    private fun failFrozenProcessing(
        requestId: Long,
        step: String,
        bitmap: Bitmap?,
        frozenWork: FrozenProcessingGate.Lease,
        failure: Throwable,
    ) {
        try {
            if (!closed.get()) {
                logFrozenStage(
                    stage = "frozen_failed",
                    requestId = requestId,
                    detail = "step=$step type=${failure.javaClass.simpleName}",
                )
            }
        } finally {
            finishFrozenProcessing(bitmap, frozenWork)
        }
    }

    private fun finishFrozenProcessing(
        bitmap: Bitmap?,
        frozenWork: FrozenProcessingGate.Lease,
    ) {
        try {
            bitmap?.let(::recycleFrozen)
        } finally {
            frozenWork.close()
        }
    }

    private fun logFrozenStage(stage: String, requestId: Long, detail: String) {
        host.log(
            "cameraLinkStage stage=$stage requestId=$requestId $detail " +
                "elapsedMs=${sessionElapsedMs()}",
        )
    }

    private fun sendOverlay(
        path: String,
        activeSession: String,
        requestId: Long?,
        lines: List<OcrLine>,
        translations: Map<String, TranslationResult>,
        width: Int,
        height: Int,
    ) {
        val items = JSONArray()
        var fallbackCount = 0
        lines.take(CameraOverlayContract.MAX_ITEMS).forEach { line ->
            val box = normalizedBox(line.box, width, height) ?: return@forEach
            val display = overlayDisplay(line.source, translations[line.source])
            if (display.fallback) fallbackCount += 1
            items.put(
                JSONObject()
                    .put("text", display.text)
                    .put(
                        "box",
                        JSONObject()
                            .put("left", box[0]).put("top", box[1])
                            .put("right", box[2]).put("bottom", box[3]),
                    )
                    .put("role", display.role)
                    .apply { display.reason?.let { put("reason", it) } }
                    .put("layout", paragraphLayoutJson(line, height)),
            )
        }
        val payload = JSONObject()
            .put("version", CameraOverlayContract.VERSION)
            .put("sessionId", activeSession)
            .put("seq", seq.incrementAndGet())
            .put("items", items)
        if (requestId != null) payload.put("requestId", requestId)
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8).size
        val dispatchAccepted = host.send(
            path,
            requestId?.toString() ?: UUID.randomUUID().toString(),
            payload,
        )
        host.log(
            "overlay dispatch path=$path requestId=${requestId ?: "-"} " +
                "candidates=${lines.size} requested=${translations.size} " +
                "covered=${items.length() - fallbackCount} fallback=$fallbackCount " +
                "itemCount=${items.length()} jsonUtf8Bytes=$payloadBytes " +
                "warningOver3KiB=${payloadBytes > THREE_KIB} dispatchAccepted=$dispatchAccepted",
        )
    }

    private fun sendLiveOverlay(
        activeSession: String,
        composed: List<ComposedLiveOverlayItem>,
    ) {
        val items = JSONArray()
        composed.take(CameraOverlayContract.MAX_ITEMS).forEach { item ->
            items.put(
                JSONObject()
                    .put("id", item.id.take(CameraOverlayContract.MAX_ID_CHARS))
                    .put("text", item.text)
                    .put(
                        "box",
                        JSONObject()
                            .put("left", item.box.left)
                            .put("top", item.box.top)
                            .put("right", item.box.right)
                            .put("bottom", item.box.bottom),
                    )
                    .put("role", item.role)
                    .apply { item.reason?.let { put("reason", it) } }
                    .put("layout", paragraphLayoutJson(item.layout)),
            )
        }
        val payload = JSONObject()
            .put("version", CameraOverlayContract.VERSION)
            .put("sessionId", activeSession)
            .put("seq", seq.incrementAndGet())
            .put("items", items)
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8).size
        val fallbackCount = composed.count { it.role != ROLE_TRANSLATION }
        val dispatchAccepted = host.send(
            BusPaths.CAMERA_OVERLAY,
            UUID.randomUUID().toString(),
            payload,
        )
        host.log(
            "overlay dispatch path=${BusPaths.CAMERA_OVERLAY} candidates=${composed.size} " +
                "requested=${composed.size} covered=${composed.size - fallbackCount} " +
                "fallback=$fallbackCount itemCount=${items.length()} jsonUtf8Bytes=$payloadBytes " +
                "warningOver3KiB=${payloadBytes > THREE_KIB} dispatchAccepted=$dispatchAccepted",
        )
    }

    private fun paragraphLayoutJson(line: OcrLine, height: Int): JSONObject =
        normalizedParagraphLayoutJson(
            medianLineHeight = line.medianLineHeight,
            growDown = line.growDown,
            frameHeight = height,
            column = line.column,
        )

    private fun liveOcrBlocks(text: Text): List<LiveFrameParagraphBlock> =
        text.textBlocks.mapNotNull { block ->
            val lines = block.lines.mapNotNull { line ->
                val source = normalizeSource(line.text)
                val box = line.boundingBox
                if (source.isBlank() || box == null || box.width() <= 0 || box.height() <= 0) {
                    null
                } else {
                    LiveFrameParagraphLine(
                        source = source,
                        bounds = FrozenLayoutRect(box.left, box.top, box.right, box.bottom),
                    )
                }
            }
            lines.takeIf { it.isNotEmpty() }?.let(::LiveFrameParagraphBlock)
        }

    private fun frozenOcrLines(text: Text): List<OcrLine> {
        val blocks = text.textBlocks.mapNotNull { block ->
            val lines = block.lines.mapNotNull { line ->
                val source = normalizeSource(line.text)
                val box = line.boundingBox
                if (source.isBlank() || box == null || box.width() <= 0 || box.height() <= 0) {
                    null
                } else {
                    FrozenLayoutLine(
                        text = source,
                        bounds = FrozenLayoutRect(box.left, box.top, box.right, box.bottom),
                    )
                }
            }
            lines.takeIf { it.isNotEmpty() }?.let(::FrozenLayoutBlock)
        }
        return aggregateFrozenOverlayLines(blocks)
            .map { line ->
                OcrLine(
                    source = line.source,
                    box = Rect(line.bounds.left, line.bounds.top, line.bounds.right, line.bounds.bottom),
                    medianLineHeight = line.medianLineHeight,
                    growDown = line.growDown,
                    column = line.column,
                )
            }
            .take(CameraOverlayContract.MAX_ITEMS)
    }

    private fun normalizeSource(value: String): String =
        value.trim().replace(Regex("\\s+"), " ")

    private fun normalizedBox(box: Rect, width: Int, height: Int): FloatArray? {
        if (width <= 0 || height <= 0) return null
        val values = floatArrayOf(
            (box.left.toFloat() / width).coerceIn(0f, 1f),
            (box.top.toFloat() / height).coerceIn(0f, 1f),
            (box.right.toFloat() / width).coerceIn(0f, 1f),
            (box.bottom.toFloat() / height).coerceIn(0f, 1f),
        )
        return values.takeIf { it[0] < it[2] && it[1] < it[3] }
    }

    private fun targetLanguage(): String = preferences.getString(
        LENS_TRANSLATION_PREF_TARGET_LANG,
        LENS_TRANSLATION_TARGET_LANG_DEFAULT,
    ).orEmpty().trim().takeIf(String::isNotBlank) ?: LENS_TRANSLATION_TARGET_LANG_DEFAULT

    @Suppress("DEPRECATION")
    private fun decodeFrozenJpeg(
        jpeg: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        crop: Rect?,
        rotationDegrees: Int,
    ): Bitmap {
        var bitmap = if (crop != null) {
            require(crop.width() > 0 && crop.height() > 0)
            val regionDecoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
                ?: error("JPEG region decoder unavailable")
            try {
                regionDecoder.decodeRegion(crop, BitmapFactory.Options()) ?: error("JPEG crop decode failed")
            } finally {
                regionDecoder.recycle()
            }
        } else {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: error("JPEG decode failed")
        }
        if (rotationDegrees != 0) {
            val rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height,
                Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true,
            )
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        if (bitmap.width != targetWidth || bitmap.height != targetHeight) {
            val scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        return bitmap
    }

    private fun PhoneOcrScript.toRecognizerMode(): LensRecognizerMode = when (this) {
        PhoneOcrScript.LATIN -> LensRecognizerMode.LATIN
        PhoneOcrScript.JAPANESE -> LensRecognizerMode.JAPANESE
        PhoneOcrScript.CHINESE -> LensRecognizerMode.CHINESE
        PhoneOcrScript.KOREAN -> LensRecognizerMode.KOREAN
        PhoneOcrScript.DEVANAGARI -> LensRecognizerMode.DEVANAGARI
    }

    private fun OcrScript.toRecognizerMode(): LensRecognizerMode = when (this) {
        OcrScript.LATIN -> LensRecognizerMode.LATIN
        OcrScript.JAPANESE -> LensRecognizerMode.JAPANESE
        OcrScript.CHINESE -> LensRecognizerMode.CHINESE
        OcrScript.KOREAN -> LensRecognizerMode.KOREAN
        OcrScript.DEVANAGARI -> LensRecognizerMode.DEVANAGARI
    }

    private fun OcrScript.toPhoneOcrScript(): PhoneOcrScript = when (this) {
        OcrScript.LATIN -> PhoneOcrScript.LATIN
        OcrScript.JAPANESE -> PhoneOcrScript.JAPANESE
        OcrScript.CHINESE -> PhoneOcrScript.CHINESE
        OcrScript.KOREAN -> PhoneOcrScript.KOREAN
        OcrScript.DEVANAGARI -> PhoneOcrScript.DEVANAGARI
    }

    private fun encodeGeminiVisionJpeg(bitmap: Bitmap): ByteArray {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longEdge > GEMINI_VISION_MAX_IMAGE_EDGE) {
            val factor = GEMINI_VISION_MAX_IMAGE_EDGE.toFloat() / longEdge
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * factor).toInt().coerceAtLeast(1),
                (bitmap.height * factor).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        return try {
            ByteArrayOutputStream().use { output ->
                check(scaled.compress(Bitmap.CompressFormat.JPEG, GEMINI_VISION_JPEG_QUALITY, output))
                output.toByteArray()
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun recycleFrozen(bitmap: Bitmap) {
        activeFrozenBitmaps -= bitmap
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sessionId = null
        resetPreview()
        frozenProcessingGate.close()
        frozenChunkAssembler.clear()
        synchronized(processedFrozenRequests) { processedFrozenRequests.clear() }
        imageLink.close()
        decoder.close()
        liveOcr.close()
        sessionGeneration.incrementAndGet()
        liveTranslation.close()
        activeFrozenTranslations.toList().forEach(TranslationCall::cancel)
        activeFrozenTranslations.clear()
        frozenExecutor.shutdownNow()
        frozenOcr.close()
        geminiVision.close()
        translator.close()
        activeFrozenBitmaps.toList().forEach(::recycleFrozen)
        holder.close()
        pool.close()
        overlayComposer.reset()
        host.log("camera session closed")
    }

    private companion object {
        const val MAX_IMAGE_EDGE = 4096
        const val MAX_PROCESSED_FROZEN_REQUESTS = 64
        const val THREE_KIB = 3 * 1024
    }
}
