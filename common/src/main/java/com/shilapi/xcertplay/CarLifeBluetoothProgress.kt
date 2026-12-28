package com.shilapi.xcertplay

internal class CarLifeBluetoothProgress {
    private var ticket: Long? = null
    private var until = 0L

    @Synchronized fun started(session: Long, now: Long) {
        ticket = session
        until = now + 5_000L
    }

    @Synchronized fun finished(session: Long, now: Long, connected: Boolean) {
        if (ticket != session) return
        until = if (connected) now + 3_000L else 0L
    }

    @Synchronized fun pending(session: Long, now: Long): Boolean = ticket == session && now < until
}
