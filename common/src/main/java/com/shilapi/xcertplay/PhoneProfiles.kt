package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal object PhoneProfiles {
    enum class Hint { APPLE_SERVICE, APPLE_NAME, ANDROID_NAME, UNKNOWN }

    private val refreshing = AtomicBoolean()
    private val addressPattern = Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")
    private val androidNames = Regex("android|xiaomi|redmi|poco|galaxy|samsung|huawei|honor|oppo|vivo|oneplus|pixel|小米|华为|荣耀|一加", RegexOption.IGNORE_CASE)

    fun hint(name: String, appleService: Boolean): Hint = when {
        appleService -> Hint.APPLE_SERVICE
        name.contains("iphone", ignoreCase = true) -> Hint.APPLE_NAME
        androidNames.containsMatchIn(name) -> Hint.ANDROID_NAME
        else -> Hint.UNKNOWN
    }

    @Synchronized
    fun observe(context: Context, address: String, name: String?, appleService: Boolean): Hint {
        val key = address.uppercase(Locale.ROOT)
        if (!addressPattern.matches(key) || key == "02:00:00:00:00:00" || key == "00:00:00:00:00:00") return Hint.UNKNOWN
        val prefs = context.getSharedPreferences("bluetooth_phones", Context.MODE_PRIVATE)
        val displayName = name?.trim()?.takeIf { it.isNotEmpty() } ?: prefs.getString(key, null).orEmpty()
        val apple = appleService || prefs.getBoolean("iap2_$key", false)
        prefs.edit().putString(key, displayName).putBoolean("iap2_$key", apple).apply()
        return hint(displayName, apple)
    }

    fun pioneerPhones(context: Context): List<PioneerVehicleWireless.Phone> {
        val selected = DiPlayPreferences.phoneAddress(context)
        return PioneerVehicleWireless.phones().map { phone ->
            phone to observe(context, phone.address, phone.name, phone.appleSerial)
        }.sortedWith(compareByDescending<Pair<PioneerVehicleWireless.Phone, Hint>> {
            it.first.address.equals(selected, ignoreCase = true)
        }.thenByDescending { it.first.connected }.thenBy { it.second.ordinal }).map { it.first }
    }

    fun refreshPioneer(context: Context) {
        if (!PioneerVehicleWireless.supported() || !refreshing.compareAndSet(false, true)) return
        thread(name = "pioneer-phone-profiles", isDaemon = true) {
            try {
                runCatching { pioneerPhones(context) }
            } finally {
                refreshing.set(false)
            }
        }
    }
}
