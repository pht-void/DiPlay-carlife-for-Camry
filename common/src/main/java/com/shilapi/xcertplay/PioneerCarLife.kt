package com.shilapi.xcertplay

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.pioneer.PioneerUsbPolicy
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleHotspot
import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless
import java.util.concurrent.Executors

internal object PioneerCarLife {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val worker by lazy { Executors.newSingleThreadExecutor { Thread(it, "carlife-vehicle-ap") } }
    @Volatile private var current: Attempt? = null
    fun preparing() = current?.preparing == true
    fun managingHotspot() = current?.switching == true

    fun accepts(address: String): Boolean = current?.let {
        !it.switching && it.phone.equals(address, true)
    } ?: true

    fun begin(app: Context, phone: String, sdk: Any, direct: Boolean, automatic: Boolean = true) {
        stop()
        if (!PioneerUsbPolicy.matchesModel() || !PioneerVehicleWireless.supported() ||
            !CarLifeDirect.validAddress(phone) || CarLifeSession.usbTicket() == null) return
        val attempt = Attempt(app, phone, sdk, automatic, preparing = !direct)
        current = attempt
        if (!direct) attempt.arm(0L)
    }

    fun afterRelease(complete: () -> Unit) {
        worker.execute { main.post { complete() } }
    }

    fun stop() {
        val attempt = current ?: return
        current = null
        main.removeCallbacks(attempt)
        attempt.stopHotspotTransport()
        worker.execute { attempt.release() }
    }

    fun connected(transport: CarLifeTransport) {
        val attempt = current ?: return
        main.removeCallbacks(attempt)
        attempt.preparing = false
        if (transport == CarLifeTransport.USB ||
            (transport == CarLifeTransport.WIFI_DIRECT && attempt.switching)) stop()
    }

    fun detached(transport: CarLifeTransport) {
        if (transport == CarLifeTransport.WIFI_HOTSPOT && CarLifeSession.usbTicket() != null) {
            current?.takeIf { it.switching }?.arm(90_000L)
        }
    }

    private class Attempt(val app: Context, val phone: String, val sdk: Any,
        private val automatic: Boolean, var preparing: Boolean) : Runnable {
        @Volatile var switching = false
        @Volatile private var ownedHotspot = false
        @Volatile private var ticket: Long? = null
        private var initialMode = 0
        private var hotspot: PioneerVehicleHotspot? = null

        fun arm(delay: Long) {
            ticket = CarLifeSession.usbTicket()
            initialMode = mode()
            main.removeCallbacks(this)
            main.postDelayed(this, delay)
            WirelessPhoneRouter.record("hotspotPending=$switching timeoutMs=$delay")
        }

        fun release() {
            runCatching { hotspot?.close() }.onFailure {
                WirelessPhoneRouter.record("AP release failed " + it.javaClass.simpleName)
            }
            hotspot = null
        }

        fun stopHotspotTransport() {
            if (!ownedHotspot) return
            ownedHotspot = false
            runCatching {
                if (!canStopHotspot(mode(), sdk.javaClass.getMethod("getConnectionType").invoke(sdk) as Int,
                        sdk.javaClass.getMethod("isConnected").invoke(sdk) as Boolean)) {
                    WirelessPhoneRouter.record("Skip AP cleanup: transport changed or connected")
                    return
                }
                sdk.javaClass.getMethod("stopConnect").invoke(sdk)
            }.onFailure {
                WirelessPhoneRouter.record("SDK hotspot cleanup failed " + failureDetail(it))
            }
        }

        private fun cancelled(expected: Long) = current !== this || expected != ticket ||
            expected != CarLifeSession.usbTicket()

        private fun mode() = runCatching {
            sdk.javaClass.getMethod("getFeature", String::class.java, Int::class.javaPrimitiveType)
                .invoke(sdk, "CONNECT_TYPE", 0) as Int
        }.getOrDefault(-1)

        private fun idle(): Boolean = !CarPlayBackgroundSession.hasSession() && runCatching {
            automaticRouteEnabled(automatic, DiPlayPreferences.autoConnect(app),
                ProjectionMode.read(app) == ProjectionMode.CARLIFE) &&
                canSwitch(initialMode, mode(), ticket, CarLifeSession.usbTicket()) &&
                AirPlayPersistence.loadWirelessHotspotMode(app) == WirelessHotspotMode.PIONEER_VEHICLE &&
                PioneerVehicleWireless.supported() &&
                sdk.javaClass.getMethod("isAttached").invoke(sdk) == false &&
                sdk.javaClass.getMethod("isConnected").invoke(sdk) == false &&
                app.getSystemService(UsbManager::class.java)?.deviceList?.values?.none {
                    CarLifeUsbMatcher.classify(it) != CarLifeUsbMatcher.Result.IGNORE
                } == true
        }.getOrDefault(false)

        private fun samePhone() = matchesTarget(phone, PioneerVehicleWireless.phones())

        override fun run() {
            if (current !== this) return
            val expected = ticket ?: return stop()
            if (cancelled(expected)) return
            val connected = runCatching { sdk.javaClass.getMethod("isConnected").invoke(sdk) == true }
                .getOrDefault(false)
            val attached = runCatching { sdk.javaClass.getMethod("isAttached").invoke(sdk) == true }
                .getOrDefault(false)
            when (deadline(connected, attached, switching)) {
                Deadline.KEEP -> {
                    WirelessPhoneRouter.record("SDK connected at deadline")
                    return
                }
                Deadline.GRACE -> {
                    WirelessPhoneRouter.record("SDK attached, allowing 15s for handshake")
                    main.postDelayed(this, 15_000L)
                    return
                }
                Deadline.RELEASE -> {
                    WirelessPhoneRouter.record("AP wait expired")
                    stopHotspotTransport()
                    stop()
                    CarLifeLauncher.hotspotFailed()
                    return
                }
                Deadline.CHECK_PHONE -> Unit
            }
            if (!idle()) {
                WirelessPhoneRouter.record("fallback skipped: route changed or transport busy")
                stop()
                return
            }
            worker.execute {
                try {
                    if (cancelled(expected)) return@execute
                    check(samePhone())
                    main.post {
                        if (cancelled(expected)) return@post
                        if (!idle()) return@post stop()
                        switching = true
                        runCatching { CarLifeDirect.releasePending(sdk) }.onFailure {
                            failed(expected, it)
                            return@post
                        }
                        CarLifeDirect.cancel()
                        awaitRadio(expected)
                    }
                } catch (failure: Exception) {
                    failed(expected, failure)
                }
            }
        }

        private fun awaitRadio(expected: Long) {
            if (cancelled(expected)) return
            if (CarLifeDirect.releasingRadio()) {
                main.postDelayed({ awaitRadio(expected) }, 100L)
                return
            }
            if (!idle()) return stop()
            worker.execute { startHotspot(expected) }
        }

        private fun startHotspot(expected: Long) {
            try {
                if (cancelled(expected)) return
                WirelessPhoneRouter.record("preparing Pioneer AP")
                val manager = PioneerVehicleHotspot(app, { cancelled(expected) }, {})
                hotspot = manager
                manager.start(30_000L)
                manager.validateReady()
                check(!cancelled(expected) && samePhone())
                main.post {
                    if (cancelled(expected)) return@post
                    if (!idle()) return@post stop()
                    arm(90_000L)
                    CarLifeSession.releaseClaim(CarLifeTransport.WIFI_DIRECT)
                    if (!CarLifeSession.claim(CarLifeTransport.WIFI_HOTSPOT)) return@post stop()
                    ownedHotspot = true
                    runCatching {
                        sdk.javaClass.getMethod("setConnectType", Int::class.javaPrimitiveType).invoke(sdk, 5)
                        preparing = false
                        WirelessPhoneRouter.record("AP ready, waiting for CarLife")
                    }.onFailure { failed(expected, it) }
                }
            } catch (failure: Exception) {
                failed(expected, failure)
            }
        }

        private fun failed(expected: Long, failure: Throwable) {
            main.post {
                if (!cancelled(expected)) {
                    stopHotspotTransport()
                    WirelessPhoneRouter.record("AP cancelled or failed " + failureDetail(failure))
                    stop()
                    CarLifeLauncher.hotspotFailed()
                }
            }
        }
    }

    internal enum class Deadline { KEEP, GRACE, RELEASE, CHECK_PHONE }

    internal fun canStopHotspot(configured: Int, active: Int, connected: Boolean) =
        configured == 5 && active == 5 && !connected

    internal fun deadline(connected: Boolean, attached: Boolean, hotspot: Boolean) = when {
        connected -> Deadline.KEEP
        attached -> Deadline.GRACE
        hotspot -> Deadline.RELEASE
        else -> Deadline.CHECK_PHONE
    }

    internal fun canSwitch(initial: Int, live: Int, ticket: Long?, active: Long?): Boolean =
        ticket != null && ticket == active && initial >= 0 && live == initial

    internal fun automaticRouteEnabled(automatic: Boolean, autoConnect: Boolean, autoWireless: Boolean): Boolean =
        !automatic || (autoConnect && autoWireless)

    internal fun failureDetail(failure: Throwable): String {
        val message = failure.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            .replace(Regex("(?i)[0-9a-f]{2}(?::[0-9a-f]{2}){5}"), "[device]")
            .replace(Regex("(?i)(password|passphrase|secret|key)\\s*[=:]\\s*\\S+"), "$1=[redacted]")
        return if (message.isEmpty()) failure.javaClass.simpleName
            else failure.javaClass.simpleName + ": " + message.take(160)
    }

    internal fun matchesTarget(address: String, phones: List<PioneerVehicleWireless.Phone>): Boolean {
        val target = phones.singleOrNull { it.connected } ?: return false
        return target.address.equals(address, true) && !target.appleSerial &&
            PhoneProfiles.hint(target.name, false) != PhoneProfiles.Hint.APPLE_NAME
    }
}
