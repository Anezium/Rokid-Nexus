package com.anezium.rokidbus.plugin.assistant

internal object LiveAudioDebugTap {
    fun onInput(pcm16k: ByteArray) = Unit
    fun onOutput(pcm24k: ByteArray, offset: Int, count: Int) = Unit
}
