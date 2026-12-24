package com.anezium.rokidbus.phone

internal class MemoryStorage : PluginGrantStorage {
    var value: String? = null

    override fun read(): String? = value

    override fun write(value: String) {
        this.value = value
    }
}
