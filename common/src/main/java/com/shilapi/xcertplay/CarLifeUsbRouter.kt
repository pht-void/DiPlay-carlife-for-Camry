package com.shilapi.xcertplay

import android.app.Activity
import androidx.annotation.Keep
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.IntentCompat
import com.shilapi.xcertplay.pioneer.PioneerUsbLaunchPolicy
import com.shilapi.xcertplay.pioneer.PioneerUsbPermissionHelper
import java.util.Locale

@Keep
class CarLifeUsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (ProjectionMode.read(this) != ProjectionMode.CARLIFE) return
            if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
            val attached = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
            val manager = getSystemService(UsbManager::class.java) ?: return
            val device = manager.deviceList[attached.deviceName] ?: return
            if (device.vendorId != attached.vendorId || device.productId != attached.productId ||
                !CarLifeUsbMatcher.hasSystemHandler(device.vendorId, device.productId) ||
                !manager.hasPermission(device) || !CarLifeLauncher.isAvailable(this) ||
                CarLifeUsbMatcher.classify(device) != CarLifeUsbMatcher.Result.CARLIFE) return
            CarLifeUsbRouter.openAndroid(applicationContext, device)
        } finally {
            finish()
        }
    }
}

/** Selects CarLife only for a data-capable Android phone; Apple and non-phone USB devices stay with DiPlay. */
class CarLifeUsbRouter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
            val app = context.applicationContext
            val mode = ProjectionMode.read(app)
            if (mode == ProjectionMode.CARLIFE) {
                CarLifeUsbHandoff.detach(device)
            } else if (mode == ProjectionMode.CARPLAY &&
                CarLifeUsbMatcher.classify(device) == CarLifeUsbMatcher.Result.APPLE) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (ProjectionMode.read(app) == mode && !appleAttached(app)) CarPlayBackgroundSession.usbRemoved()
                }, 1800L)
            }
            return
        }
        if (ProjectionMode.read(context) != ProjectionMode.CARLIFE) return
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val attached = IntentCompat.getParcelableExtra(
            intent,
            UsbManager.EXTRA_DEVICE,
            UsbDevice::class.java,
        ) ?: return
        val app = context.applicationContext
        if (CarLifeUsbMatcher.hasSystemHandler(attached.vendorId, attached.productId) &&
            !PioneerUsbLaunchPolicy.carLifeBroadcastMode(app)) return
        if (!CarLifeLauncher.isAvailable(app)) return
        val pending = goAsync()
        val manager = app.getSystemService(UsbManager::class.java) ?: run {
            pending.finish()
            return
        }
        var checks = 0
        fun check() {
            val live = runCatching { manager.deviceList[attached.deviceName] }.getOrNull()
            if (live == null && checks++ < 2) {
                Handler(Looper.getMainLooper()).postDelayed(::check, 300)
                return
            }
            val matches = live != null &&
                live.vendorId == attached.vendorId &&
                live.productId == attached.productId
            if (!matches) {
                Log.i(TAG, "USB device left before classification")
                pending.finish()
                return
            }
            when (CarLifeUsbMatcher.classify(live)) {
                CarLifeUsbMatcher.Result.CARLIFE -> {
                    openAndroid(app, live)
                    pending.finish()
                }
                CarLifeUsbMatcher.Result.RETRY -> {
                    if (checks < 2) {
                        checks++
                        Handler(Looper.getMainLooper()).postDelayed(::check, 300)
                    } else {
                        pending.finish()
                    }
                }
                else -> pending.finish()
            }
        }
        check()
    }

    internal companion object {
        private const val TAG = "CarLifeUsbRouter"
        private fun phones(context: Context) = runCatching {
            context.getSystemService(UsbManager::class.java)?.deviceList?.values?.toList()
        }.getOrNull()

        fun appleAttached(context: Context) = phones(context)?.any {
            CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.APPLE
        } == true

        fun canRetry(context: Context): Boolean =
            ProjectionMode.read(context) == ProjectionMode.CARLIFE && CarLifeUsbHandoff.paused() &&
                phones(context)?.any { CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.CARLIFE } == true

        fun retry(context: Context): Boolean =
            startupRoute(context, manual = true) == CarLifeUsbMatcher.Result.CARLIFE

        fun startupRoute(context: Context, manual: Boolean = false): CarLifeUsbMatcher.Result {
            val mode = ProjectionMode.read(context)
            val devices = phones(context).orEmpty().sortedBy { it.deviceName }
            for (device in devices) {
                val deviceType = CarLifeUsbMatcher.classify(device)
                if (!mode.accepts(deviceType)) continue
                if (mode == ProjectionMode.CARLIFE && !openAndroid(context, device, manual)) continue
                return deviceType
            }
            return CarLifeUsbMatcher.Result.IGNORE
        }

        fun openAndroid(context: Context, device: UsbDevice, manual: Boolean = false): Boolean =
            CarLifeUsbHandoff.attach(context, device, manual)
    }
}

internal object CarLifeUsbMatcher {
    enum class Result { CARLIFE, APPLE, IGNORE, RETRY }

    fun isAccessory(vendor: Int, product: Int): Boolean = vendor == 0x18d1 &&
        (product in 0x2d00..0x2d01 || product in 0x2d04..0x2d05)

    fun hasSystemHandler(vendor: Int, product: Int): Boolean =
        PioneerUsbPermissionHelper.hasCarLifeFilter(vendor, product) &&
            !isAccessory(vendor, product)

    private val knownAndroidVendors = setOf(
        0x2717, 0x12d1, 0x22d9, 0x2d95, 0x04e8, 0x18d1, 0x2a70, 0x0bb4, 0x0fce,
        0x2a45, 0x17ef, 0x19d2, 0x22b8, 0x1004,
    )
    private val androidWords = listOf(
        "xiaomi", "redmi", "poco", "huawei", "honor", "oppo", "vivo", "iqoo", "oneplus",
        "realme", "meizu", "samsung", "galaxy", "pixel", "android", "motorola", "zte", "nubia",
        "lenovo", "小米", "华为", "荣耀", "魅族",
    )
    private val nonPhoneClasses = setOf(1, 3, 7, 8, 9, 11, 14)

    fun isClearlyAndroid(device: UsbDevice): Boolean {
        if (device.vendorId == 0x05ac) return false
        if (device.vendorId == 0x1a86 && device.productId == 0x5512) return false
        if (device.vendorId == 0x18d1 && device.productId in 0x2d00..0x2d05) return true
        return device.vendorId in knownAndroidVendors || isBranded(device)
    }

    fun classify(device: UsbDevice): Result {
        if (device.vendorId == 0x05ac) {
            return if (device.productId in 0x1200..0x12ff || device.productName?.contains("iPhone", true) == true)
                Result.APPLE else Result.IGNORE
        }
        if (device.vendorId == 0x1a86 && device.productId == 0x5512) return Result.IGNORE
        val accessory = isAccessory(device.vendorId, device.productId)
        if (device.vendorId == 0x18d1 && device.productId in 0x2d02..0x2d03) return Result.IGNORE
        if (device.interfaceCount == 0) return Result.RETRY

        var blocked = device.deviceClass in nonPhoneClasses
        var bulk = false
        var adb = false
        for (index in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(index)
            blocked = blocked || (usbInterface.interfaceClass in nonPhoneClasses &&
                !(accessory && usbInterface.interfaceClass == UsbConstants.USB_CLASS_AUDIO))
            var hasIn = false
            var hasOut = false
            for (endpointIndex in 0 until usbInterface.endpointCount) {
                val endpoint = usbInterface.getEndpoint(endpointIndex)
                if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (endpoint.direction == UsbConstants.USB_DIR_IN) hasIn = true
                    else hasOut = true
                }
            }
            if (accessory) {
                // The packaged SDK opens interface 0 and uses endpoint 0 for reads, 1 for writes.
                if (index == 0 && usbInterface.interfaceClass == 255 &&
                    usbInterface.interfaceSubclass == 255 && hasIn && hasOut) {
                    val input = usbInterface.getEndpoint(0)
                    val output = usbInterface.getEndpoint(1)
                    bulk = input.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        input.direction == UsbConstants.USB_DIR_IN &&
                        output.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        output.direction == UsbConstants.USB_DIR_OUT
                }
                continue
            }
            bulk = bulk || (hasIn && hasOut && (usbInterface.interfaceClass == 6 ||
                usbInterface.name?.contains("MTP", ignoreCase = true) == true))
            adb = adb || (usbInterface.interfaceClass == 255 &&
                usbInterface.interfaceSubclass == 66 && usbInterface.interfaceProtocol == 1 &&
                hasIn && hasOut)
        }
        if (blocked) return Result.IGNORE
        val known = device.vendorId in knownAndroidVendors
        return if (adb || (bulk && (known || isBranded(device)))) Result.CARLIFE else Result.IGNORE
    }

    private fun isBranded(device: UsbDevice): Boolean {
        val names = "${device.manufacturerName.orEmpty()} ${device.productName.orEmpty()}".lowercase(Locale.ROOT)
        return androidWords.any(names::contains)
    }
}
