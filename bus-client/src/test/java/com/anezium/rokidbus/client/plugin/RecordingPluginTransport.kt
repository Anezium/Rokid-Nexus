package com.anezium.rokidbus.client.plugin

import org.json.JSONObject

/** Snapshots outbound payloads so later caller mutations cannot change what the test observed. */
internal class RecordingPluginTransport(
    private val acceptImmediate: Boolean = false,
) : NexusPluginTransport {
    lateinit var listener: NexusPluginTransport.Listener
    val connected get() = ::listener.isInitialized
    var closeCount = 0
    var featureBits = 0
    // Default to the registration-message path until the hub can answer grants directly.
    var directCapabilities: String? = null
    var sendAccepted = true
    var binaryAccepted = true
    val sends = mutableListOf<Pair<String, JSONObject>>()
    val sendIds = mutableListOf<String>()
    val binarySends = mutableListOf<Triple<String, JSONObject, ByteArray>>()

    override fun connect(listener: NexusPluginTransport.Listener) {
        this.listener = listener
    }

    override fun send(path: String, id: String, payload: JSONObject): Boolean {
        sends += path to JSONObject(payload.toString())
        sendIds += id
        return sendAccepted
    }

    override fun sendImmediate(path: String, id: String, payload: JSONObject): Boolean =
        acceptImmediate && send(path, id, payload)

    override fun sendBinary(path: String, id: String, payload: JSONObject, data: ByteArray): Boolean {
        binarySends += Triple(path, JSONObject(payload.toString()), data.copyOf())
        return binaryAccepted && sendAccepted
    }

    override fun capabilities(): Int = featureBits
    override fun approvedCapabilities(): String? = directCapabilities
    override fun close() { closeCount++ }
}
