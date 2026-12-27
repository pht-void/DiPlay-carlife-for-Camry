package com.shilapi.xcertplay

internal object CarLifeStartup {
    enum class DirectAction { WAIT, REFRESH, INVITE }

    fun directAction(elapsed: Long, matched: Boolean, refreshed: Boolean): DirectAction = when {
        matched && elapsed >= 22_500L -> DirectAction.INVITE
        !matched && !refreshed && elapsed >= 15_000L -> DirectAction.REFRESH
        else -> DirectAction.WAIT
    }

    fun needsForeground(transport: CarLifeTransport?, focused: Boolean, connected: Boolean) =
        transport == CarLifeTransport.WIFI_HOTSPOT && !focused && connected

    enum class TransportAction { NONE, USB, RESUME }

    fun transportAction(
        usb: Boolean,
        wireless: Boolean,
        stopped: Boolean,
        type: Int,
        attached: () -> Boolean,
    ): TransportAction = when {
        usb && (type != 2 || stopped) -> TransportAction.USB
        stopped && !wireless && !attached() -> TransportAction.RESUME
        else -> TransportAction.NONE
    }
}
