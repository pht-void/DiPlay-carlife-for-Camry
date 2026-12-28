package com.shilapi.xcertplay

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.ContextWrapper
import android.content.Intent
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.shilapi.xcertplay.network.CarHotspotStatus
import java.lang.ref.WeakReference

/** Builds one normal Application while initializing CarLife only when its runtime is packaged. */
class CamryApplication : Application() {
    private var installed = false

    override fun onCreate() {
        super.onCreate()
        if (ProjectionMode.read(this) == ProjectionMode.CARLIFE) {
            if (Build.VERSION.SDK_INT >= 29) CarLifeLauncher.install(this) else enableCarLife()
        }
    }

    fun enableCarLife() {
        if (installed) return
        installed = true
        CarLifeDirect.install(this)
        CarLifeRuntime.attach(baseContext)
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

    fun directRecoveryAllowed() = ::app.isInitialized && !releasing && !launching &&
        ProjectionMode.read(app) == ProjectionMode.CARLIFE && !CarPlayBackgroundSession.hasSession() &&
        !PioneerCarLife.preparing() && !PioneerCarLife.managingHotspot() &&
        !CarLifeUsbAttachActivity.waitingForPermission() && CarLifeUsbRouter.carLifeUsbAttached(app) == false
    private var initialized = false
    private var launchGeneration = 0L
    private var launching = false
    private var usbRequested = false
    private var releasing = false
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Application

    fun install(application: Application) {
        if (::app.isInitialized && app === application) return
        app = application
        app.registerActivityLifecycleCallbacks(this)
    }

    private var resumedActivity: WeakReference<Activity>? = null
    private val wirelessPlan = CarLifeWirelessPlan()
    private val checkWireless = Runnable { checkWaitingRoute() }
    private var listening = false
    private const val AP_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    private val directGroup = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!listening || isInitialStickyBroadcast || PioneerCarLife.preparing()) return
            if (intent.action == AP_CHANGED) {
                main.removeCallbacks(checkWireless)
                main.postDelayed(checkWireless, 200L)
                return
            }
            if (CarLifeSession.waitingWireless() != LifeWireless.HOTSPOT) return
            val group = IntentCompat.getParcelableExtra(intent, WifiP2pManager.EXTRA_WIFI_P2P_GROUP,
                WifiP2pGroup::class.java) ?: return
            if (CarLifeDirect.knownGroup(group)) handoff(LifeWireless.DIRECT)
        }
    }

    private fun stopWatching() {
        main.removeCallbacks(checkWireless)
        wirelessPlan.reset()
        if (listening) {
            app.unregisterReceiver(directGroup)
            listening = false
        }
    }

    fun established(transport: CarLifeTransport) {
        stopWatching()
        if (::app.isInitialized) {
            ProjectionMode.remember(app, transport)
            CarLifeTiming.finish(app, transport)
        }
    }

    fun watchWireless() {
        stopWatching()
        if (foreground && !CarLifeSession.connected() && CarLifeSession.currentTransport() != CarLifeTransport.USB &&
            ProjectionMode.wireless(app) == LifeWireless.SMART) {
            runCatching {
                ContextCompat.registerReceiver(app, directGroup,
                    IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION).apply { addAction(AP_CHANGED) },
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                listening = true
            }.onFailure { Log.w("CarLifeRuntime", "P2P group events unavailable", it) }
            main.postDelayed(checkWireless, 400L)
        }
    }

    private fun checkWaitingRoute() {
        if (!foreground || releasing || launching || CarLifeSession.connected() || CarLifeSession.usbTicket() == null ||
            ProjectionMode.read(app) != ProjectionMode.CARLIFE || ProjectionMode.wireless(app) != LifeWireless.SMART ||
            CarPlayBackgroundSession.hasProjection() || CarLifeSession.currentTransport() == CarLifeTransport.USB) return
        val active = CarLifeSession.waitingWireless()
        val next = if (active == null || !projectionFocused() || PioneerCarLife.preparing()) {
            wirelessPlan.reset()
            null
        } else {
            val busy = CarLifeUsbAttachActivity.waitingForPermission() || CarLifeUsbRouter.carLifeUsbAttached(app) != false ||
                CarLifeDirect.releasingRadio() || active == LifeWireless.DIRECT && CarLifeDirect.negotiating()
            wirelessPlan.next(active, CarHotspotStatus.isEnabled(app), CarLifeTiming.knownHotspotNetwork(app),
                busy || PioneerCarLife.managingHotspot())
        }
        if (next == null || next == LifeWireless.DIRECT && !supportsDirect(app)) {
            main.postDelayed(checkWireless, 1000L)
            return
        }
        handoff(next)
    }

    fun hotspotFailed() {
        if (CarLifeSession.currentTransport() == CarLifeTransport.WIFI_HOTSPOT) handoff(LifeWireless.DIRECT)
    }

    private fun handoff(next: LifeWireless) {
        if (!projectionFocused() || releasing || CarLifeSession.usbTicket() == null || !CarLifeSession.idle() ||
            CarLifeSession.currentTransport() == CarLifeTransport.USB || CarLifeDirect.releasingRadio() ||
            CarLifeSession.connected() || CarLifeDirect.negotiating() || CarLifeUsbAttachActivity.waitingForPermission() ||
            CarLifeUsbRouter.carLifeUsbAttached(app) != false || CarPlayBackgroundSession.hasProjection() ||
            ProjectionMode.read(app) != ProjectionMode.CARLIFE || ProjectionMode.wireless(app) != LifeWireless.SMART) {
            watchWireless()
            return
        }
        WirelessPhoneRouter.record("Wireless route signal: handoff to $next")
        CarLifeTiming.mark("handoff_to_$next")
        releaseThen(wirelessChange = true, failed = { WirelessPhoneRouter.record("Wireless release not confirmed") }) {
            if (CarLifeUsbRouter.startupRoute(app) == CarLifeUsbMatcher.Result.CARLIFE) return@releaseThen
            if (foreground && ProjectionMode.read(app) == ProjectionMode.CARLIFE) {
                val selected = ProjectionMode.wireless(app)
                routeWireless(app, if (selected == LifeWireless.SMART) next else selected, automatic = false)
            }
        }
    }

    fun projectionFocused() = resumedActivity?.get()?.hasWindowFocus() == true

    fun showProjection(checkFocus: Boolean = false) {
        if (ProjectionMode.read(app) != ProjectionMode.CARLIFE) return
        val visible = if (checkFocus) projectionFocused() else foreground
        if (visible || launching || CarPlayBackgroundSession.hasProjection()) return
        runCatching {
            app.startActivity(Intent().setClassName(app.packageName, ACTIVITY_CLASS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            Log.i("CarLifeRuntime", "Projection foreground requested")
        }.onFailure { Log.w("CarLifeRuntime", "Projection foreground failed", it) }
    }

    fun switchToCarPlay(): Boolean {
        if (!::app.isInitialized) return true
        stopWatching()
        launchGeneration++
        releasing = false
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

    fun releaseThen(wirelessChange: Boolean = false, failed: () -> Unit = {}, complete: () -> Unit) {
        if (releasing) return failed()
        if (wirelessChange && foreground) CarLifeSession.protectTransition()
        if (!switchToCarPlay()) return failed()
        releasing = true
        val token = launchGeneration
        val deadline = SystemClock.elapsedRealtime() + 5000L
        fun checkRelease() {
            if (token != launchGeneration) return
            if (!CarLifeDirect.releasingRadio() && CarLifeSession.idle()) {
                releasing = false
                complete()
            } else if (SystemClock.elapsedRealtime() < deadline) {
                main.postDelayed(::checkRelease, 150L)
            } else {
                releasing = false
                Log.w("CarLifeRuntime", "Transport release timed out")
                failed()
            }
        }
        PioneerCarLife.afterRelease(::checkRelease)
    }

    fun recoverRemovedUsb(): Boolean {
        if (!::app.isInitialized || releasing || !CarLifeSession.wasUsb() ||
            ProjectionMode.read(app) != ProjectionMode.CARLIFE || CarLifeUsbRouter.carLifeUsbAttached(app) != false ||
            CarLifeUsbAttachActivity.waitingForPermission()) return false
        releaseThen { startSelected(app) }
        return true
    }

    fun startSelected(context: Context, automatic: Boolean = true) {
        if (releasing || ProjectionMode.read(context) != ProjectionMode.CARLIFE ||
            !Disclaimer.acceptedForCurrentVersion(context) || CarPlayBackgroundSession.hasProjection()) return
        if (CarLifeUsbRouter.startupRoute(context) == CarLifeUsbMatcher.Result.CARLIFE) {
            if (!automatic && CarLifeSession.connected()) showProjection()
            return
        }
        if (automatic && !DiPlayPreferences.autoConnect(context)) return
        if (automatic && CarLifeSession.allowed() && CarLifeSession.usbTicket() == null) return
        if (CarLifeSession.connected()) {
            showProjection()
            return
        }
        if (launching || !CarLifeSession.idle()) {
            if (!automatic) showProjection()
            return
        }
        if (!automatic && CarLifeSession.currentTransport() != null) {
            val selected = ProjectionMode.wireless(context)
            val waiting = CarLifeSession.waitingWireless()
            if (waiting == LifeWireless.DIRECT && selected != LifeWireless.HOTSPOT &&
                !CarLifeDirect.negotiating() && !CarLifeUsbAttachActivity.waitingForPermission()) {
                CarLifeDirect.startInvites(manual = true)
            }
            if (CarLifeDirect.negotiating() || CarLifeUsbAttachActivity.waitingForPermission() ||
                (waiting != null && (selected == LifeWireless.SMART || selected == waiting))) {
                return showProjection()
            }
            releaseThen(wirelessChange = true) { startSelected(context, automatic = false) }
            return
        }
        routeWireless(context.applicationContext, ProjectionMode.wireless(context), automatic)
    }

    private fun supportsDirect(context: Context) =
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT) &&
            context.getSystemService(WifiP2pManager::class.java) != null

    private fun routeWireless(app: Context, choice: LifeWireless, automatic: Boolean) {
        val selected = ProjectionMode.wireless(app)
        val hotspotOn = CarHotspotStatus.isEnabled(app) == true
        val pioneer = com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless.supported() &&
            com.shilapi.xcertplay.pioneer.PioneerUsbPolicy.matchesModel() &&
            AirPlayPersistence.loadWirelessHotspotMode(app) ==
                com.shilapi.xcertplay.orchestration.WirelessHotspotMode.PIONEER_VEHICLE
        val supportsDirect = supportsDirect(app)
        if (choice == LifeWireless.DIRECT || !pioneer || hotspotOn) {
            val last = if (choice == LifeWireless.SMART) CarLifeTiming.previous(app) else null
            val hotspot = CarLifeWirelessPlan.first(choice, last, hotspotOn, supportsDirect) == LifeWireless.HOTSPOT
            open(app, direct = !hotspot, hotspot = hotspot, automatic = automatic)
            return
        }
        val token = ++launchGeneration
        Thread({
            val phone = runCatching { WirelessPhoneRouter.connectedNow(app).singleOrNull() }
                .getOrNull()?.takeIf { it.hint == PhoneProfiles.Hint.ANDROID_NAME }
            val direct = supportsDirect && (phone == null || runCatching { WirelessPhoneRouter.directAvailable(app, phone) }.getOrDefault(false))
            val last = CarLifeTiming.previous(app, phone?.address)
            val hotspot = CarLifeWirelessPlan.first(choice, last, hotspotOn, direct) == LifeWireless.HOTSPOT
            main.post {
                if (token == launchGeneration && ProjectionMode.wireless(app) == selected && !CarLifeSession.connected()) {
                    open(app, direct = !hotspot, hotspot = hotspot, pioneerPhone = phone?.address, automatic = automatic)
                }
            }
        }, "carlife-route").start()
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity.javaClass.name != ACTIVITY_CLASS) return
        foreground = true
        resumedActivity = WeakReference(activity)
        Log.i("CarLifeRuntime", "Projection activity resumed")
        launching = false
        initialized = true
        if (releasing && CarLifeSession.transitionProtected() && ProjectionMode.read(activity) == ProjectionMode.CARLIFE) return
        if (ProjectionMode.read(activity) != ProjectionMode.CARLIFE || !CarLifeSession.allowed() || CarPlayBackgroundSession.hasProjection()) {
            activity.finish()
            return
        }
        CarLifeModeSwitch.attach(activity)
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
        watchWireless()
        if ((!requested && !hotspot) || CarPlayBackgroundSession.hasProjection()) return
        CarLifeSession.protectTransition()
        if (phone != null && hotspot) {
            PioneerCarLife.begin(app, phone, sdk, false, automatic)
            return
        }
        runCatching {
            val delegate = Class.forName("m7.l").getConstructor(Int::class.javaPrimitiveType).newInstance(2)
            val token = launchGeneration
            val type = Class.forName("f9.k")
            val callback = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                if (method.name == "invoke" && (token != launchGeneration || !CarLifeSession.allowed() ||
                        ProjectionMode.read(app) != ProjectionMode.CARLIFE)) null
                else CarLifeDirect.dispatchSelection { method.invoke(delegate, *args.orEmpty()) }
            }
            Class.forName("m7.g0").getMethod("a", Activity::class.java, Int::class.javaPrimitiveType,
                type).invoke(null, activity, wirelessMode, callback)
            Log.i("CarLifeRuntime", "Wireless mode requested=$wirelessMode")
        }.onFailure { Log.w("CarLifeRuntime", "Wireless mode unavailable", it) }
        if (phone != null) PioneerCarLife.begin(app, phone, sdk, true, automatic)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumedActivity?.get() === activity) {
            CarLifeSession.endTransition()
            stopWatching()
            CarLifeModeSwitch.detach()
            resumedActivity = null
            foreground = false
        }
    }

    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity.javaClass.name == ACTIVITY_CLASS && ProjectionMode.read(activity) == ProjectionMode.CARLIFE) {
            (activity.application as? CamryApplication)?.enableCarLife()
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    fun open(context: Context, direct: Boolean = false, usb: Boolean = false, hotspot: Boolean = false,
        pioneerPhone: String? = null, automatic: Boolean = true) {
        if (releasing || ProjectionMode.read(context) != ProjectionMode.CARLIFE || CarPlayBackgroundSession.hasProjection()) return
        (context.applicationContext as? CamryApplication)?.enableCarLife()
        val requestedTransport = when {
            usb -> CarLifeTransport.USB
            hotspot -> CarLifeTransport.WIFI_HOTSPOT
            direct -> CarLifeTransport.WIFI_DIRECT
            else -> null
        }
        val previous = CarLifeSession.currentTransport()
        if (requestedTransport == null || previous == requestedTransport && (launching || CarLifeSession.connected())) {
            showProjection()
            return
        }
        if (!usb && CarLifeUsbRouter.carLifeUsbAttached(context) == true) return
        if (previous != null && previous != requestedTransport) {
            if (!usb && (automatic && previous != CarLifeTransport.USB || CarLifeUsbRouter.carLifeUsbAttached(context) != false)) return
            releaseThen {
                if (usb && CarLifeUsbRouter.carLifeUsbAttached(context) == true) open(context, usb = true)
                else startSelected(context, automatic)
            }
            return
        }
        if (launching || !CarLifeSession.claim(requestedTransport)) return
        CarLifeTiming.begin(requestedTransport, pioneerPhone)
        launching = true
        val ticket = ++launchGeneration
        val app = context.applicationContext
        run {
            PioneerCarLife.stop()
            CarLifeSession.activate()
            if (direct) CarLifeDirect.startInvites(manual = !automatic) else CarLifeDirect.stopInvites()
            pendingPhone = pioneerPhone
            pendingHotspot = hotspot && pioneerPhone != null
            pendingAutomatic = automatic
            usbRequested = usb
            wirelessMode = if (hotspot) 5 else 9
            directUntil = if (direct || hotspot) SystemClock.elapsedRealtime() + 10_000L else 0L
            val visible = resumedActivity?.get()
            if (visible != null && foreground) {
                onActivityResumed(visible)
                return
            }
            runCatching {
                app.startActivity(
                    Intent()
                        .setClassName(app.packageName, ACTIVITY_CLASS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                )
                Handler(Looper.getMainLooper()).postDelayed({
                    if (ticket == launchGeneration && launching) {
                        launching = false
                        usbRequested = false
                        pendingHotspot = false
                        pendingPhone = null
                        if (!CarLifeSession.connected()) CarLifeSession.releaseClaim(requestedTransport)
                    }
                }, 10_000L)
            }.onFailure {
                CarLifeSession.releaseClaim(requestedTransport)
                launching = false
                directUntil = 0L
                pendingPhone = null
                pendingHotspot = false
                Log.w("CarLifeRuntime", "Could not open CarLife", it)
            }
        }
    }
}
