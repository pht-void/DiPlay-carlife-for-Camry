package com.shilapi.xcertplay

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

// Only the main process owns projection preferences and the CarPlay host.
class ProjectionStateProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = requireNotNull(context)
        return Bundle().apply {
            when (method) {
                "protocol" -> {
                    val mode = ProjectionMode.read(app)
                    val blocked = mode == ProjectionMode.CARLIFE &&
                        (CarLifeProcess.switching || CarPlayBackgroundSession.hasProjection())
                    putString("value", if (blocked) ProjectionMode.CHOOSE.name else mode.name)
                }
                "wireless" -> putString("value", ProjectionMode.wireless(app).name)
                "last_wireless" -> putString("value", ProjectionMode.lastWireless(app)?.name)
                "saveWireless" -> ProjectionMode.saveWireless(app, LifeWireless.valueOf(requireNotNull(arg)))
                "remember" -> ProjectionMode.remember(app, CarLifeTransport.valueOf(requireNotNull(arg)))
                "automatic" -> putBoolean("value", DiPlayPreferences.autoConnect(app))
                "accepted" -> putBoolean("value", Disclaimer.acceptedForCurrentVersion(app))
                "switchToken" -> putBinder("value", CarLifeModeSwitch.token)
                "appleDisconnected" -> Handler(Looper.getMainLooper()).post {
                    if (ProjectionMode.read(app) == ProjectionMode.CARPLAY && !CarLifeUsbRouter.appleAttached(app)) {
                        CarPlayBackgroundSession.usbRemoved()
                    }
                }
                else -> throw IllegalArgumentException(method)
            }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

internal object CarLifeProcess {
    @Volatile var remote = false
    @Volatile var switching = false
        private set

    fun state(context: Context, method: String, value: String? = null): Bundle {
        val uri = Uri.parse("content://" + context.packageName + ".projection-state")
        return try {
            context.contentResolver.call(uri, method, value, null) ?: Bundle.EMPTY
        } catch (error: RuntimeException) {
            Log.w("CarLifeProcess", "Projection state unavailable: " + method, error)
            Bundle.EMPTY
        }
    }

    fun switchToken(context: Context) =
        if (remote) state(context, "switchToken").getBinder("value") else CarLifeModeSwitch.token

    fun appleDisconnected(context: Context) {
        if (remote) state(context, "appleDisconnected") else CarPlayBackgroundSession.usbRemoved()
    }

    private fun command(context: Context, action: String) =
        Intent(context, CarLifeCommandReceiver::class.java).setAction(action)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)

    fun start(context: Context, automatic: Boolean, onlyIfIdle: Boolean = false) {
        if (switching) return
        context.sendBroadcast(command(context, "start")
            .putExtra("automatic", automatic).putExtra("onlyIfIdle", onlyIfIdle))
    }

    fun bluetooth(context: Context, address: String) {
        if (!switching) context.sendBroadcast(command(context, "bluetooth").putExtra("address", address))
    }

    fun release(context: Context, failed: () -> Unit, complete: () -> Unit) {
        if (switching) return failed()
        switching = true
        val main = Handler(Looper.getMainLooper())
        var pending = true
        fun finish(success: Boolean) {
            if (!pending) return
            pending = false
            try {
                if (success) complete() else failed()
            } finally {
                switching = false
            }
        }
        val timeout = Runnable { finish(false) }
        main.postDelayed(timeout, 8500L)
        val result = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                main.removeCallbacks(timeout)
                finish(resultCode == Activity.RESULT_OK)
            }
        }
        context.applicationContext.sendOrderedBroadcast(command(context, "release"), null, result,
            main, Activity.RESULT_CANCELED, null, null)
    }
}

class CarLifeCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!CarLifeProcess.remote) return
        val app = context.applicationContext
        if (intent.action == "release") {
            val reply = goAsync()
            CarLifeLauncher.releaseThen(failed = { reply.finish() }) {
                reply.resultCode = Activity.RESULT_OK
                reply.finish()
            }
            return
        }
        if (ProjectionMode.read(app) != ProjectionMode.CARLIFE) return
        when (intent.action) {
            "bluetooth" -> {
                val address = intent.getStringExtra("address") ?: return
                CarLifeTiming.detected(address)
                if (DiPlayPreferences.autoConnect(app)) CarLifeDirect.bluetoothConnected(address)
            }
            "start" -> {
                if (intent.getBooleanExtra("onlyIfIdle", false) && CarLifeLauncher.busy()) return
                CarLifeLauncher.startSelected(app, intent.getBooleanExtra("automatic", true))
            }
        }
    }
}
