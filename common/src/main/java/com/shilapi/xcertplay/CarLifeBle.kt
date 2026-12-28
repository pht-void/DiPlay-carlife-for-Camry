package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import java.util.UUID

@Keep
@SuppressLint("MissingPermission")
internal object CarLifeBle {
    private const val TAG = "CarLifeBle"
    private const val ENABLED = "CONNECT_OPEN_BLE"
    private val main = Handler(Looper.getMainLooper())
    private val window = CarLifeBleWindow()
    private lateinit var app: Context
    private var active: AdvertiseCallback? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private val tick = Runnable { update() }
    private val preferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ENABLED) refresh()
    }
    private val bluetooth = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF) != BluetoothAdapter.STATE_ON) stop()
        }
    }

    fun install(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        app.getSharedPreferences("CarLifePrefs", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(preferences)
        ContextCompat.registerReceiver(app, bluetooth, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED)
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) action() else main.post { action() }
    }

    fun begin(manual: Boolean = true) = onMain {
        if (manual) release()
        window.begin(SystemClock.elapsedRealtime(), manual)
        update()
    }

    fun stop() = onMain {
        window.stop()
        main.removeCallbacks(tick)
        release()
    }

    @JvmStatic fun refresh() = onMain { update() }

    private fun eligible(): Boolean = ::app.isInitialized &&
        app.getSharedPreferences("CarLifePrefs", Context.MODE_PRIVATE).getBoolean(ENABLED, false) &&
        CarLifeSession.usbTicket() != null && !CarLifeSession.connected() &&
        CarLifeSession.waitingWireless() == LifeWireless.DIRECT && CarLifeLauncher.directRecoveryAllowed() &&
        (Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_ADVERTISE) ==
            PackageManager.PERMISSION_GRANTED)

    private fun update() {
        main.removeCallbacks(tick)
        val now = SystemClock.elapsedRealtime()
        if (!window.pending(now)) {
            release()
            return
        }
        val allowed = runCatching { eligible() && !CarLifeDirect.negotiating() }.getOrDefault(false)
        if (!allowed || !window.broadcasting(now)) release()
        if (allowed && active == null) {
            if (window.take(now)) advertise()
        }
        main.postDelayed(tick, 500L)
    }

    private fun advertise() {
        runCatching {
            val manager = app.getSystemService(BluetoothManager::class.java) ?: return
            val adapter = manager.adapter?.takeIf { it.isEnabled } ?: return
            val service = adapter.bluetoothLeAdvertiser ?: return
            val callback = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = onMain {
                    if (active !== this) {
                        runCatching { service.stopAdvertising(this) }
                    } else {
                        Log.i(TAG, "BLE assist started")
                    }
                }

                override fun onStartFailure(errorCode: Int) = onMain {
                    if (active === this) {
                        release()
                        Log.w(TAG, "BLE assist failed code=$errorCode")
                    }
                }
            }
            active = callback
            advertiser = service
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .setTimeout(15_000)
                .build()
            val data = AdvertiseData.Builder().setIncludeTxPowerLevel(true)
                .addServiceUuid(ParcelUuid(UUID.fromString("c62857aa-6ca1-4ac4-8842-3ca71aef6765"))).build()
            service.startAdvertising(settings, data, callback)
            Log.i(TAG, "BLE assist requested")
        }.onFailure {
            release()
            Log.w(TAG, "BLE assist unavailable", it)
        }
    }

    private fun release() {
        val callback = active ?: return
        val service = advertiser
        active = null
        advertiser = null
        runCatching { service?.stopAdvertising(callback) }
            .onFailure { Log.w(TAG, "BLE assist stop failed", it) }
        Log.i(TAG, "BLE assist stopped")
    }
}

