package com.shilapi.xcertplay

import android.content.ContentProvider
import android.content.ContentValues
import android.app.Application
import androidx.core.net.toUri
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import com.shilapi.xcertplay.WheelZoomSettings.Role
import java.util.concurrent.Executors

private const val LEARN = 1
private const val CANCEL = 2
private const val SETTINGS = 3
private const val CAPTURED = 4

private fun Messenger.deliver(message: Message): Boolean = try {
    send(message)
    true
} catch (_: RemoteException) {
    false
}

/** Private main-process rendezvous. The service registers only while Android has it bound. */
class CarPlayWheelProvider : ContentProvider() {
    private val owner = Binder()

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val endpoint = requireNotNull(extras?.getBinder("endpoint"))
        val app = requireNotNull(context).applicationContext as Application
        CarPlayWheelBridge.register(app, endpoint, method == "bind")
        return Bundle().apply { putBinder("owner", owner) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

/** Settings callbacks stay on the main looper. Each learning attempt has its own reply Binder. */
internal object CarPlayWheelBridge {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var service: Messenger? = null
    private lateinit var app: Application
    private val died = IBinder.DeathRecipient {
        main.post { if (!connected()) detach() }
    }
    private var request: Messenger? = null
    private var cancelled: (() -> Unit)? = null
    private val timeout = Runnable { cancelLearning() }

    fun connected() = service?.binder?.isBinderAlive == true
    fun isLearning() = request != null

    fun register(context: Application, endpoint: IBinder, bound: Boolean) {
        main.post {
            if (!bound) {
                if (service?.binder === endpoint) detach()
                return@post
            }
            if (service?.binder === endpoint) return@post
            try {
                endpoint.linkToDeath(died, 0)
            } catch (_: RemoteException) {
                return@post
            }
            detach()
            app = context
            service = Messenger(endpoint)
        }
    }

    private fun detach() {
        service?.binder?.unlinkToDeath(died, 0)
        service = null
        cancelLearning()
    }

    fun learn(role: Role, onCancel: () -> Unit, refused: (Role) -> Unit, done: (Role, WheelKey) -> Unit): Boolean {
        val target = service ?: return false
        if (!WheelZoomSettings.anyEnabled(app)) return false
        cancelLearning()
        val deadline = SystemClock.elapsedRealtime() + WheelKeyService.LEARNING_TIMEOUT_MILLIS
        lateinit var reply: Messenger
        reply = Messenger(Handler(main.looper) { result ->
            if (request === reply) {
                clearRequest()
                val key = WheelKey.decode(result.data.getString("key"))
                if (result.what != CAPTURED || key == null || SystemClock.elapsedRealtime() >= deadline) {
                    onCancel()
                } else {
                    val taken = WheelZoomSettings.conflict(app, role, key)
                    if (taken != null) refused(taken)
                    else {
                        WheelZoomSettings.assign(app, role, key)
                        done(role, key)
                    }
                }
            }
            true
        })
        val message = Message.obtain(null, LEARN, role.ordinal, 0).apply {
            replyTo = reply
            data = Bundle().apply { putLong("deadline", deadline) }
        }
        if (!target.deliver(message)) return false
        request = reply
        cancelled = onCancel
        main.postDelayed(timeout, WheelKeyService.LEARNING_TIMEOUT_MILLIS)
        return true
    }

    private fun clearRequest() {
        request = null
        cancelled = null
        main.removeCallbacks(timeout)
    }

    fun cancelLearning() {
        val reply = request ?: return
        val notify = cancelled
        clearRequest()
        service?.deliver(Message.obtain(null, CANCEL).apply { replyTo = reply })
        notify?.invoke()
    }

    fun settingsChanged() {
        cancelLearning()
        service?.deliver(Message.obtain(null, SETTINGS))
    }
}

/** One Messenger per accessibility binding so old commands cannot operate a replacement service. */
internal class CarPlayWheelEndpoint private constructor(private val app: Application) {
    private val commands = Messenger(Handler(main.looper) { message ->
        if (current === this) handle(message)
        true
    })
    private var learning: Messenger? = null
    private var owner: IBinder? = null
    private val ownerDied = IBinder.DeathRecipient {
        main.post {
            if (current === this) {
                cancelCapture()
                owner = null
                publish(true)
            }
        }
    }

    private fun publish(bound: Boolean) {
        worker.execute {
            val result = runCatching {
                val uri = "content://${app.packageName}.carplay-wheel".toUri()
                val extras = Bundle().apply { putBinder("endpoint", commands.binder) }
                app.contentResolver.call(uri, if (bound) "bind" else "unbind", null, extras)?.getBinder("owner")
            }.getOrNull()
            if (!bound) return@execute
            main.post {
                if (current !== this) return@post
                try {
                    if (result != null) {
                        result.linkToDeath(ownerDied, 0)
                        owner = result
                        return@post
                    }
                } catch (_: RemoteException) {
                    // The settings process exited during registration.
                }
                main.postDelayed({ if (current === this) publish(true) }, 2_000L)
            }
        }
    }

    private fun handle(message: Message) {
        when (message.what) {
            SETTINGS -> {
                cancelCapture()
                worker.execute {
                    runCatching { ProjectionPreferences.refreshAll() }
                        .onFailure { WheelKeyLog.note("Wheel setting refresh failed: " + it.javaClass.simpleName) }
                    main.post { if (current === this) WheelKeyService.settingsChanged() }
                }
            }
            CANCEL -> if (learning == message.replyTo) cancelCapture()
            LEARN -> {
                val reply = message.replyTo ?: return
                val role = Role.entries.getOrNull(message.arg1) ?: return
                val deadline = message.data.getLong("deadline")
                if (SystemClock.elapsedRealtime() >= deadline) return
                cancelCapture()
                learning = reply
                // A switch can be followed immediately by Learn. Queue behind the settings refresh.
                worker.execute {
                    main.post { startCapture(reply, role, deadline) }
                }
            }
        }
    }

    private fun startCapture(reply: Messenger, role: Role, deadline: Long) {
        if (current !== this || learning != reply) return
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0L) return finish(reply, null)
        val started = WheelKeyService.learn(role, cancelled = { finish(reply, null) }) { _, key ->
            finish(reply, key)
        }
        if (!started) return finish(reply, null)
        main.postDelayed({ if (current === this && learning == reply) cancelCapture() }, remaining)
    }

    private fun cancelCapture() {
        WheelKeyService.cancelLearning()
        learning?.let { finish(it, null) }
    }

    private fun finish(reply: Messenger, key: WheelKey?) {
        if (learning != reply) return
        learning = null
        reply.deliver(Message.obtain(null, if (key == null) CANCEL else CAPTURED).apply {
            if (key != null) data = Bundle().apply { putString("key", key.encode()) }
        })
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val worker = Executors.newSingleThreadExecutor { Thread(it, "wheel-registration") }
        private var current: CarPlayWheelEndpoint? = null

        fun connect(app: Application) {
            disconnect()
            current = CarPlayWheelEndpoint(app).also { it.publish(true) }
        }

        fun disconnect() {
            val previous = current ?: return
            current = null
            previous.owner?.unlinkToDeath(previous.ownerDied, 0)
            previous.publish(false)
        }
    }
}
