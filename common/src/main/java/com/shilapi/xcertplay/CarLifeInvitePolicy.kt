package com.shilapi.xcertplay

internal class CarLifeInvitePolicy {
    private enum class State { STARTING, RECOVERING, PASSIVE, STOPPED }

    private var state = State.STARTING
    private var attempts = 0
    private var lastInvite: Long? = null
    private var recoverUntil = 0L

    @Synchronized fun start(manual: Boolean) {
        if (!manual && state != State.STOPPED) return
        state = State.STARTING
        attempts = 0
        lastInvite = null
    }

    @Synchronized fun stop() {
        state = State.STOPPED
    }

    @Synchronized fun recover(now: Long) {
        state = State.RECOVERING
        attempts = 0
        lastInvite = null
        recoverUntil = now + 60_000L
    }

    @Synchronized fun bluetoothConnected(now: Long): Boolean {
        expire(now)
        if (state != State.PASSIVE) return false
        if (lastInvite?.let { now - it < 15_000L } == true) return false
        start(manual = true)
        return true
    }

    @Synchronized fun take(now: Long, known: Boolean): Int? {
        expire(now)
        if (state == State.STOPPED || state == State.PASSIVE) return null
        if (lastInvite?.let { now - it < retryDelay(now, attempts, known) } == true) return null
        lastInvite = now
        attempts++
        if (state == State.STARTING && attempts >= 3) state = State.PASSIVE
        return attempts
    }

    @Synchronized fun retryDelay(now: Long, attempt: Int, known: Boolean): Long {
        expire(now)
        val delay = CarLifeStartup.retryDelay(attempt, known)
        return if (state == State.RECOVERING && known) delay.coerceAtMost(5_000L) else delay
    }

    private fun expire(now: Long) {
        if (state == State.RECOVERING && now >= recoverUntil) state = State.PASSIVE
    }
}
