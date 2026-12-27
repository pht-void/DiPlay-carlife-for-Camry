package com.shilapi.xcertplay

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.ref.WeakReference

/** Builds one normal Application while initializing CarLife only when its runtime is packaged. */
class CamryApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        CarLifeRuntime.attach(base)
    }

    override fun onCreate() {
        super.onCreate()
        CarLifeDirect.install(this)
        CarLifeRuntime.create()
        if (CarLifeLauncher.isAvailable(this)) {
            CarLifeLauncher.install(this)
            CarLifeAudio.install(this)
            CarLifeNavigation.install(this)
        }
    }
}

private object CarLifeRuntime {
    private const val TAG = "CarLifeRuntime"
    private const val APPLICATION_CLASS =
        "com.muyetuge.carlifevehicle.application.MainApplication"

    private var delegate: Application? = null
    private var failed = false

    @Synchronized
    fun attach(context: Context) {
        if (delegate != null || failed) return
        runCatching {
            val type = Class.forName(APPLICATION_CLASS, true, context.classLoader)
            val instance = type.getDeclaredConstructor().newInstance() as Application
            val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            attach.isAccessible = true
            attach.invoke(instance, context)
            delegate = instance
        }.onFailure {
            failed = true
            Log.w(TAG, "CarLife runtime is not packaged", it)
        }
    }

    @Synchronized
    fun create() {
        val instance = delegate ?: return
        runCatching { instance.onCreate() }
            .onFailure { Log.e(TAG, "CarLife initialization failed", it) }
    }
}

internal object CarLifeLauncher : Application.ActivityLifecycleCallbacks {
    private const val ACTIVITY_CLASS =
        "com.muyetuge.carlifevehicle.activity.MainActivity"

    fun isAvailable(context: Context): Boolean =
        runCatching { Class.forName(ACTIVITY_CLASS, false, context.classLoader) }.isSuccess

    private var directUntil = 0L
    private var wirelessMode = 9
    private var pendingPhone: String? = null
    private var pendingHotspot = false
    private var pendingAutomatic = true
    @Volatile private var foreground = false
    fun inForeground() = foreground
    private var initialized = false
    private var launchGeneration = 0L
    private var launching = false
    private var usbRequested = false
    private lateinit var app: Application

    fun install(application: Application) {
        app = application
        app.registerActivityLifecycleCallbacks(this)
    }

    private var resumedActivity: WeakReference<Activity>? = null

    fun projectionFocused() = resumedActivity?.get()?.hasWindowFocus() == true

    fun showProjection(checkFocus: Boolean = false) {
        val visible = if (checkFocus) projectionFocused() else foreground
        if (visible || launching || CarPlayBackgroundSession.hasProjection()) return
        runCatching {
            app.startActivity(Intent().setClassName(app.packageName, ACTIVITY_CLASS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            Log.i("CarLifeRuntime", "Projection foreground requested")
        }.onFailure { Log.w("CarLifeRuntime", "Projection foreground failed", it) }
    }

    fun switchToCarPlay(): Boolean {
        launchGeneration++
        launching = false
        directUntil = 0L
        usbRequested = false
        pendingPhone = null
        pendingHotspot = false
        pendingAutomatic = true
        return CarLifeSession.releaseForCarPlay()
    }

    private fun receiver(): Any = Class.forName("com.baidu.carlife.sdk.receiver.CarLife")
        .getMethod("receiver").invoke(null)!!

    fun busy(): Boolean {
        if (launching || foreground || directUntil > SystemClock.elapsedRealtime()) return true
        if (!initialized) return false
        return runCatching {
            val sdk = receiver()
            sdk.javaClass.getMethod("isAttached").invoke(sdk) == true ||
                sdk.javaClass.getMethod("isConnected").invoke(sdk) == true
        }.getOrDefault(true)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity.javaClass.name != ACTIVITY_CLASS) return
        foreground = true
        resumedActivity = WeakReference(activity)
        Log.i("CarLifeRuntime", "Projection activity resumed")
        launching = false
        initialized = true
        if (!CarLifeSession.allowed() || CarPlayBackgroundSession.hasProjection()) {
            activity.finish()
            return
        }
        val requested = directUntil > SystemClock.elapsedRealtime()
        val phone = pendingPhone
        val hotspot = pendingHotspot
        val automatic = pendingAutomatic
        pendingPhone = null
        pendingHotspot = false
        pendingAutomatic = true
        val sdk = runCatching { receiver() }.getOrElse {
            directUntil = 0L
            usbRequested = false
            Log.w("CarLifeRuntime", "Receiver unavailable", it)
            return
        }
        runCatching {
            CarLifeSession.observe(sdk)
            CarLifeSession.resumeTransport(sdk, usbRequested, requested || hotspot)
        }.onFailure { Log.w("CarLifeRuntime", "Session setup failed", it) }
        usbRequested = false
        directUntil = 0L
        if ((!requested && !hotspot) || CarPlayBackgroundSession.hasProjection()) return
        if (phone != null && hotspot) {
            PioneerCarLife.begin(app, phone, sdk, false, automatic)
            return
        }
        runCatching {
            val callback = Class.forName("m7.l").getConstructor(Int::class.javaPrimitiveType).newInstance(2)
            Class.forName("m7.g0").getMethod("a", Activity::class.java, Int::class.javaPrimitiveType,
                Class.forName("f9.k")).invoke(null, activity, wirelessMode, callback)
            Log.i("CarLifeRuntime", "Wireless mode requested=$wirelessMode")
        }.onFailure { Log.w("CarLifeRuntime", "Wireless mode unavailable", it) }
        if (phone != null) PioneerCarLife.begin(app, phone, sdk, true, automatic)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
            foreground = false
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    fun open(context: Context, direct: Boolean = false, usb: Boolean = false, hotspot: Boolean = false,
        pioneerPhone: String? = null, automatic: Boolean = true) {
        if (!isAvailable(context)) return
        val requestedTransport = when {
            usb -> CarLifeTransport.USB
            hotspot -> CarLifeTransport.WIFI_HOTSPOT
            direct -> CarLifeTransport.WIFI_DIRECT
            else -> null
        }
        if (requestedTransport == null && CarLifeSession.hasActiveConnection()) {
            showProjection()
            return
        }
        if (requestedTransport != null) {
            val previousTransport = CarLifeSession.currentTransport()
            val detachedUsb = requestedTransport in setOf(
                CarLifeTransport.WIFI_DIRECT, CarLifeTransport.WIFI_HOTSPOT,
            ) && previousTransport == CarLifeTransport.USB
            val usbAttached = if (detachedUsb) CarLifeUsbRouter.carLifeUsbAttached(context) else null
            if (!CarLifeSession.claimAfterDetachedUsb(requestedTransport, usbAttached)) {
                Log.i("CarLifeRuntime", "Connection already owned by " + previousTransport +
                    if (detachedUsb) " usbAttached=$usbAttached" else "")
                return
            }
            if (detachedUsb && usbAttached == false) {
                Log.i("CarLifeRuntime", "Replacing detached USB session with " + requestedTransport)
            }
        }
        if ((direct || hotspot) && (busy() || CarPlayBackgroundSession.hasProjection())) {
            requestedTransport?.let(CarLifeSession::releaseClaim)
            return
        }
        if (launching) {
            requestedTransport?.let(CarLifeSession::releaseClaim)
            return
        }
        launching = true
        val ticket = ++launchGeneration
        val app = context.applicationContext
        val launch = launch@{
            if (ticket != launchGeneration) return@launch
            PioneerCarLife.stop()
            CarLifeSession.activate()
            pendingPhone = pioneerPhone
            pendingHotspot = hotspot && pioneerPhone != null
            pendingAutomatic = automatic
            usbRequested = usb
            wirelessMode = if (hotspot) 5 else 9
            directUntil = if (direct || hotspot) SystemClock.elapsedRealtime() + 10_000L else 0L
            runCatching {
                app.startActivity(
                    Intent()
                        .setClassName(app.packageName, ACTIVITY_CLASS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                )
                Handler(Looper.getMainLooper()).postDelayed({
                    if (ticket == launchGeneration) launching = false
                }, 10_000L)
            }.onFailure {
                requestedTransport?.let(CarLifeSession::releaseClaim)
                launching = false
                directUntil = 0L
                pendingPhone = null
                pendingHotspot = false
                Log.w("CarLifeRuntime", "Could not open CarLife", it)
            }
        }
        if (CarPlayBackgroundSession.hasProjection()) {
            CarPlayBackgroundSession.stopForCarLife {
                Handler(Looper.getMainLooper()).post { launch() }
            }
        } else {
            launch()
        }
    }
}
