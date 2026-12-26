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
    private val delays = longArrayOf(1000, 3000, 7000, 15000)
    private var pending: Runnable? = null
    private var attempts = 0
    private var observed: Any? = null
    private var established: CarLifeTransport? = null
    @Volatile private var suspended = false
    @Volatile private var generation = 0L
    @Volatile private var intentional = false
    private var stopped = false
    @Volatile private var reconnectUntil = 0L

    @JvmStatic fun recovering(): Boolean = !suspended && !intentional &&
        SystemClock.elapsedRealtime() < reconnectUntil

    @JvmStatic fun backgroundIfIdle(activity: Activity, nonRoot: Boolean) {
        if (recovering()) {
            Log.i("CarLifeDirect", "Keeping projection task during reconnect")
            return
        }
        activity.moveTaskToBack(nonRoot)
    }

    @JvmStatic fun allowed(): Boolean = !suspended
    fun usbTicket(): Long? = generation.takeUnless { suspended || intentional }

    private fun cancel() {
        reconnectUntil = 0L
        generation++
        CarLifeDirect.cancel()
        pending?.let(main::removeCallbacks)
        pending = null
        attempts = 0
    }

    @JvmStatic fun manualDisconnect() {
        intentional = true
        PioneerCarLife.stop()
        cancel()
    }

    fun activate() {
        cancel()
        intentional = false
        suspended = false
    }

    fun releaseForCarPlay(): Boolean {
        if (suspended && stopped) return true
        suspended = true
        PioneerCarLife.stop()
        cancel()
        CarLifeAudio.release()
        CarLifeNavigation.release()
        val sdk = observed ?: return true
        return runCatching {
            sdk.javaClass.getMethod("stopConnect").invoke(sdk)
            stopped = sdk.javaClass.getMethod("isAttached").invoke(sdk) == false
            stopped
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
                if (CarLifeUsbAttachActivity.waitingForPermission()) {
                    schedule(reconnect)
                    return@Runnable
                }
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

    fun observe(sdk: Any) {
        if (observed === sdk) return
        val type = Class.forName("com.baidu.carlife.sdk.ConnectionChangeListener")
        val listener = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "DiPlayConnectionListener"
                else -> {
                    if (Looper.myLooper() == main.looper) {
                        if (observed === sdk) changed(sdk, method.name)
                    } else {
                        main.post { if (observed === sdk) changed(sdk, method.name) }
                    }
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
            "onConnectionDetached" -> {
                val previous = established ?: return
                established = null
                PioneerCarLife.detached(previous)
                if (previous == CarLifeTransport.WIFI_DIRECT && !suspended && !intentional) {
                    reconnectUntil = SystemClock.elapsedRealtime() + 60_000
                    CarLifeDirect.disconnected()
                    Log.i("CarLifeDirect", "Wireless projection detached")
                }
                CarLifeExternalBridge.publishConnection(CarLifeConnectionEvent(previous, CarLifeConnectionPhase.DISCONNECTED))
            }
            "onConnectionAuthenFailed", "onConnectionVersionNotSupprt" -> manualDisconnect()
            "onConnectionEstablished", "onConnectionReattached" -> {
                if (suspended || intentional) return
                val transport = when (runCatching { sdk.javaClass.getMethod("getConnectionType").invoke(sdk) }.getOrNull()) {
                    2 -> CarLifeTransport.USB
                    5 -> CarLifeTransport.WIFI_HOTSPOT
                    9 -> CarLifeTransport.WIFI_DIRECT
                    else -> return
                }
                if (transport == CarLifeTransport.WIFI_DIRECT) CarLifeDirect.established()
                activate()
                PioneerCarLife.connected(transport)
                if (transport == CarLifeTransport.WIFI_HOTSPOT) verifyHotspotForeground(sdk)
                if (transport == established) return
                established = transport
                if (transport == CarLifeTransport.WIFI_DIRECT || transport == CarLifeTransport.WIFI_HOTSPOT) {
                    Log.i("CarLifeDirect", "Wireless projection established foreground=" + CarLifeLauncher.inForeground())
                    CarLifeLauncher.showProjection()
                }
                CarLifeExternalBridge.publishConnection(CarLifeConnectionEvent(transport, CarLifeConnectionPhase.CONNECTED))
            }
        }
    }
}
