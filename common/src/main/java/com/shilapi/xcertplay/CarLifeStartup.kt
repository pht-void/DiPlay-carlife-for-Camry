package com.shilapi.xcertplay

internal object CarLifeStartup {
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
