package com.shilapi.xcertplay

import androidx.core.net.toUri
import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.shilapi.xcertplay.pioneer.CamryAdaptation

/** Only the default process owns the selected protocol and shared preferences. */
class ProjectionStateProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = requireNotNull(context)
        return when (method) {
            "protocol" -> Bundle().apply {
                val selected = ProjectionMode.read(app)
                if (!CarPlayProcess.switching) putString("mode", selected.name)
            }
            "state" -> CarPlayProcess.acceptState(requireNotNull(extras))
            "read", "update" -> ProjectionPreferences.serve(app, requireNotNull(arg), extras)
            else -> throw IllegalArgumentException(method)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

internal object CarPlayProcess {
    private lateinit var app: Application
    var mainProcess = false
        private set
    var remote = false
        private set
    @Volatile var switching = false
        private set
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val processToken = Binder()
    private var parent: IBinder? = null
    private var localSession: IBinder? = null
    private var localHost: IBinder? = null
    private var currentController: Any? = null
    private data class State(val process: IBinder, val session: IBinder?, val host: IBinder?, val active: Boolean) {
        val target get() = session ?: host
    }
    @Volatile private var state: State? = null
    val session: IBinder? get() = state?.session
    val hasHost: Boolean get() = state?.host != null
    val active: Boolean get() = state?.active == true

    fun attach(application: Application, process: String?) {
        app = application
        mainProcess = process == application.packageName
        remote = process == application.packageName + ":carplay"
    }

    fun uri(context: Context): Uri = "content://${context.packageName}.projection-state".toUri()

    fun protocol(context: Context): ProjectionMode? = try {
        val reply = context.contentResolver.call(uri(context), "protocol", null, null)
        reply?.getString("mode")?.let { ProjectionMode.restore(it) }
    } catch (error: RuntimeException) {
        ProjectionDiagnostics.record("CarPlay", "protocolUnavailable=" + error.javaClass.simpleName)
        null
    }

    fun hostChanged(present: Boolean) {
        if (!remote) return
        localHost = if (present) Binder() else null
        publish()
    }

    // The token belongs to the controller, not to the Activity that happens to display it.
    fun controllerChanged(controller: Any?) {
        if (!remote) return
        if (controller !== currentController) {
            currentController = controller
            localSession = controller?.let { Binder() }
        }
        publish()
    }

    fun publish() {
        if (!remote) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { publish() }
            return
        }
        val snapshot = Bundle().apply {
            putBinder("process", processToken)
            putBinder("session", localSession)
            putBinder("host", localHost.takeIf { CarPlayBackgroundSession.hasHost() })
            putBoolean("closing", CarPlayBackgroundSession.isClosing())
            putBoolean("active", CarPlayBackgroundSession.active)
        }
        try {
            val owner = app.contentResolver.call(uri(app), "state", null, snapshot)?.getBinder("owner")
            if (owner != null && parent !== owner) {
                owner.linkToDeath({
                    main.post {
                        if (parent === owner) {
                            parent = null
                            if (CarPlayBackgroundSession.hasProjection()) {
                                publish()
                                ProjectionPreferences.refreshAll()
                            }
                        }
                    }
                }, 0)
                parent = owner
            }
        } catch (error: Exception) {
            ProjectionDiagnostics.record("CarPlay", "publishFailed=" + error.javaClass.simpleName)
        }
    }

    @Synchronized fun acceptState(value: Bundle): Bundle {
        val process = requireNotNull(value.getBinder("process"))
        if (state?.process !== process) {
            process.linkToDeath({
                synchronized(this) {
                    if (state?.process === process) {
                        state = null
                        main.post { if (state == null) CamryAdaptation.remoteSessionChanged(false) }
                    }
                }
            }, 0)
        }
        state = State(process, value.getBinder("session"), value.getBinder("host"), value.getBoolean("active"))
        val holding = session != null || value.getBoolean("closing")
        main.post { CamryAdaptation.remoteSessionChanged(holding) }
        return Bundle().apply { putBinder("owner", processToken) }
    }

    fun releaseForCarLife(failed: () -> Unit, complete: () -> Unit) {
        if (!mainProcess) return CarPlayBackgroundSession.stopForCarLife(complete)
        if (switching) return failed()
        switching = true
        // Explicitly query the owner even when this process has just been recreated.
        command("release") { success ->
            try {
                if (success) complete() else failed()
            } finally {
                switching = false
            }
        }
    }

    fun command(action: String, number: Int = 0, text: String? = null, done: (Boolean) -> Unit = {}) {
        val timeoutMs = if (action == "release" || action == "stop") 8500L else 2500L
        val request = java.util.UUID.randomUUID().toString()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val target = state?.target
        val intent = Intent(app, CarPlayCommandReceiver::class.java)
            .setAction(action)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("deadline", deadline)
            .putExtra("request", request)
            .putExtra("number", number)
            .putExtra("text", text)
            .putExtras(Bundle().apply { putBinder("target", target) })
        var pending = true
        fun finish(success: Boolean) {
            if (!pending) return
            pending = false
            if (!success) ProjectionDiagnostics.record("CarPlay", "commandFailed=" + action)
            done(success)
        }
        val timeout = Runnable { finish(false) }
        val result = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                main.removeCallbacks(timeout)
                val live = state?.target
                val validSession = if (action == "release" || action == "stop") live == null else live === target
                finish(resultCode == Activity.RESULT_OK && resultData == request &&
                    SystemClock.elapsedRealtime() < deadline && validSession)
            }
        }
        main.postDelayed(timeout, timeoutMs)
        try {
            app.sendOrderedBroadcast(intent, null, result, main, Activity.RESULT_CANCELED, null, null)
        } catch (error: RuntimeException) {
            main.removeCallbacks(timeout)
            finish(false)
        }
    }

    fun accepts(intent: Intent): Boolean =
        remote && SystemClock.elapsedRealtime() < intent.getLongExtra("deadline", 0L) &&
            !intent.getStringExtra("request").isNullOrEmpty() &&
            intent.extras?.getBinder("target") === (localSession ?: localHost)
}

class CarPlayCommandReceiver : BroadcastReceiver() {
    private fun replyBeforeDeadline(intent: Intent): (Boolean) -> Unit {
        val pending = goAsync()
        val deadline = intent.getLongExtra("deadline", 0L)
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        val timeout = Runnable {
            if (!finished) {
                finished = true
                pending.finish()
            }
        }
        handler.postDelayed(timeout, maxOf(0L, deadline - SystemClock.elapsedRealtime()))
        return { success ->
            handler.post {
                if (!finished) {
                    finished = true
                    handler.removeCallbacks(timeout)
                    if (success && SystemClock.elapsedRealtime() < deadline) pending.resultCode = Activity.RESULT_OK
                    pending.finish()
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!CarPlayProcess.accepts(intent)) return
        resultData = intent.getStringExtra("request")
        val session = CarPlayBackgroundSession.snapshot()
        val number = intent.getIntExtra("number", 0)
        when (intent.action) {
            "stop", "release" -> {
                val reply = replyBeforeDeadline(intent)
                CarPlayBackgroundSession.stopForCarLife {
                    reply(CarPlayBackgroundSession.releaseConfirmed())
                }
                return
            }
            "usbRemoved" -> if (!CarLifeUsbRouter.appleAttached(context)) CarPlayBackgroundSession.usbRemoved()
            "attenuation" -> session?.sink?.setNavigationAttenuationDb(number) ?: return
            "dashboard" -> {
                val controller = session?.controller ?: return
                val url = intent.getStringExtra("text") ?: return
                controller.showDashboardContent(url, replyBeforeDeadline(intent))
                return
            }
            "dock" -> {
                val areas = session?.display?.viewAreas ?: return
                val target = areas.withDock(number) ?: return
                if (!session.controller.showViewArea(target)) return
                areas.use(target)
            }
            else -> return
        }
        resultCode = Activity.RESULT_OK
    }
}
