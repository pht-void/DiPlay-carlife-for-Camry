package com.shilapi.xcertplay

import android.content.Context

internal enum class ProjectionMode {
    CHOOSE, CARPLAY, CARLIFE;

    fun accepts(device: CarLifeUsbMatcher.Result): Boolean = when (this) {
        CHOOSE -> false
        CARPLAY -> device == CarLifeUsbMatcher.Result.APPLE
        CARLIFE -> device == CarLifeUsbMatcher.Result.CARLIFE
    }

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("projection_mode", Context.MODE_PRIVATE)

        fun read(context: Context): ProjectionMode {
            if (CarLifeProcess.remote) return restore(CarLifeProcess.state(context, "protocol").getString("value"))
            if (!CarLifeLauncher.isAvailable(context)) return CARPLAY
            return restore(prefs(context).getString("protocol", null))
        }

        fun restore(saved: String?) = entries.firstOrNull { it.name == saved } ?: CHOOSE

        fun save(context: Context, mode: ProjectionMode) {
            prefs(context).edit().putString("protocol", mode.name).apply()
        }

        fun wireless(context: Context): LifeWireless {
            if (CarLifeProcess.remote) {
                val value = CarLifeProcess.state(context, "wireless").getString("value")
                return LifeWireless.entries.firstOrNull { it.name == value } ?: LifeWireless.DIRECT
            }
            val saved = prefs(context).getString("wireless", null)
            LifeWireless.entries.firstOrNull { it.name == saved }?.let { return it }
            val migrated = lastWireless(context) ?: LifeWireless.DIRECT
            saveWireless(context, migrated)
            return migrated
        }

        fun lastWireless(context: Context): LifeWireless? {
            val saved = if (CarLifeProcess.remote) CarLifeProcess.state(context, "last_wireless").getString("value")
                else prefs(context).getString("last_wireless", null)
            return LifeWireless.entries.firstOrNull { it.name == saved }
        }

        fun remember(context: Context, transport: CarLifeTransport) {
            if (CarLifeProcess.remote) {
                CarLifeProcess.state(context, "remember", transport.name)
                return
            }
            val mode = when (transport) {
                CarLifeTransport.WIFI_DIRECT -> LifeWireless.DIRECT
                CarLifeTransport.WIFI_HOTSPOT -> LifeWireless.HOTSPOT
                CarLifeTransport.USB -> return
            }
            prefs(context).edit().putString("last_wireless", mode.name).apply()
        }

        fun saveWireless(context: Context, mode: LifeWireless) {
            if (CarLifeProcess.remote) {
                CarLifeProcess.state(context, "saveWireless", mode.name)
                return
            }
            prefs(context).edit().putString("wireless", mode.name).apply()
        }
    }
}

internal enum class LifeWireless { DIRECT, HOTSPOT }
