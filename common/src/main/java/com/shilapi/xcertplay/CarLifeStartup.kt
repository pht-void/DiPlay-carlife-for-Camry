package com.shilapi.xcertplay

internal object CarLifeStartup {
    enum class DirectAction { WAIT, REFRESH, INVITE }

    fun retryDelay(attempt: Int, known: Boolean): Long = when {
        attempt >= 6 -> 15_000L
        known && attempt <= 2 -> 2_500L
        else -> 5_000L
    }

    class FastPeer(private val allowInvite: Boolean = true) {
        private var availableSince: Long? = null
        private var tried = false
        private var blocked = false

        fun action(elapsed: Long, available: Boolean, busy: Boolean, refreshed: Boolean): DirectAction {
            if (busy) blocked = true
            if (!available) availableSince = null
            if (blocked || tried) return DirectAction.WAIT
            if (!available) return if (!refreshed && elapsed >= 4_000L) DirectAction.REFRESH else DirectAction.WAIT
            if (!allowInvite) return DirectAction.WAIT
            val first = availableSince ?: elapsed.also { availableSince = it }
            if (elapsed < 3_000L || elapsed - first < 1_000L) return DirectAction.WAIT
            tried = true
            return DirectAction.INVITE
        }
    }

    fun directAction(elapsed: Long, matched: Boolean, refreshed: Boolean): DirectAction = when {
        matched && elapsed >= 22_500L -> DirectAction.INVITE
        !matched && !refreshed && elapsed >= 15_000L -> DirectAction.REFRESH
        else -> DirectAction.WAIT
    }

    fun needsForeground(transport: CarLifeTransport?, focused: Boolean, connected: Boolean) =
        transport == CarLifeTransport.WIFI_HOTSPOT && !focused && connected

    enum class TransportAction { NONE, USB, RESUME }
    enum class UsbHandoffAction { WAIT, USB, WIRELESS }

    fun usbPreemptsLaunch(usb: Boolean, launching: Boolean, current: CarLifeTransport?): Boolean =
        usb && launching && current != CarLifeTransport.USB

    fun usbHandoffAction(attached: Boolean?, permissionPending: Boolean, expired: Boolean): UsbHandoffAction =
        when {
            attached == true -> UsbHandoffAction.USB
            permissionPending -> UsbHandoffAction.WAIT
            expired -> UsbHandoffAction.WIRELESS
            else -> UsbHandoffAction.WAIT
        }

    fun transportAction(
        usb: Boolean,
        wireless: Boolean,
        stopped: Boolean,
        type: Int,
        attached: () -> Boolean,
    ): TransportAction = when {
        usb && (type != 2 || stopped || !attached()) -> TransportAction.USB
        stopped && !wireless && !attached() -> TransportAction.RESUME
        else -> TransportAction.NONE
    }
}
