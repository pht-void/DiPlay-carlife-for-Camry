package com.tencent.mm

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

private fun launchDiPlay(context: Context): Boolean = runCatching {
    val intent = context.packageManager.getLaunchIntentForPackage("com.gtmc.app.fengyunyx.b819")
        ?: error("DiPlay unavailable")
    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    Log.i("DiPlayBootHelper", "DiPlay launch requested")
}.onFailure { Log.w("DiPlayBootHelper", "Launch failed", it) }.isSuccess

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchDiPlay(this)
        finish()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val fallback = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> false
            Intent.ACTION_USER_PRESENT, WifiManager.WIFI_STATE_CHANGED_ACTION,
            WifiManager.NETWORK_STATE_CHANGED_ACTION -> true
            else -> return
        }
        if (fallback && SystemClock.elapsedRealtime() > 120_000L) return
        val boot = Settings.Global.getInt(context.contentResolver, "boot_count", -1)
        val prefs = context.getSharedPreferences("startup", Context.MODE_PRIVATE)
        if (boot < 0 && fallback) return
        if (boot >= 0 && prefs.getInt("started_boot", -1) == boot) return
        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())
        fun attempt(remaining: Int) {
            if (boot >= 0 && prefs.getInt("started_boot", -1) == boot) {
                pending.finish()
            } else if (launchDiPlay(context.applicationContext)) {
                prefs.edit().putInt("started_boot", boot).apply()
                pending.finish()
            } else if (remaining == 0) {
                pending.finish()
            } else {
                handler.postDelayed({ attempt(remaining - 1) }, 2000)
            }
        }
        if (fallback) handler.postDelayed({ attempt(2) }, 3500) else attempt(2)
    }
}
