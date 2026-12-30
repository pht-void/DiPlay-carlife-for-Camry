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
    private val usbDirectRecovery = CarLifeDirectRecovery(main)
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
    @Volatile private var binding: Binding? = null
    private var selectingUsb = false
    private var directPhone: String? = null
    private var wirelessRecovery = false

    private class Binding(val transport: Any, val epoch: Long)

    // SDK transport instances are replaced by configConnectType, while the SDK singleton is reused.
    @JvmStatic fun bindTransport(transport: Any) {
        binding = Binding(transport, transportEpoch)
    }

    @JvmStatic fun acceptsTransport(transport: Any, detach: Boolean): Boolean {
        val bound = binding ?: return false
        if (bound.transport !== transport) return false
        // stopConnect still has to detach the old dispatcher during release.
        return detach || (bound.epoch == transportEpoch && !suspended && !intentional)
    }

    @JvmStatic fun permitSelection(type: Int): Boolean =
        if (type == 2) Looper.myLooper() == main.looper && selectingUsb && CarLifeUsbHandoff.handshaking()
        else !CarLifeUsbHandoff.ownsRoute() && !suspended && !intentional

    fun ownsScanner(scanner: Any): Boolean {
        val bound = binding ?: return false
        if (!acceptsTransport(bound.transport, false) || currentTransport() != CarLifeTransport.USB) return false
        return runCatching {
            bound.transport.javaClass.getDeclaredField("scanner").apply { isAccessible = true }
                .get(bound.transport) === scanner
        }.getOrDefault(false)
    }

    fun recoveringWireless() = wirelessRecovery || pending != null && currentTransport() != CarLifeTransport.USB
    fun videoEpoch(): Long? = transportEpoch.takeUnless { suspended || intentional }
    fun manuallyDisconnected() = intentional
    fun wirelessIdentity() = directPhone.takeIf { established == CarLifeTransport.WIFI_DIRECT }

    fun retainWirelessIfConnected(): Boolean {
        val sdk = observed ?: return false
        return runCatching {
            if (sdk.javaClass.getMethod("isConnected").invoke(sdk) != true) return false
            val route = when (sdk.javaClass.getMethod("getConnectionType").invoke(sdk)) {
                5 -> CarLifeTransport.WIFI_HOTSPOT
                9 -> CarLifeTransport.WIFI_DIRECT
                else -> return false
            }
            if (!arbiter.claim(route)) return false
            binding?.let { bindTransport(it.transport) }
            established = route
            suspended = false
            stopped = false
            usbHandoff = false
            // Release can time out with the original wireless SDK still connected.
            // Reattach its audio and HUD observers even if no new SDK event arrives.
            CarLifeExternalBridge.publishConnection(CarLifeConnectionEvent(route, CarLifeConnectionPhase.CONNECTED))
            true
        }.getOrDefault(false)
    }

    fun protectTransition() {
        transitionUntil = SystemClock.elapsedRealtime() + 1500L
    }

    fun endTransition() {
        transitionUntil = 0L
    }

    fun transitionProtected() = usbHandoff || (CarLifeUsbHandoff.ownsRoute() && !connected()) ||
        SystemClock.elapsedRealtime() < transitionUntil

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
            (!suspended || usbHandoff) && (context.applicationContext as? CamryApplication)?.enableCarLife(fromService = true) == true

    // The launcher explicitly selects USB. A restarted service must not reconnect the previous route.
    @JvmStatic fun serviceMayConnect(): Boolean =
        !suspended && !intentional && !usbHandoff && !CarLifeUsbHandoff.ownsRoute() &&
            currentTransport() != CarLifeTransport.USB && !connected()

    @JvmStatic fun allowed(): Boolean = !suspended
    fun usbTicket(): Long? = generation.takeUnless { suspended || intentional }
    fun currentTransport(): CarLifeTransport? = arbiter.current()
    fun connected() = established != null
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
    fun releaseClaim(transport: CarLifeTransport) {
        if (transport != CarLifeTransport.USB && currentTransport() == transport) wirelessRecovery = true
        arbiter.release(transport)
    }

    private fun cancel(preserveUsbRecovery: Boolean = false) {
        directRecovery.cancel()
        if (!preserveUsbRecovery) usbDirectRecovery.cancel()
        reconnectUntil = 0L
        generation++
        CarLifeDirect.cancel()
        pending?.let(main::removeCallbacks)
        pending = null
        attempts = 0
    }

    @JvmStatic fun manualDisconnect() {
        wirelessRecovery = false
        CarLifeUsbHandoff.cancel(pause = true)
        CarLifeLauncher.cancelLaunch()
        transportEpoch++
        usbHandoff = false
        CarLifeDirect.stopInvites()
        endTransition()
        intentional = true
        CarLifeAudio.release()
        CarLifeNavigation.release()
        PioneerCarLife.stop()
        cancel()
        established = null
        arbiter.release()
    }

    fun activate(newTransport: Boolean = false, preserveUsbRecovery: Boolean = false) {
        wirelessRecovery = false
        if (newTransport) transportEpoch++
        cancel(preserveUsbRecovery)
        intentional = false
        suspended = false
    }

    fun releaseForCarPlay(): Boolean {
        wirelessRecovery = false
        CarLifeDirect.stopInvites()
        established = null
        arbiter.release()
        if (suspended && stopped && idle()) return true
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
            CarLifeStartup.TransportAction.USB -> {
                selectingUsb = true
                try {
                    sdk.javaClass.getMethod("setConnectType", Int::class.javaPrimitiveType).invoke(sdk, 2)
                } finally {
                    selectingUsb = false
                }
            }
            CarLifeStartup.TransportAction.RESUME -> sdk.javaClass.getMethod("connect").invoke(sdk)
            CarLifeStartup.TransportAction.NONE -> Unit
        }
        stopped = false
    }

    @JvmStatic fun schedule(reconnect: Runnable, owner: Any) {
        val ticket = generation
        fun valid() = ticket == generation && acceptsTransport(owner, false) && !CarLifeUsbHandoff.ownsRoute()
        if (!valid()) return
        main.post {
            if (!valid() || pending != null || attempts >= delays.size) return@post
            val retry = Runnable {
                pending = null
                if (!valid() || CarPlayBackgroundSession.hasProjection()) return@Runnable
                val sdk = observed ?: return@Runnable
                if (waitingWireless() == LifeWireless.DIRECT &&
                    (CarLifeDirect.negotiating() || CarLifeDirect.releasingRadio())) return@Runnable
                attempts++
                runCatching {
                    if (sdk.javaClass.getMethod("isAttached").invoke(sdk) == false) {
                        reconnect.run()
                    }
                }.onFailure {
                    ProjectionDiagnostics.record("CarLife", "stage=retry_failed error=${it.javaClass.simpleName}")
                    Log.w("CarLifeSession", "Retry failed", it)
                    if (valid()) schedule(reconnect, owner)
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
            }.onFailure {
                ProjectionDiagnostics.record("CarLife", "stage=rebuild_failed error=${it.javaClass.simpleName}")
                Log.w("CarLifeSession", "Direct transport rebuild failed", it)
            }
        }
    }

    fun watchUsbDirectRestore(context: android.content.Context) {
        val epoch = videoEpoch() ?: return
        usbDirectRecovery.armAfterUsb(
            eligible = {
                epoch == videoEpoch() && CarLifeVideoProgress.frames() == 0L && !suspended && !intentional &&
                    (!connected() || CarLifeLauncher.inForeground()) &&
                    DiPlayPreferences.autoConnect(context) &&
                    currentTransport() == CarLifeTransport.WIFI_DIRECT && CarLifeLauncher.directRecoveryAllowed()
            },
            negotiating = {
                !idle() || CarLifeDirect.negotiating() || CarLifeDirect.releasingRadio() ||
                    usbTicket()?.let(CarLifeDirect::bluetoothPending) == true
            },
            progress = { CarLifeTiming.progress },
        ) { CarLifeLauncher.rebuildDirectAfterUsb() }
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
                    val source = binding
                    fun deliver() {
                        if (source === binding && source?.epoch == transportEpoch &&
                            observed === sdk && !suspended && !intentional) {
                            changed(sdk, method.name)
                        }
                    }
                    if (Looper.myLooper() == main.looper) deliver() else main.post { deliver() }
                    null
                }
            }
        }
        val previous = observed
        observed = sdk
        try {
            sdk.javaClass.getMethod("registerConnectionChangeListener", type).invoke(sdk, listener)
        } catch (error: Exception) {
            observed = previous
            throw error
        }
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
                ProjectionDiagnostics.record("CarLife", "stage=detached route=$established " +
                    "suspended=$suspended intentional=$intentional")
                if (currentTransport() == CarLifeTransport.USB) CarLifeUsbHandoff.lost()
                val previous = established ?: return
                wirelessRecovery = previous != CarLifeTransport.USB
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
            "onConnectionAuthenFailed", "onConnectionVersionNotSupprt" -> {
                ProjectionDiagnostics.record("CarLife", "stage=$event")
                if (currentTransport() == CarLifeTransport.USB) {
                    CarLifeUsbHandoff.failed(event, recoverable = false)
                } else manualDisconnect()
            }
            "onConnectionEstablished", "onConnectionReattached" -> {
                if (suspended || intentional) return
                val type = runCatching { sdk.javaClass.getMethod("getConnectionType").invoke(sdk) as Int }.getOrNull() ?: return
                val transport = when (type) {
                    2 -> CarLifeTransport.USB
                    5 -> CarLifeTransport.WIFI_HOTSPOT
                    9 -> CarLifeTransport.WIFI_DIRECT
                    else -> return
                }
                if (transport == CarLifeTransport.USB && !CarLifeUsbHandoff.handshaking() &&
                    established != CarLifeTransport.USB) return
                if (!arbiter.acceptSdkRoute(transport, established != null, confirmed(sdk, type))) {
                    ProjectionDiagnostics.record("CarLife", "stage=competing route=$transport owner=${arbiter.current()}")
                    Log.w("CarLifeSession", "Ignoring competing transport " + transport + " owner=" + arbiter.current())
                    if (established == null && arbiter.current() != CarLifeTransport.USB) {
                        runCatching { sdk.javaClass.getMethod("stopConnect").invoke(sdk) }
                    }
                    return
                }
                CarLifeDirect.stopInvites()
                if (transport == CarLifeTransport.WIFI_DIRECT) {
                    if (established != transport) directPhone = CarLifeDirect.activePhone()
                    CarLifeDirect.established()
                }
                if (transport == CarLifeTransport.USB) CarLifeUsbHandoff.connected()
                activate(preserveUsbRecovery = transport == CarLifeTransport.WIFI_DIRECT)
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
