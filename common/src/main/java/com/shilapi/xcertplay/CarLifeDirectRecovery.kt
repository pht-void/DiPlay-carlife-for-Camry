package com.shilapi.xcertplay

import android.os.Handler
import android.os.SystemClock

internal class CarLifeDirectRecovery(private val main: Handler) {
    private var pending: Runnable? = null

    fun cancel() {
        pending?.let(main::removeCallbacks)
        pending = null
    }

    fun arm(eligible: () -> Boolean, negotiating: () -> Boolean, rebuild: () -> Unit) {
        cancel()
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                if (SystemClock.elapsedRealtime() >= deadline || !eligible()) return cancel()
                if (negotiating()) {
                    main.postDelayed(this, 3000L)
                    return
                }
                pending = null
                rebuild()
            }
        }
        pending = task
        main.postDelayed(task, 15_000L)
    }

    /** USB restoration also needs a deadline when no direct session has ever established. */
    fun armAfterUsb(eligible: () -> Boolean, negotiating: () -> Boolean,
        progress: () -> Long, rebuild: () -> Unit) {
        cancel()
        val deadline = SystemClock.elapsedRealtime() + 90_000L
        var lastProgress = progress()
        var progressedAt = SystemClock.elapsedRealtime()
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                if (!eligible()) return cancel()
                val now = SystemClock.elapsedRealtime()
                val latest = progress()
                if (latest != lastProgress) {
                    lastProgress = latest
                    progressedAt = now
                }
                if (now < deadline && (negotiating() || now - progressedAt < 15_000L)) {
                    main.postDelayed(this, 3000L)
                    return
                }
                pending = null
                rebuild()
            }
        }
        pending = task
        main.postDelayed(task, 15_000L)
    }
}
