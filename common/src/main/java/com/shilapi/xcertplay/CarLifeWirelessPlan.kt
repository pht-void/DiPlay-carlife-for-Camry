package com.shilapi.xcertplay

internal class CarLifeWirelessPlan {
    private var waiting: LifeWireless? = null
    private var since = 0L
    private var hotspotWasOn: Boolean? = null

    fun reset() {
        waiting = null
        hotspotWasOn = null
    }

    fun next(now: Long, active: LifeWireless, hotspotOn: Boolean?, busy: Boolean,
        vehicleAp: Boolean = false): LifeWireless? {
        val changed = waiting != active
        if (changed || busy) {
            since = now
            waiting = active
        }
        val apChanged = !changed && hotspotWasOn != null && hotspotOn != null && hotspotOn != hotspotWasOn
        if (hotspotOn != null) hotspotWasOn = hotspotOn
        if (busy || changed) return null
        val timeout = when {
            active == LifeWireless.DIRECT -> 10_000L
            vehicleAp -> 60_000L
            else -> 14_000L
        }
        val newRoute = apChanged && (hotspotOn == true) == (active == LifeWireless.DIRECT)
        if (now - since < timeout && !newRoute) return null
        reset()
        return if (active == LifeWireless.DIRECT) LifeWireless.HOTSPOT else LifeWireless.DIRECT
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
