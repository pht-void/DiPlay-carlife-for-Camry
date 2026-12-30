package com.shilapi.xcertplay

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log

internal object CarLifeTiming {
    private var started = 0L
    private var route: CarLifeTransport? = null
    private var phone: String? = null
    private var recentPhone: String? = null
    private var recentUntil = 0L
    var progress = 0L
        private set

    fun detected(address: String) {
        ProjectionDiagnostics.record("CarLife", "stage=bluetooth_detected")
        recentPhone = address
        recentUntil = SystemClock.elapsedRealtime() + 90_000L
    }

    private fun recent() = recentPhone?.takeIf { SystemClock.elapsedRealtime() < recentUntil }

    private fun history(context: Context) = context.getSharedPreferences("carlife_routes", Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    private fun network(context: Context): String? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.networkId
            ?.takeIf { it >= 0 }?.let { "wifi_$it" }
    }.getOrNull()

    fun previous(context: Context, address: String? = null): LifeWireless? {
        val key = address ?: recent() ?: network(context)
        val value = key?.let { history(context).getString(it, null) }
        return LifeWireless.entries.firstOrNull { it.name == value }
            ?: ProjectionMode.lastWireless(context)
    }

    fun begin(transport: CarLifeTransport, address: String? = null) {
        started = SystemClock.elapsedRealtime()
        route = transport
        phone = address
        mark("start")
    }

    fun handshake(address: String) {
        if (route != CarLifeTransport.WIFI_DIRECT) return
        phone = address
        mark("bluetooth")
    }

    fun mark(stage: String) {
        val active = route ?: return
        if (stage in setOf("bluetooth", "p2p_group", "phone_datagram", "attached")) progress++
        val event = "route=$active stage=$stage elapsedMs=" + (SystemClock.elapsedRealtime() - started)
        ProjectionDiagnostics.record("CarLife", event)
        Log.i("CarLifeTiming", event)
    }

    fun finish(context: Context, transport: CarLifeTransport) {
        val duration = SystemClock.elapsedRealtime() - started
        val matched = transport == route
        if (matched) {
            mark("established")
        } else {
            ProjectionDiagnostics.record("CarLife", "route=$transport stage=established source=sdk")
            Log.i("CarLifeTiming", "SDK selected $transport")
        }
        route = null
        if (transport == CarLifeTransport.USB) return
        val direct = transport == CarLifeTransport.WIFI_DIRECT
        val mode = if (direct) LifeWireless.DIRECT else LifeWireless.HOTSPOT
        val key = phone?.takeIf { matched } ?: if (direct) null else network(context)
        if (key == null) return
        val prefs = history(context)
        val prefix = "$key.$mode"
        val count = prefs.getLong("$prefix.count", 0L)
        val edit = prefs.edit().putString(key, mode.name).putLong("$prefix.last", System.currentTimeMillis())
        if (matched) {
            val average = prefs.getLong("$prefix.mean", 0L)
            edit.putLong("$prefix.count", count + 1).putLong("$prefix.mean", average + (duration - average) / (count + 1))
        }
        edit.apply()
    }
}
