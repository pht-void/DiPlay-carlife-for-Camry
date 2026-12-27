package com.shilapi.xcertplay

internal class CarLifeWirelessPlan {
    private var waiting: LifeWireless? = null
    private var hotspotWasOn: Boolean? = null
    private var knownNetwork = false

    fun reset() {
        waiting = null
        hotspotWasOn = null
        knownNetwork = false
    }

    fun next(active: LifeWireless, hotspotOn: Boolean?, onKnownNetwork: Boolean, busy: Boolean): LifeWireless? {
        val changed = waiting != active
        val apStarted = hotspotWasOn == false && hotspotOn == true
        val apStopped = hotspotWasOn == true && hotspotOn == false
        val joined = !knownNetwork && onKnownNetwork
        val left = knownNetwork && !onKnownNetwork
        waiting = active
        if (changed || hotspotOn != null) hotspotWasOn = hotspotOn
        knownNetwork = onKnownNetwork
        if (busy || changed) return null
        return when {
            active == LifeWireless.DIRECT && (apStarted || joined) -> LifeWireless.HOTSPOT
            active == LifeWireless.HOTSPOT && !onKnownNetwork && (apStopped || left && hotspotOn == false) -> LifeWireless.DIRECT
            else -> null
        }
    }

    companion object {
        fun first(choice: LifeWireless, last: LifeWireless?, hotspotOn: Boolean, directAvailable: Boolean) = when {
            choice != LifeWireless.SMART -> choice
            hotspotOn || !directAvailable -> LifeWireless.HOTSPOT
            last == LifeWireless.HOTSPOT -> LifeWireless.HOTSPOT
            else -> LifeWireless.DIRECT
        }
    }
}
