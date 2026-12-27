package com.shilapi.xcertplay

internal class CarLifeHandoff {
    companion object {
        fun canRelease(type: Int, attached: Boolean, connected: Boolean) =
            type == 9 && !attached && !connected
    }

    private var idleObserved = false

    fun ready(busy: Boolean): Boolean {
        val ready = idleObserved && !busy
        idleObserved = !busy
        return ready
    }
}
