package com.shilapi.xcertplay.hud

import android.content.Context

object CarLifeHudOutput {
    fun start(context: Context) = PioneerNavigationBridge.start(context, carLife = true)
    fun stop() = PioneerNavigationBridge.end(carLife = true)

    fun update(icon: Int?, road: String, distance: Int?) {
        PioneerNavigationBridge.onCarLife(maneuver(icon, road, distance))
    }

    private fun maneuver(icon: Int?, road: String, distance: Int?): BydAppleManeuver? {
        val type = when (icon) {
            2 -> 1
            3 -> 2
            4 -> 13
            5 -> 14
            6 -> 47
            7 -> 48
            8, 19 -> 4
            9 -> 3
            11, 17 -> 6
            12, 18 -> 7
            15 -> 10
            else -> null
        }
        return if (type != null && distance != null && distance in 0..1_000_000) {
            BydAppleManeuver(distance, type, if (icon == 19) 1 else 0, road.take(128))
        } else null
    }
}
