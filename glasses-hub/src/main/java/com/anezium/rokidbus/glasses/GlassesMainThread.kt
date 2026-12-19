package com.anezium.rokidbus.glasses

import android.os.Handler
import android.os.Looper

private val mainThreadHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

internal fun runOnMain(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) block() else mainThreadHandler.post(block)
}
