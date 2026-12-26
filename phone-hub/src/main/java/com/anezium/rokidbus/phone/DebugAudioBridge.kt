package com.anezium.rokidbus.phone

/**
 * Minimal hook between [BusHubService] (main source set) and the debug-only live audio injector
 * under `src/debug`. Every active operation is gated on [BuildConfig.DEBUG], leaving release
 * builds completely inert.
 */
internal interface DebugAudioHost {
    fun hasActiveAudioLease(): Boolean
    fun hasActiveVirtualMicLease(): Boolean
    fun activeLeaseSummary(): String?
    fun injectPcmFrame(data: ByteArray, offset: Int, length: Int): Boolean
}

internal object DebugAudioBridge {
    private val lock = Any()

    @Volatile private var host: DebugAudioHost? = null
    @Volatile private var suppressingHardwareMic: Boolean = false
    @Volatile private var virtualMicEnabled: Boolean = false
    @Volatile private var leaseObserver: ((Boolean) -> Unit)? = null

    fun attach(target: DebugAudioHost) {
        if (!BuildConfig.DEBUG) return
        val active = synchronized(lock) {
            host = target
            target.hasActiveAudioLease()
        }
        notifyLeaseChanged(active)
    }

    fun detach(target: DebugAudioHost) {
        if (!BuildConfig.DEBUG) return
        val detached = synchronized(lock) {
            if (host !== target) return
            host = null
            suppressingHardwareMic = false
            virtualMicEnabled = false
            true
        }
        if (detached) notifyLeaseChanged(false)
    }

    fun isAttached(): Boolean = BuildConfig.DEBUG && host != null

    fun isSuppressingHardwareMic(): Boolean = BuildConfig.DEBUG && suppressingHardwareMic

    fun setSuppressingHardwareMic(enabled: Boolean) {
        if (!BuildConfig.DEBUG) return
        suppressingHardwareMic = enabled
    }

    fun isVirtualMicEnabled(): Boolean = BuildConfig.DEBUG && virtualMicEnabled

    fun setVirtualMicEnabled(enabled: Boolean) {
        if (!BuildConfig.DEBUG) return
        virtualMicEnabled = enabled
    }

    fun setLeaseObserver(observer: ((Boolean) -> Unit)?) {
        if (!BuildConfig.DEBUG) return
        leaseObserver = observer
    }

    fun notifyLeaseChanged(active: Boolean) {
        if (!BuildConfig.DEBUG) return
        runCatching { leaseObserver?.invoke(active) }
    }

    fun hasActiveAudioLease(): Boolean {
        if (!BuildConfig.DEBUG) return false
        return host?.hasActiveAudioLease() == true
    }

    fun hasActiveVirtualMicLease(): Boolean {
        if (!BuildConfig.DEBUG) return false
        return host?.hasActiveVirtualMicLease() == true
    }

    fun activeLeaseSummary(): String? {
        if (!BuildConfig.DEBUG) return null
        return host?.activeLeaseSummary()
    }

    fun injectPcmFrame(data: ByteArray, offset: Int = 0, length: Int = data.size): Boolean {
        if (!BuildConfig.DEBUG) return false
        return host?.injectPcmFrame(data, offset, length) == true
    }
}
