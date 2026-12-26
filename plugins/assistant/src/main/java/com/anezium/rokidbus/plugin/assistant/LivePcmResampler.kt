package com.anezium.rokidbus.plugin.assistant

/** Advance two thirds of an input sample per output. Retain the left endpoint across packets. */
internal class LivePcmResampler {
    private var previous: Int? = null
    private var phase = 0

    fun convert(pcm: ByteArray): ByteArray {
        require(pcm.size % 2 == 0)
        val output = ByteArray(pcm.size / 2 * 3 + 2)
        var position = 0
        for (index in pcm.indices step 2) {
            val current = (pcm[index].toInt() and 255) or (pcm[index + 1].toInt() shl 8)
            val left = previous
            if (left != null) {
                while (phase < 3) {
                    val sample = (left * (3 - phase) + current * phase) / 3
                    output[position++] = sample.toByte()
                    output[position++] = (sample shr 8).toByte()
                    phase += 2
                }
                phase -= 3
            }
            previous = current
        }
        return output.copyOf(position)
    }
}
