package com.shilapi.xcertplay

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.network.CarHotspotStatus
import java.lang.ref.WeakReference

/** The CarLife receiver checks that its process name equals the package name. */
class CamryApplication : Application() {
    private var installed = false
    private var initializationFailed = false
    private var restartBaseService = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val process = if (Build.VERSION.SDK_INT >= 28) getProcessName() else {
            runCatching {
                java.io.File("/proc/self/cmdline").bufferedReader().use {
                    it.readLine()?.substringBefore(0.toChar())
                }
            }.getOrNull() ?: base.getSystemService(android.app.ActivityManager::class.java)
                ?.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
        }
        CarPlayProcess.attach(this, process)
    }

    override fun onCreate() {
        super.onCreate()
        ProjectionDiagnostics.install(this)
        if (CarPlayProcess.remote) {
            com.shilapi.xcertplay.pioneer.CamryAdaptation.initialize(this)
            return
        }
        if (!CarPlayProcess.mainProcess || !CarLifeLauncher.isAvailable(this)) return
        CarLifeLauncher.install(this)
        if (Build.VERSION.SDK_INT < 29 && ProjectionMode.read(this) == ProjectionMode.CARLIFE) enableCarLife()
    }

    override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
        ProjectionPreferences.forCarPlay(this, name) ?: super.getSharedPreferences(name, mode)

    fun servicesStopped() {
        restartBaseService = installed
    }

    fun enableCarLife(fromService: Boolean = false): Boolean {
        // An SDK attempt can enqueue BaseService before it fails. Only a new launch may retry it.
        if (fromService && initializationFailed) return false
        if (!CarPlayProcess.mainProcess || ProjectionMode.read(this) != ProjectionMode.CARLIFE) return false
        if (installed) {
            if (restartBaseService) {
                val intent = Intent().setClassName(this, "com.muyetuge.carlifevehicle.service.BaseService")
                try {
                    checkNotNull(androidx.core.content.ContextCompat.startForegroundService(this, intent))
                    restartBaseService = false
                } catch (failure: RuntimeException) {
                    ProjectionDiagnostics.record("CarLife", "baseRestart=" + failure.javaClass.simpleName)
                    return false
                }
            }
            return true
        }
        return try {
            CarLifeDirect.install(this)
            CarLifeRuntime.create(baseContext)
            CarLifeAudio.install(this)
            CarLifeNavigation.install(this)
            installed = true
            initializationFailed = false
            ProjectionDiagnostics.record("CarLife", "sdk=ready")
            true
        } catch (error: Throwable) {
            initializationFailed = true
            ProjectionDiagnostics.record("CarLife", "sdkFailure=" + error.javaClass.simpleName)
            Log.e("CarLifeRuntime", "CarLife initialization failed", error)
            false
        } finally {
            CrashRecord.ensureOutermost(this)
        }
    }
}

private object CarLifeRuntime {
    private var delegate: Application? = null

    @Synchronized fun create(context: Context) {
        if (delegate != null) return
        val type = Class.forName("com.muyetuge.carlifevehicle.application.MainApplication", true, context.classLoader)
        val instance = type.getDeclaredConstructor().newInstance() as Application
        val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
        attach.isAccessible = true
        attach.invoke(instance, context)
        instance.onCreate()
        val sdk = checkNotNull(Class.forName("com.baidu.carlife.sdk.receiver.CarLife").getMethod("receiver").invoke(null))
        CarLifeSession.observe(sdk)
        delegate = instance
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
        !CarLifeUsbHandoff.ownsRoute()
    private var initialized = false
    private var launchGeneration = 0L
    private var launching = false
    private var usbRequested = false
    private var releasing = false
    private var directGroupRelease: CarLifeDirectGroupRelease? = null
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Application

    fun install(application: Application) {
        if (::app.isInitialized && app === application) return
        app = application
        app.registerActivityLifecycleCallbacks(this)
    }

    private var resumedActivity: WeakReference<Activity>? = null

    fun established(transport: CarLifeTransport) {
        if (::app.isInitialized) {
            ProjectionMode.remember(app, transport)
            CarLifeTiming.finish(app, transport)
        }
    }

    fun hotspotFailed() {
        val ticket = CarLifeSession.usbTicket() ?: return
        if (CarLifeSession.currentTransport() != CarLifeTransport.WIFI_HOTSPOT) return
        CarLifeSession.releaseClaim(CarLifeTransport.WIFI_HOTSPOT)
        main.postDelayed({
            if (ticket == CarLifeSession.usbTicket() && foreground && CarLifeSession.idle() &&
                CarLifeSession.currentTransport() == null && ProjectionMode.wireless(app) == LifeWireless.HOTSPOT) {
                startSelected(app)
            }
        }, 15_000L)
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

    fun confirmUsb() {
        val visible = resumedActivity?.get()
        if (visible == null) showProjection() else CarLifeUsbHandoff.showConfirmation(visible)
    }

    fun cancelLaunch() {
        launchGeneration++
        directGroupRelease?.cancel()
        directGroupRelease = null
        releasing = false
        launching = false
        directUntil = 0L
        usbRequested = false
        pendingPhone = null
        pendingHotspot = false
        pendingAutomatic = true
    }

    fun switchToCarPlay(): Boolean = releaseTransport(stopServices = true)

    private fun releaseTransport(stopServices: Boolean, usbHandoff: Boolean = false): Boolean {
        cancelLaunch()
        return stopTransport(stopServices, usbHandoff)
    }

    private fun stopTransport(stopServices: Boolean, usbHandoff: Boolean): Boolean {
        if (!usbHandoff) CarLifeUsbHandoff.cancel()
        if (!::app.isInitialized) return true
        CarLifeSession.usbHandoff = usbHandoff
        if (!CarLifeSession.releaseForCarPlay()) {
            CarLifeSession.usbHandoff = false
            return false
        }
        if (stopServices) {
            (app as? CamryApplication)?.servicesStopped()
            for (service in listOf("MainService", "BaseService")) {
                app.stopService(Intent().setClassName(app, "com.muyetuge.carlifevehicle.service.$service"))
            }
        }
        return true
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

    fun releaseThen(wirelessChange: Boolean = false, usbHandoff: Boolean = false,
        rebuildDirect: Boolean = false, failed: () -> Unit = {}, complete: () -> Unit) {
        if (releasing && (usbHandoff || !CarLifeSession.usbHandoff)) return failed()
        if (wirelessChange && foreground) CarLifeSession.protectTransition()
        val direct = CarLifeSession.currentTransport() == CarLifeTransport.WIFI_DIRECT ||
            CarLifeSession.waitingWireless() == LifeWireless.DIRECT
        val connectedDirect = direct && CarLifeSession.connected()
        val expectedGroup = CarLifeDirectDatagram.groupIdentity()
        cancelLaunch()
        val deadline = SystemClock.elapsedRealtime() + CarLifeUsbState.Stage.RELEASE.timeoutMs
        releasing = true
        val token = launchGeneration
        var hotspotReleased = false
        var groupReleased = !direct || !::app.isInitialized || !usbHandoff && !rebuildDirect
        var transportStopped = false
        fun failRelease() {
            if (token != launchGeneration || !releasing) return
            directGroupRelease?.cancel()
            directGroupRelease = null
            releasing = false
            CarLifeSession.usbHandoff = false
            failed()
        }
        fun checkRelease() {
            if (token != launchGeneration || !releasing) return
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (transportStopped && groupReleased && hotspotReleased &&
                !CarLifeDirect.releasingRadio() && CarLifeSession.idle()) {
                directGroupRelease?.cancel()
                directGroupRelease = null
                releasing = false
                if (!usbHandoff || CarLifeSession.usbHandoff) complete()
            } else if (remaining > 0) {
                main.postDelayed(::checkRelease, minOf(remaining, 150L))
            } else {
                Log.w("CarLifeRuntime", "Transport release timed out")
                failRelease()
            }
        }
        fun stop() {
            if (token != launchGeneration || !releasing) return
            if (!stopTransport(stopServices = !wirelessChange && !usbHandoff, usbHandoff = usbHandoff)) {
                return failRelease()
            }
            transportStopped = true
            PioneerCarLife.afterRelease { if (token == launchGeneration) hotspotReleased = true }
            directGroupRelease?.release { success ->
                if (token != launchGeneration || !releasing) return@release
                if (success) {
                    groupReleased = true
                    ProjectionDiagnostics.record("CarLife", "stage=p2p_released")
                } else failRelease()
            }
        }
        if (groupReleased) stop() else {
            val cleanup = CarLifeDirectGroupRelease(app, main)
            directGroupRelease = cleanup
            cleanup.capture(connectedDirect, expectedGroup) { success ->
                if (token != launchGeneration || !releasing) return@capture
                if (success) stop() else failRelease()
            }
        }
        checkRelease()
    }

    fun restoreWireless(context: Context, mode: LifeWireless) {
        if (CarLifeSession.manuallyDisconnected() || CarLifeUsbHandoff.ownsRoute() ||
            !DiPlayPreferences.autoConnect(context) || CarLifeSession.connected() || !CarLifeSession.idle()) return
        ProjectionDiagnostics.record("usb", "restore=$mode")
        routeWireless(context, mode, automatic = true)
        if (mode == LifeWireless.DIRECT) CarLifeSession.watchUsbDirectRestore(context.applicationContext)
    }

    fun rebuildDirectAfterUsb() {
        if (!directRecoveryAllowed() || CarLifeSession.connected() &&
            (!foreground || CarLifeVideoProgress.frames() > 0L) ||
            CarLifeSession.manuallyDisconnected() || !DiPlayPreferences.autoConnect(app)) return
        CarLifeTiming.mark("rebuild_usb_direct")
        releaseThen(wirelessChange = true, rebuildDirect = true, failed = {
            CarLifeSession.retainWirelessIfConnected()
            ProjectionDiagnostics.record("usb", "restore_rebuild=release_failed")
        }) {
            if (DiPlayPreferences.autoConnect(app) &&
                ProjectionMode.read(app) == ProjectionMode.CARLIFE) {
                routeWireless(app, LifeWireless.DIRECT, automatic = true)
            }
        }
    }

    fun startSelected(context: Context, automatic: Boolean = true) {
        if (releasing || ProjectionMode.read(context) != ProjectionMode.CARLIFE ||
            !Disclaimer.acceptedForCurrentVersion(context) || CarPlayBackgroundSession.hasProjection()) return
        val manualWireless = !automatic && CarLifeUsbHandoff.paused()
        if (!manualWireless &&
            CarLifeUsbRouter.startupRoute(context, manual = !automatic) == CarLifeUsbMatcher.Result.CARLIFE) {
            if (!automatic && CarLifeSession.connected()) showProjection()
            return
        }
        if (automatic && !DiPlayPreferences.autoConnect(context)) return
        if (automatic && CarLifeSession.manuallyDisconnected()) return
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
            if (waiting == LifeWireless.DIRECT && selected == LifeWireless.DIRECT &&
                !CarLifeDirect.negotiating() && !CarLifeUsbHandoff.ownsRoute()) {
                CarLifeDirect.startInvites(manual = true)
            }
            if (CarLifeDirect.negotiating() || CarLifeUsbHandoff.ownsRoute() ||
                selected == waiting) {
                return showProjection()
            }
            releaseThen(wirelessChange = true) { startSelected(context, automatic = false) }
            return
        }
        routeWireless(context.applicationContext, ProjectionMode.wireless(context), automatic)
    }

    private fun routeWireless(app: Context, choice: LifeWireless, automatic: Boolean) {
        if (choice == LifeWireless.DIRECT) {
            open(app, direct = true, automatic = automatic)
            return
        }
        val pioneer = com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless.supported() &&
            com.shilapi.xcertplay.pioneer.PioneerUsbPolicy.matchesModel() &&
            AirPlayPersistence.loadWirelessHotspotMode(app) ==
                com.shilapi.xcertplay.orchestration.WirelessHotspotMode.PIONEER_VEHICLE
        if (!pioneer || CarHotspotStatus.isEnabled(app) == true) {
            open(app, hotspot = true, automatic = automatic)
            return
        }
        val preference = ProjectionMode.wireless(app)
        val token = ++launchGeneration
        Thread({
            val phone = runCatching { WirelessPhoneRouter.connectedNow(app).singleOrNull() }
                .getOrNull()?.takeIf { it.hint == PhoneProfiles.Hint.ANDROID_NAME }
            main.post {
                if (token == launchGeneration && ProjectionMode.wireless(app) == preference &&
                    (!automatic || DiPlayPreferences.autoConnect(app)) && !CarLifeSession.connected()) {
                    open(app, hotspot = true, pioneerPhone = phone?.address, automatic = automatic)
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
        if ((releasing || CarLifeSession.usbHandoff) && CarLifeSession.transitionProtected() && ProjectionMode.read(activity) == ProjectionMode.CARLIFE) return
        if (ProjectionMode.read(activity) != ProjectionMode.CARLIFE || !CarLifeSession.allowed() || CarPlayBackgroundSession.hasProjection()) {
            activity.finish()
            return
        }
        CarLifeModeSwitch.attach(activity)
        CarLifeUsbHandoff.showConfirmation(activity)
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
            CarLifeUsbHandoff.failed("receiver_unavailable")
            Log.w("CarLifeRuntime", "Receiver unavailable", it)
            return
        }
        runCatching {
            CarLifeSession.observe(sdk)
            CarLifeSession.resumeTransport(sdk, usbRequested, requested || hotspot)
        }.onFailure {
            CarLifeUsbHandoff.failed("session_setup")
            Log.w("CarLifeRuntime", "Session setup failed", it)
        }
        usbRequested = false
        directUntil = 0L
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
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumedActivity?.get() === activity) {
            CarLifeSession.endTransition()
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
    override fun onActivityDestroyed(activity: Activity) = CarLifeUsbHandoff.destroyed(activity)
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    fun open(context: Context, direct: Boolean = false, usb: Boolean = false, hotspot: Boolean = false,
        pioneerPhone: String? = null, automatic: Boolean = true) {
        if (releasing || ProjectionMode.read(context) != ProjectionMode.CARLIFE || CarPlayBackgroundSession.hasProjection()) return
        if (usb && !CarLifeUsbHandoff.handshaking() || !usb && CarLifeUsbHandoff.ownsRoute()) return
        if ((context.applicationContext as? CamryApplication)?.enableCarLife() != true) {
            if (usb) CarLifeUsbHandoff.failed("initialization")
            return
        }
        val requestedTransport = when {
            usb -> CarLifeTransport.USB
            hotspot -> CarLifeTransport.WIFI_HOTSPOT
            direct -> CarLifeTransport.WIFI_DIRECT
            else -> null
        }
        if (CarLifeSession.usbHandoff) return
        val previous = CarLifeSession.currentTransport()
        if (requestedTransport == null || previous == requestedTransport && (launching || CarLifeSession.connected())) {
            showProjection()
            return
        }
        if (previous != null && previous != requestedTransport) {
            if (usb) return CarLifeUsbHandoff.failed("owner_busy")
            if (!automatic) releaseThen(wirelessChange = true) { startSelected(context, automatic = false) }
            return
        }
        if (launching || !CarLifeSession.claim(requestedTransport)) return
        val wirelessDebug = runCatching {
            android.provider.Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)
        }.getOrDefault(-1)
        ProjectionDiagnostics.record("CarLife", "route=$requestedTransport wirelessDebug=$wirelessDebug")
        CarLifeTiming.begin(requestedTransport, pioneerPhone)
        launching = true
        val ticket = ++launchGeneration
        val app = context.applicationContext
        run {
            PioneerCarLife.stop()
            CarLifeSession.activate(newTransport = true)
            if (usb) CarLifeSession.protectTransition()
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
                if (!usb) main.postDelayed({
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
                if (usb) CarLifeUsbHandoff.failed("launch_failed")
                Log.w("CarLifeRuntime", "Could not open CarLife", it)
            }
        }
    }
}
