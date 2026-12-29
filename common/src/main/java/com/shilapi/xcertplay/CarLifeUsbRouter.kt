package com.shilapi.xcertplay

import android.app.Activity
import android.app.PendingIntent
import androidx.annotation.Keep
import com.shilapi.xcertplay.pioneer.PioneerUsbPermissionProbe
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.IntentCompat
import com.shilapi.xcertplay.pioneer.PioneerUsbLaunchPolicy
import com.shilapi.xcertplay.pioneer.PioneerUsbPermissionHelper
import java.lang.ref.WeakReference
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
            Log.i("CarLifeUsbRouter", "System USB grant ${device.deviceName}")
            val waiting = pendingScanner
            if (waiting?.first == device.deviceName) {
                pendingScanner = null
                waiting.second.get()?.onReceive(applicationContext,
                    Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
            }
            CarLifeUsbRouter.openAndroid(applicationContext, device)
        } finally {
            finish()
        }
    }

    companion object {
        private var pendingScanner: Pair<String, WeakReference<BroadcastReceiver>>? = null
        private val worker = Executors.newSingleThreadExecutor()
        @Volatile private var accessoryRequest: Pair<String, AtomicBoolean>? = null
        private val requests = UsbRequestGate()

        internal fun waitingForPermission(): Boolean = requests.waiting(SystemClock.elapsedRealtime())

        @JvmStatic
        fun livePhone(manager: UsbManager, device: UsbDevice): UsbDevice? =
            manager.deviceList[device.deviceName]?.takeIf {
                it.deviceId == device.deviceId && it.vendorId == device.vendorId &&
                    it.productId == device.productId && CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.CARLIFE
            }

        @JvmStatic
        fun acceptResult(manager: UsbManager, intent: Intent): Boolean {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return false
            val current = livePhone(manager, device)
            return requests.finish(device.deviceName) && current != null && CarLifeSession.usbTicket() != null &&
                (!intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || manager.hasPermission(current))
        }

        internal fun scannerOwns(device: UsbDevice): Boolean {
            val request = accessoryRequest ?: return false
            return CarLifeUsbMatcher.scannerOwnsAccessory(device.vendorId, device.productId,
                device.deviceName == request.first, request.second.get())
        }

        @JvmStatic
        fun requestUsb(context: Context, device: UsbDevice, callback: PendingIntent, stopped: AtomicBoolean) {
            val manager = context.getSystemService(UsbManager::class.java) ?: return
            val ticket = CarLifeSession.usbTicket() ?: return
            if (stopped.get() || livePhone(manager, device) == null) return
            if (!requests.begin(device.deviceName, stopped, SystemClock.elapsedRealtime())) return
            fun request(current: UsbDevice) {
                runCatching { manager.requestPermission(current, callback) }.onFailure {
                    requests.finish(device.deviceName)
                    Log.w("CarLifeUsbRouter", "USB permission request failed", it)
                }
            }
            if (CarLifeUsbMatcher.isAccessory(device.vendorId, device.productId)) {
                accessoryRequest = device.deviceName to stopped
                Log.i("CarLifeUsbRouter", "Scanner requesting accessory permission "+device.deviceName)
            }
            if (!PioneerUsbLaunchPolicy.carLifeBroadcastMode(context) ||
                !PioneerUsbPermissionHelper.isCarLifePhone(device)) {
                request(device)
                return
            }
            fun active() = !stopped.get() && CarLifeSession.usbTicket() == ticket &&
                !PioneerUsbPermissionProbe.holdsRequests(context)
            worker.execute {
                if (!active() || livePhone(manager, device) == null) {
                    requests.finish(device.deviceName)
                    return@execute
                }
                if (!manager.hasPermission(device)) {
                    runCatching { PioneerUsbPermissionProbe.grantForCarLife(context, device, ::active) }
                        .onFailure { Log.w("CarLifeUsbRouter", "USB grant: " + it.javaClass.simpleName) }
                }
                val current = livePhone(manager, device)
                if (!active() || current == null) {
                    requests.finish(device.deviceName)
                    return@execute
                }
                Log.i("CarLifeUsbRouter", "Pioneer USB permission=" + manager.hasPermission(current))
                request(current)
            }
        }

        @JvmStatic
        fun waitForSystemGrant(scanner: BroadcastReceiver, device: UsbDevice, context: Context): Boolean {
            if (PioneerUsbLaunchPolicy.carLifeBroadcastMode(context)) return false
            if (!CarLifeUsbMatcher.hasSystemHandler(device.vendorId, device.productId)) return false
            pendingScanner = device.deviceName to WeakReference(scanner)
            return true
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
            val ticket = CarLifeSession.usbTicket()
            val detached = CarLifeUsbMatcher.classify(device)
            Handler(Looper.getMainLooper()).postDelayed({
                if (mode != ProjectionMode.read(app)) return@postDelayed
                if (mode == ProjectionMode.CARLIFE && detached == CarLifeUsbMatcher.Result.CARLIFE &&
                    ticket != null && ticket == CarLifeSession.usbTicket() && carLifeUsbAttached(app) == false) {
                    lastNode = null
                    CarLifeLauncher.recoverRemovedUsb()
                } else if (mode == ProjectionMode.CARPLAY && detached == CarLifeUsbMatcher.Result.APPLE &&
                    !appleAttached(app)) CarLifeProcess.appleDisconnected(app)
            }, 1800L)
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
        Handler(Looper.getMainLooper()).postDelayed(::check, 600)
    }

    internal companion object {
        private const val TAG = "CarLifeUsbRouter"
        private var lastLaunch = -5000L
        private var lastNode: String? = null

        private fun phones(context: Context) = runCatching {
            context.getSystemService(UsbManager::class.java)?.deviceList?.values?.toList()
        }.getOrNull()

        fun appleAttached(context: Context) = phones(context)?.any {
            CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.APPLE
        } == true

        fun carLifeUsbAttached(context: Context) = phones(context)?.any {
            CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.CARLIFE
        }

        fun startupRoute(context: Context): CarLifeUsbMatcher.Result {
            val mode = ProjectionMode.read(context)
            val devices = runCatching { context.getSystemService(UsbManager::class.java)?.deviceList }
                .getOrNull().orEmpty().values.sortedBy { it.deviceName }
            for (device in devices) {
                val deviceType = CarLifeUsbMatcher.classify(device)
                if (!mode.accepts(deviceType)) continue
                if (mode == ProjectionMode.CARLIFE) openAndroid(context, device)
                return deviceType
            }
            return CarLifeUsbMatcher.Result.IGNORE
        }

        fun openAndroid(context: Context, device: UsbDevice) {
            if (ProjectionMode.read(context) != ProjectionMode.CARLIFE) return
            CarLifeBle.stop()
            if (CarLifeUsbAttachActivity.scannerOwns(device)) {
                Log.i(TAG, "Scanner owns accessory, skipping duplicate launch "+device.deviceName)
                return
            }
            if (CarPlayBackgroundSession.hasProjection() || !Disclaimer.acceptedForCurrentVersion(context)) return
            val now = SystemClock.elapsedRealtime()
            if (lastNode == device.deviceName && now - lastLaunch < 5000 &&
                CarLifeSession.currentTransport() == CarLifeTransport.USB) return
            lastNode = device.deviceName
            lastLaunch = now
            val identity = "${device.vendorId.toString(16)}:${device.productId.toString(16)}"
            Log.i(TAG, "USB CarLife $identity")
            CarLifeExternalBridge.publishConnection(
                CarLifeConnectionEvent(
                    transport = CarLifeTransport.USB,
                    phase = CarLifeConnectionPhase.DETECTED,
                    peerName = device.productName ?: device.deviceName,
                    detail = identity,
                ),
            )
            CarLifeLauncher.open(context, usb = true)
        }
    }
}

internal class UsbRequestGate {
    private data class Request(val stopped: AtomicBoolean, val started: Long)
    private val pending = mutableMapOf<String, Request>()

    @Synchronized fun waiting(now: Long): Boolean {
        pending.entries.removeAll { it.value.stopped.get() || now - it.value.started >= 30_000L }
        return pending.isNotEmpty()
    }

    @Synchronized fun begin(node: String, stopped: AtomicBoolean, now: Long): Boolean {
        waiting(now)
        if (stopped.get() || node in pending) return false
        pending[node] = Request(stopped, now)
        return true
    }

    @Synchronized fun finish(node: String): Boolean = pending.remove(node)?.stopped?.get() == false
}

internal object CarLifeUsbMatcher {
    enum class Result { CARLIFE, APPLE, IGNORE, RETRY }

    fun isAccessory(vendor: Int, product: Int): Boolean = vendor == 0x18d1 &&
        (product in 0x2d00..0x2d01 || product in 0x2d04..0x2d05)

    fun scannerOwnsAccessory(vendor: Int, product: Int, sameNode: Boolean, stopped: Boolean): Boolean =
        sameNode && !stopped && isAccessory(vendor, product)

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
            bulk = bulk || (hasIn && hasOut && (usbInterface.interfaceClass == 6 ||
                (accessory && usbInterface.interfaceClass == 255 && usbInterface.interfaceSubclass == 255) ||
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
