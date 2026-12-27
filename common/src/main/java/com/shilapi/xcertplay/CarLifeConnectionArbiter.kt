package com.shilapi.xcertplay

internal class CarLifeConnectionArbiter {
    private var owner: CarLifeTransport? = null
    @Synchronized fun claim(transport: CarLifeTransport): Boolean {
        if (owner != null) return owner == transport
        owner = transport
        return true
    }
    @Synchronized fun canClaim(transport: CarLifeTransport): Boolean = owner == null || owner == transport
    @Synchronized fun acceptSdkRoute(transport: CarLifeTransport, locked: Boolean, confirmed: Boolean): Boolean {
        if (canClaim(transport)) return claim(transport)
        if (locked || !confirmed || owner?.isWireless() != true || !transport.isWireless()) return false
        owner = transport
        return true
    }
    @Synchronized fun canSwitchDetachedUsbTo(transport: CarLifeTransport, usbAttached: Boolean): Boolean =
        owner == CarLifeTransport.USB && !usbAttached && transport.isWireless()
    @Synchronized fun switchDetachedUsbTo(transport: CarLifeTransport, usbAttached: Boolean): Boolean {
        if (!canSwitchDetachedUsbTo(transport, usbAttached)) return false
        owner = transport
        return true
    }
    @Synchronized fun release(transport: CarLifeTransport? = null) {
        if (transport == null || owner == transport) owner = null
    }
    @Synchronized fun current(): CarLifeTransport? = owner

    private fun CarLifeTransport.isWireless() =
        this == CarLifeTransport.WIFI_DIRECT || this == CarLifeTransport.WIFI_HOTSPOT
}
