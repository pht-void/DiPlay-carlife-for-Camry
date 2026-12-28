package com.shilapi.xcertplay

internal class CarLifeBleWindow {
    private var started: Long? = null
    private var attempted = false

    fun begin(now: Long, manual: Boolean) {
        if (started != null && !manual) return
        started = now
        attempted = false
    }

    fun stop() {
        started = null
        attempted = false
    }

    fun pending(now: Long): Boolean = started?.let { now - it in 0 until 23_000L } == true

    fun broadcasting(now: Long): Boolean = attempted && pending(now)

    fun take(now: Long): Boolean {
        val start = started ?: return false
        if (attempted || now - start !in 8000L until 23_000L) return false
        attempted = true
        return true
    }
}
