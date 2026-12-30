package com.shilapi.xcertplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.startup.AppInitializer
import androidx.work.WorkManager
import androidx.work.WorkManagerInitializer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Cancels persisted jobs when an existing installation upgrades to the personal-use build. */
internal object LegacyOnlineWorkCleanup {
    private val started = AtomicBoolean()
    private val workNames = listOf(
        "diplay-periodic-update-check",
        "diplay-open-update-check",
        "diplay-feedback-upload",
    )

    fun cancel(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        // Providers run before Application.onCreate. Let startup finish before using WorkManager.
        Handler(Looper.getMainLooper()).post {
            Thread({
                try {
                    val manager = workManager(app)
                    workNames.forEach { name ->
                        manager.cancelUniqueWork(name).result.get(30, TimeUnit.SECONDS)
                    }
                } catch (failure: Exception) {
                    started.set(false)
                    Log.w("DiPlay", "Legacy online job cancellation failed", failure)
                }
            }, "diplay-legacy-online-cleanup").apply { isDaemon = true; start() }
        }
    }

    internal fun workManager(context: Context): WorkManager = try {
        WorkManager.getInstance(context)
    } catch (_: IllegalStateException) {
        try {
            AppInitializer.getInstance(context).initializeComponent(WorkManagerInitializer::class.java)
        } catch (failure: RuntimeException) {
            // Another initializer may have won the race after the first getInstance call.
            try {
                WorkManager.getInstance(context)
            } catch (_: IllegalStateException) {
                throw failure
            }
        }
    }
}
