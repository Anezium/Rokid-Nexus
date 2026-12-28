package com.anezium.rokidbus.plugin.meta

import com.anezium.rokidbus.shared.CameraFrameGeometry
import com.anezium.rokidbus.shared.CameraLinkPacket
import com.anezium.rokidbus.shared.CameraLinkPacketFlags
import com.anezium.rokidbus.shared.CameraLinkPacketType
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** Repackages the glasses encoder stream without decoding or recording it on the phone. */
internal class RokidCallVideoFrames {
    data class Frame(val annexB: ByteArray, val rotation: Int, val intervalMicros: Long)

    private data class Config(val parameters: ByteArray, val rotation: Int, val fps: Int)

    private var config: Config? = null
    private var awaitingKeyFrame = true
    private var lastFrameId: Long? = null

    fun accept(packet: CameraLinkPacket): Frame? {
        when (packet.type) {
            CameraLinkPacketType.VIDEO_CONFIG -> {
                val next = decodeConfig(packet)
                val previous = config
                if (previous == null || next == null ||
                    previous.rotation != next.rotation || previous.fps != next.fps ||
                    !previous.parameters.contentEquals(next.parameters)
                ) awaitingKeyFrame = true
                config = next
                return null
            }
            CameraLinkPacketType.VIDEO_FRAME -> Unit
            else -> return null
        }
        val settings = config ?: return null
        val key = packet.flags and CameraLinkPacketFlags.KEY_FRAME != 0
        val priorId = lastFrameId
        if (priorId != null && packet.requestId != priorId + 1) awaitingKeyFrame = true
        lastFrameId = packet.requestId
        if (!key && awaitingKeyFrame) return null
        val annexB = toAnnexB(packet.payload) ?: run {
            awaitingKeyFrame = true
            return null
        }
        awaitingKeyFrame = false
        return Frame(
            annexB = if (key) settings.parameters + annexB else annexB,
            rotation = settings.rotation,
            intervalMicros = 1_000_000L / settings.fps,
        )
    }

    private fun decodeConfig(packet: CameraLinkPacket): Config? = runCatching {
        val info = JSONObject(packet.meta)
        if (info.optString("mimeType") != "video/avc" || packet.payload.size > MAX_CONFIG_BYTES) return@runCatching null
        val geometry = CameraFrameGeometry.fromVideoConfigMetadata(info)
        val fps = info.optInt("fps")
        if (fps !in 1..60 || geometry.rasterWidth !in 1..1920 || geometry.rasterHeight !in 1..1920) return@runCatching null
        Config(toAnnexB(packet.payload) ?: return@runCatching null, geometry.remainingRotationDegrees / 90, fps)
    }.getOrNull()

    private fun toAnnexB(bytes: ByteArray): ByteArray? {
        if (bytes.size !in 4..MAX_FRAME_BYTES) return null
        if (bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            bytes[2] == 0.toByte() && bytes[3] == 1.toByte()
        ) return bytes

        // A four-byte NAL length can begin with the same bytes as a short start code.
        return convertLengthPrefixed(bytes) ?: bytes.takeIf {
            it[0] == 0.toByte() && it[1] == 0.toByte() && it[2] == 1.toByte()
        }
    }

    private fun convertLengthPrefixed(bytes: ByteArray): ByteArray? {
        val converted = ByteArrayOutputStream(bytes.size)
        var index = 0
        while (index <= bytes.size - START_CODE.size) {
            var size = 0
            repeat(START_CODE.size) { size = (size shl 8) or (bytes[index++].toInt() and 0xff) }
            if (size <= 0 || size > bytes.size - index) return null
            converted.write(START_CODE)
            converted.write(bytes, index, size)
            index += size
        }
        return if (index == bytes.size) converted.toByteArray() else null
    }

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)
        const val MAX_CONFIG_BYTES = 16_384
        const val MAX_FRAME_BYTES = 1_048_576 - MAX_CONFIG_BYTES
    }
}
