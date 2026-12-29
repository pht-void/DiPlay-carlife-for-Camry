package com.shilapi.xcertplay

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.app.Activity
import android.util.Log
import androidx.annotation.Keep
import java.lang.reflect.Proxy

@Keep
internal object CarLifeSession {
    private val main = Handler(Looper.getMainLooper())
    private val directRecovery = CarLifeDirectRecovery(main)
    private val delays = longArrayOf(1000, 3000, 8000, 15000)
    private var pending: Runnable? = null
    private var attempts = 0
    @Volatile private var observed: Any? = null
    @Volatile private var established: CarLifeTransport? = null
        set(value) {
            field = value
            main.post { CarLifeModeSwitch.refresh() }
        }
    @Volatile private var suspended = false
    @Volatile private var generation = 0L
    @Volatile private var intentional = false
    private var stopped = false
    @Volatile private var reconnectUntil = 0L
    @Volatile private var transitionUntil = 0L
    private val arbiter = CarLifeConnectionArbiter()

    @Volatile var usbHandoff = false
    @Volatile private var transportEpoch = 0L

    fun protectTransition() {
        transitionUntil = SystemClock.elapsedRealtime() + 1500L
    }

    fun endTransition() {
        transitionUntil = 0L
    }

    fun transitionProtected() = usbHandoff || SystemClock.elapsedRealtime() < transitionUntil

    @JvmStatic fun recovering(): Boolean = transitionProtected() ||
        (!suspended && !intentional && SystemClock.elapsedRealtime() < reconnectUntil)

    @JvmStatic fun backgroundIfIdle(activity: Activity, nonRoot: Boolean) {
        if (recovering()) {
            Log.i("CarLifeDirect", "Keeping projection task during reconnect")
            return
        }
        activity.moveTaskToBack(nonRoot)
    }

    @JvmStatic fun serviceAllowed(context: android.content.Context): Boolean =
        ProjectionMode.read(context) == ProjectionMode.CARLIFE && !CarPlayBackgroundSession.hasProjection() &&
            (!suspended || usbHandoff)

    // The launcher explicitly selects USB. A restarted service must not reconnect the previous route.
    @JvmStatic fun serviceMayConnect(): Boolean =
        !suspended && !intentional && !usbHandoff && currentTransport() != CarLifeTransport.USB && !connected()

    @JvmStatic fun allowed(): Boolean = !suspended
    fun usbTicket(): Long? = generation.takeUnless { suspended || intentional }
    fun currentTransport(): CarLifeTransport? = arbiter.current()
    fun connected() = established != null
    fun wasUsb() = !suspended && !intentional && (currentTransport() == CarLifeTransport.USB ||
        currentTransport() == null && observed?.let { sdk ->
            runCatching { sdk.javaClass.getMethod("getConnectionType").invoke(sdk) == 2 }.getOrDefault(false)
        } == true)

    fun idle(): Boolean {
        val sdk = observed ?: return true
        return runCatching {
            sdk.javaClass.getMethod("isAttached").invoke(sdk) == false &&
                sdk.javaClass.getMethod("isConnected").invoke(sdk) == false
        }.getOrDefault(false)
    }
    fun claim(transport: CarLifeTransport): Boolean = arbiter.claim(transport)
    fun selectWireless(mode: LifeWireless) {
        val transport = if (mode == LifeWireless.DIRECT) CarLifeTransport.WIFI_DIRECT else CarLifeTransport.WIFI_HOTSPOT
        arbiter.acceptSdkRoute(transport, locked = connected(), confirmed = true)
    }
    fun releaseClaim(transport: CarLifeTransport) = arbiter.release(transport)

    private fun cancel() {
        directRecovery.cancel()
        reconnectUntil = 0L
        generation++
        CarLifeDirect.cancel()
        pending?.let(main::removeCallbacks)
        pending = null
        attempts = 0
    }

    @JvmStatic fun manualDisconnect() {
        usbHandoff = false
        CarLifeDirect.stopInvites()
        endTransition()
        intentional = true
        PioneerCarLife.stop()
        cancel()
        established = null
        arbiter.release()
    }

    fun activate(newTransport: Boolean = false) {
        if (newTransport) transportEpoch++
        cancel()
        intentional = false
        suspended = false
    }

    fun releaseForCarPlay(): Boolean {
        CarLifeDirect.stopInvites()
        established = null
        arbiter.release()
        if (suspended && stopped) return true
        suspended = true
        transportEpoch++
        PioneerCarLife.stop()
        val directStopped = observed?.let { sdk ->
            runCatching { CarLifeDirect.releasePending(sdk) }
                .onFailure { Log.w("CarLifeSession", "Direct release failed", it) }.getOrDefault(false)
        } == true
        cancel()
        CarLifeAudio.release()
        CarLifeNavigation.release()
        val sdk = observed ?: return true
        return runCatching {
            if (!directStopped) sdk.javaClass.getMethod("stopConnect").invoke(sdk)
            stopped = sdk.javaClass.getMethod("isAttached").invoke(sdk) == false
            true
        }.onFailure { Log.w("CarLifeSession", "Release failed", it) }.getOrDefault(false)
    }

    fun resumeTransport(sdk: Any, usb: Boolean, wireless: Boolean) {
        if (suspended) return
        val type = sdk.javaClass.getMethod("getConnectionType").invoke(sdk) as Int
        val action = CarLifeStartup.transportAction(usb, wireless, stopped, type) {
            sdk.javaClass.getMethod("isAttached").invoke(sdk) == true
        }
        when (action) {
            CarLifeStartup.TransportAction.USB ->
                sdk.javaClass.getMethod("setConnectType", Int::class.javaPrimitiveType).invoke(sdk, 2)
            CarLifeStartup.TransportAction.RESUME -> sdk.javaClass.getMethod("connect").invoke(sdk)
            CarLifeStartup.TransportAction.NONE -> Unit
        }
        stopped = false
    }

    @JvmStatic fun schedule(reconnect: Runnable) {
        val ticket = generation
        main.post {
            if (ticket != generation || suspended || intentional || pending != null || attempts >= delays.size) return@post
            val retry = Runnable {
                pending = null
                if (ticket != generation || suspended || intentional || CarPlayBackgroundSession.hasProjection()) return@Runnable
                val sdk = observed ?: return@Runnable
                if (wasUsb() && CarLifeLauncher.recoverRemovedUsb()) return@Runnable
                if (CarLifeUsbAttachActivity.waitingForPermission()) {
                    schedule(reconnect)
                    return@Runnable
                }
                if (waitingWireless() == LifeWireless.DIRECT &&
                    (CarLifeDirect.negotiating() || CarLifeDirect.releasingRadio())) return@Runnable
                attempts++
                runCatching {
                    if (sdk.javaClass.getMethod("isAttached").invoke(sdk) == false) {
                        reconnect.run()
                    }
                }.onFailure {
                    Log.w("CarLifeSession", "Retry failed", it)
                    if (ticket == generation) schedule(reconnect)
                }
            }
            pending = retry
            main.postDelayed(retry, delays[attempts])
        }
    }

    private fun watchDirectReconnect(sdk: Any) {
        val ticket = usbTicket() ?: return
        fun eligible() = ticket == usbTicket() && observed === sdk && arbiter.current() == null &&
            waitingWireless() == LifeWireless.DIRECT && CarLifeLauncher.directRecoveryAllowed()
        fun busy() = CarLifeDirect.negotiating() || CarLifeDirect.releasingRadio() || CarLifeDirect.bluetoothPending(ticket)
        directRecovery.arm(
            eligible = ::eligible,
            negotiating = ::busy,
        ) {
            CarLifeTiming.mark("rebuild_direct")
            cancel()
            protectTransition()
            reconnectUntil = SystemClock.elapsedRealtime() + 45_000L
            CarLifeDirect.disconnected()
            runCatching {
                sdk.javaClass.getMethod("setConnectType", Int::class.javaPrimitiveType).invoke(sdk, 9)
            }.onFailure { Log.w("CarLifeSession", "Direct transport rebuild failed", it) }
        }
    }

    private fun confirmed(sdk: Any, type: Int) = runCatching {
        sdk.javaClass.getMethod("getFeature", String::class.java, Int::class.javaPrimitiveType)
            .invoke(sdk, "CONNECT_TYPE", 0) == type
    }.getOrDefault(false)

    fun waitingWireless(): LifeWireless? {
        val sdk = observed ?: return null
        if (established != null || suspended || intentional || !idle()) return null
        return runCatching {
            val type = sdk.javaClass.getMethod("getConnectionType").invoke(sdk) as Int
            if (!confirmed(sdk, type)) return null
            when (type) {
                9 -> LifeWireless.DIRECT
                5 -> LifeWireless.HOTSPOT
                else -> null
            }
        }.getOrNull()
    }

    fun observe(sdk: Any) {
        if (observed === sdk) return
        val type = Class.forName("com.baidu.carlife.sdk.ConnectionChangeListener")
        val listener = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "DiPlayConnectionListener"
                else -> {
                    val epoch = transportEpoch
                    fun deliver() {
                        if (epoch == transportEpoch && observed === sdk && !suspended && !intentional) {
                            changed(sdk, method.name)
                        }
                    }
                    if (Looper.myLooper() == main.looper) deliver() else main.post { deliver() }
                    null
                }
            }
        }
        sdk.javaClass.getMethod("registerConnectionChangeListener", type).invoke(sdk, listener)
        observed = sdk
    }

    private fun verifyHotspotForeground(sdk: Any) {
        val ticket = usbTicket() ?: return
        main.postDelayed({
            if (ticket != usbTicket() || sdk !== observed || CarPlayBackgroundSession.hasSession()) return@postDelayed
            val connected = runCatching {
                sdk.javaClass.getMethod("isConnected").invoke(sdk) == true &&
                    sdk.javaClass.getMethod("getConnectionType").invoke(sdk) == 5
            }.getOrDefault(false)
            if (CarLifeStartup.needsForeground(established, CarLifeLauncher.projectionFocused(), connected)) {
                CarLifeLauncher.showProjection(checkFocus = true)
            }
        }, 700L)
    }

    private fun changed(sdk: Any, event: String) {
        when (event) {
            "onConnectionAttached" -> {
                CarLifeBle.stop()
                directRecovery.cancel()
                CarLifeTiming.mark("attached")
            }
            "onConnectionDetached" -> {
                val previous = established ?: return
                established = null
                arbiter.release(previous)
                if (!suspended && !intentional) CarLifeTiming.begin(previous)
                PioneerCarLife.detached(previous)
                if (previous == CarLifeTransport.WIFI_DIRECT && !suspended && !intentional) {
                    reconnectUntil = SystemClock.elapsedRealtime() + 60_000
                    CarLifeDirect.recoverInvites()
                    CarLifeDirect.disconnected()
                    watchDirectReconnect(sdk)
                    Log.i("CarLifeDirect", "Wireless projection detached")
                }
                CarLifeExternalBridge.publishConnection(CarLifeConnectionEvent(previous, CarLifeConnectionPhase.DISCONNECTED))
            }
            "onConnectionAuthenFailed", "onConnectionVersionNotSupprt" -> manualDisconnect()
            "onConnectionEstablished", "onConnectionReattached" -> {
                if (suspended || intentional) return
                val type = runCatching { sdk.javaClass.getMethod("getConnectionType").invoke(sdk) as Int }.getOrNull() ?: return
                val transport = when (type) {
                    2 -> CarLifeTransport.USB
                    5 -> CarLifeTransport.WIFI_HOTSPOT
                    9 -> CarLifeTransport.WIFI_DIRECT
                    else -> return
                }
                if (!arbiter.acceptSdkRoute(transport, established != null, confirmed(sdk, type))) {
                    Log.w("CarLifeSession", "Ignoring competing transport " + transport + " owner=" + arbiter.current())
                    if (established == null && arbiter.current() != CarLifeTransport.USB) {
                        runCatching { sdk.javaClass.getMethod("stopConnect").invoke(sdk) }
                    }
                    return
                }
                CarLifeDirect.stopInvites()
                if (transport == CarLifeTransport.WIFI_DIRECT) CarLifeDirect.established()
                activate()
                PioneerCarLife.connected(transport)
                if (transport == CarLifeTransport.WIFI_HOTSPOT) verifyHotspotForeground(sdk)
                if (transport == established) return
                established = transport
                endTransition()
                CarLifeLauncher.established(transport)
                if (transport == CarLifeTransport.WIFI_DIRECT || transport == CarLifeTransport.WIFI_HOTSPOT) {
                    Log.i("CarLifeDirect", "Wireless projection established foreground=" + CarLifeLauncher.inForeground())
                    CarLifeLauncher.showProjection()
                }
                CarLifeExternalBridge.publishConnection(CarLifeConnectionEvent(transport, CarLifeConnectionPhase.CONNECTED))
            }
        }
    }
}
