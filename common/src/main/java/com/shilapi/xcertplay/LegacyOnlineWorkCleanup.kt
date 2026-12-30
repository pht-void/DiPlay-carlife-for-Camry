package com.shilapi.xcertplay

import android.content.Context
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

    internal fun workManager(context: Context): WorkManager = try {
        WorkManager.getInstance(context)
    } catch (_: IllegalStateException) {
        AppInitializer.getInstance(context).initializeComponent(WorkManagerInitializer::class.java)
    }
}
