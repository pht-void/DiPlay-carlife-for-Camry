package com.shilapi.xcertplay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.shilapi.xcertplay.pioneer.PioneerUsbLaunchPolicy
import com.shilapi.xcertplay.pioneer.PioneerUsbPermissionHelper
import com.shilapi.xcertplay.pioneer.PioneerUsbPermissionProbe
import java.util.UUID
import java.util.concurrent.Executor

/** A fresh broadcast address for each request, including retries on the same node. */
internal class CarLifeUsbPermission(
    private val app: Context,
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val result: (Result) -> Unit,
) : BroadcastReceiver() {
    enum class Result { GRANTED, DENIED, FAILED }

    private val action = "${app.packageName}.CARLIFE_USB.${UUID.randomUUID()}"
    private var pending: PendingIntent? = null
    private var registered = false
    @Volatile private var cancelled = false

    fun start(worker: Executor) {
        if (!PioneerUsbLaunchPolicy.carLifeBroadcastMode(app) ||
            !PioneerUsbPermissionHelper.isCarLifePhone(device)) return request()
        worker.execute {
            fun active() = !cancelled && !PioneerUsbPermissionProbe.holdsRequests(app)
            if (active()) runCatching { PioneerUsbPermissionProbe.grantForCarLife(app, device, ::active) }
            Handler(Looper.getMainLooper()).post {
                if (!cancelled && active()) request()
            }
        }
    }

    private fun request() {
        runCatching {
            val current = manager.live(device) ?: return result(Result.FAILED)
            if (manager.hasPermission(current)) return result(Result.GRANTED)
            ContextCompat.registerReceiver(app, this, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val callback = PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName),
                PendingIntent.FLAG_ONE_SHOT or mutable)
            pending = callback
            manager.requestPermission(current, callback)
        }.onFailure { result(Result.FAILED) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (cancelled || intent.action != action) return
        val response = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        if (response == null || !device.sameNode(response)) return
        val current = manager.live(device) ?: return result(Result.FAILED)
        result(when {
            !intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) -> Result.DENIED
            runCatching { manager.hasPermission(current) }.getOrDefault(false) -> Result.GRANTED
            else -> Result.FAILED
        })
    }

    fun cancel() {
        cancelled = true
        pending?.cancel()
        if (registered) app.unregisterReceiver(this)
        registered = false
    }
}

internal fun UsbDevice.sameNode(other: UsbDevice) =
    deviceName == other.deviceName && deviceId == other.deviceId && vendorId == other.vendorId &&
        productId == other.productId

internal fun UsbManager.live(device: UsbDevice): UsbDevice? = runCatching {
    deviceList[device.deviceName]?.takeIf {
        device.sameNode(it) && CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.CARLIFE
    }
}.getOrNull()

internal fun UsbDevice.isCarLifeAccessory() = CarLifeUsbMatcher.isAccessory(vendorId, productId)
