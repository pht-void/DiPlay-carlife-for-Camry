package com.shilapi.xcertplay

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

internal class CarLifeBluetoothDialer {
    private val dialing = AtomicBoolean()

    fun <Socket : Closeable> connect(
        allowed: () -> Boolean,
        valid: () -> Boolean,
        create: () -> Socket,
        open: (Socket) -> Unit,
    ): Socket? {
        if (!dialing.compareAndSet(false, true)) return null
        var socket: Socket? = null
        var handedOff = false
        try {
            if (!allowed()) return null
            socket = create()
            if (!valid()) return null
            open(socket)
            if (!valid()) return null
            handedOff = true
            return socket
        } finally {
            if (!handedOff) runCatching { socket?.close() }
            dialing.set(false)
        }
    }
}
