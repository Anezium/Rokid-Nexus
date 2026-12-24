package com.anezium.rokidbus.shared

import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** One pull authorizes one independently decodable preview on the protected camera channel. */
object CameraSppPreview {
    const val CAPABILITY = "sppKeyFrameV1"
    const val MIN_INTERVAL_MS = 2_000L
    private const val MODE = "spp_keyframe_v1"
    private const val MAX_BYTES = FrozenImageChunkContract.CHUNK_BYTES

    fun request(sessionId: String, pullId: String): JSONObject = JSONObject()
        .put("mode", MODE)
        .put("sessionId", sessionId)
        .put("pullId", pullId)

    fun pullId(payload: JSONObject, sessionId: String): String? {
        if (payload.opt("mode") != MODE || payload.opt("sessionId") != sessionId) return null
        return (payload.opt("pullId") as? String)?.takeIf { it.isNotBlank() && it.length <= 64 }
    }

    private fun valid(config: CameraLinkPacket, frame: CameraLinkPacket) =
        config.type == CameraLinkPacketType.VIDEO_CONFIG && config.payload.isNotEmpty() &&
            frame.type == CameraLinkPacketType.VIDEO_FRAME && frame.payload.isNotEmpty() &&
            frame.flags == CameraLinkPacketFlags.KEY_FRAME

    fun encode(config: CameraLinkPacket, frame: CameraLinkPacket): ByteArray? {
        if (!valid(config, frame) || config.payload.size > MAX_BYTES - frame.payload.size) return null
        val output = ByteArrayOutputStream()
        CameraLinkProtocol.write(output, config)
        CameraLinkProtocol.write(output, frame)
        return if (output.size() <= MAX_BYTES) output.toByteArray() else null
    }

    fun decode(data: ByteArray): Pair<CameraLinkPacket, CameraLinkPacket>? {
        if (data.size > MAX_BYTES) return null
        val input = data.inputStream()
        return runCatching {
            val config = CameraLinkProtocol.read(input) ?: return null
            val frame = CameraLinkProtocol.read(input) ?: return null
            if (input.available() != 0 || !valid(config, frame)) return null
            config to frame
        }.getOrNull()
    }
}
