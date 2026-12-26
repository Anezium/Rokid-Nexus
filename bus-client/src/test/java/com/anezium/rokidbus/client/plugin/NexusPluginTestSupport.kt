package com.anezium.rokidbus.client.plugin

import org.json.JSONObject

internal data class SentMessage(
    val path: String,
    val id: String,
    val payload: JSONObject,
)

internal class FakeSessionTransport(
    var features: Int = 0,
    var grants: String? = null,
    private val binaryAccepted: Boolean = true,
) : NexusPluginTransport {
    lateinit var listener: NexusPluginTransport.Listener
    val sends = mutableListOf<SentMessage>()
    var sendSucceeds = true
    var closed = false

    override fun connect(listener: NexusPluginTransport.Listener) {
        this.listener = listener
    }

    override fun send(path: String, id: String, payload: JSONObject): Boolean {
        sends += SentMessage(path, id, JSONObject(payload.toString()))
        return sendSucceeds
    }

    val immediate = mutableListOf<String>()
    override fun sendImmediate(path: String, id: String, payload: JSONObject): Boolean {
        immediate += path
        return send(path, id, payload)
    }

    override fun sendBinary(
        path: String,
        id: String,
        payload: JSONObject,
        data: ByteArray,
    ): Boolean = binaryAccepted

    override fun capabilities(): Int = features

    override fun approvedCapabilities(): String? = grants

    override fun close() {
        closed = true
    }
}
