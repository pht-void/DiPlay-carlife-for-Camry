package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless

internal object WirelessPhoneRouter {
    @Volatile var diagnostic = "idle"
        private set

    fun record(status: String) {
        diagnostic = status
        android.util.Log.i("WirelessPhoneRouter", status)
    }

    fun useDirect(p2p: Boolean, paired: Boolean) = p2p && paired

    @android.annotation.SuppressLint("MissingPermission")
    fun directAvailable(context: Context, phone: Candidate): Boolean {
        val p2p = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT) &&
            context.getSystemService(Context.WIFI_P2P_SERVICE) != null &&
            context.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled == true
        val paired = runCatching {
            context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.bondedDevices
                ?.any { it.address.equals(phone.address, ignoreCase = true) } == true
        }.getOrDefault(false)
        record("p2pReady=$p2p systemBond=$paired")
        return useDirect(p2p, paired)
    }
    enum class Route { CARPLAY, CARLIFE, WAIT }

    data class Candidate(val address: String, val name: String, val hint: PhoneProfiles.Hint)

    fun choose(connected: List<Candidate>, selected: String?): Route {
        val preferred = connected.singleOrNull { it.address.equals(selected, ignoreCase = true) }
        if (preferred != null && preferred.hint != PhoneProfiles.Hint.ANDROID_NAME) return Route.CARPLAY
        val phone = connected.singleOrNull() ?: return Route.WAIT
        return when (phone.hint) {
            PhoneProfiles.Hint.ANDROID_NAME -> Route.CARLIFE
            PhoneProfiles.Hint.APPLE_SERVICE -> if (selected == null) Route.CARPLAY else Route.WAIT
            else -> Route.WAIT
        }
    }

    fun shouldUseHotspot(pioneer: Boolean, route: Route, direct: Boolean): Boolean =
        pioneer && route == Route.CARLIFE && !direct

    fun connected(context: Context): List<Candidate> = PioneerVehicleWireless.awaitConnectedPhones(context)
        .map { candidate(context, it) }

    fun connectedNow(context: Context): List<Candidate> = PioneerVehicleWireless.phones()
        .filter { it.connected }
        .map { candidate(context, it) }

    private fun candidate(context: Context, phone: PioneerVehicleWireless.Phone) =
        Candidate(phone.address, phone.name,
            PhoneProfiles.observe(context, phone.address, phone.name, phone.appleSerial))
}
