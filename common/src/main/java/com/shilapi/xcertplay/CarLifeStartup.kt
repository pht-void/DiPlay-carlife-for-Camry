package com.shilapi.xcertplay

internal object CarLifeStartup {
    fun refreshDelay(known: Boolean) = if (known) 1_000L else 15_000L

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
        usb && type != 2 -> TransportAction.USB
        stopped && !wireless && !attached() -> TransportAction.RESUME
        else -> TransportAction.NONE
    }
}
