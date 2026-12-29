package com.shilapi.xcertplay.pioneer

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import org.json.JSONObject

/** DiPlay owns navigation output while its worker renews the filter. OEM maps keep running. */
internal class MeterOutputLock(private val file: File) {
    private var lock: FileLock? = null
    val held get() = lock?.isValid == true

    // No command data. The kernel drops the lock even on process death.
    fun acquire(): Boolean {
        if (held) return true
        return runCatching {
            val channel = RandomAccessFile(file, "rw").channel
            try {
                lock = channel.tryLock()
                held
            } finally {
                if (!held) channel.close()
            }
        }.getOrDefault(false)
    }

    fun release() {
        val previous = lock ?: return
        lock = null
        runCatching { previous.channel().close() }
    }
}

class PioneerHudMapOwnership(context: Context) {
    private val filter = PioneerHudFilter(context)
    private val meter = MeterOutputLock(File(context.noBackupFilesDir, "projection-meter.lock"))
    private var selectedSource = -1
    private var sourceResult: Result<Int>? = null
    private val sourceController by lazy {
        Class.forName("jp.pioneer.ceam.widget.SettingServer.SettingServerController")
            .getMethod("getInstance").invoke(null)
    }
    private val sourceMethod by lazy { sourceController.javaClass.getMethod("getMapType") }
    private var held = false
    private var heldSource: Int? = null
    private var state = "waiting"
    private var error: String? = null
    private var exceptionChain: String? = null

    /** Reset only for a new projection session. */
    fun beginSession() {
        sourceResult = null
        selectedSource = -1
    }

    fun maintain(active: Boolean) {
        val wanted = active && runCatching { source() in 0..1 }.getOrDefault(false)
        if (wanted && !meter.acquire()) {
            state = "waiting_for_meter_owner"
            return
        }
        filter.maintain(wanted)
        if (!wanted) {
            held = false
            meter.release()
        }
    }

    fun acquire(): Boolean = try {
        val selected = source()
        check(selected in 0..1) { "Unsupported navigation source" }
        maintain(true)
        held = meter.held && filter.ready()
        heldSource = if (held) selected else null
        if (meter.held) state = if (held) "exclusive_navigation_filter" else "waiting_for_navigation_filter"
        error = null; exceptionChain = null
        held
    } catch (failure: Exception) {
        held = false; heldSource = null; state = "ownership_unconfirmed"; error = failure.toString()
        exceptionChain = android.util.Log.getStackTraceString(failure).take(4096); false
    }

    fun mayClear(): Boolean = meter.held && held && filter.ready()
    fun release() {
        filter.release()
        meter.release()
        held = false
        heldSource = null
        state = "released"
        error = null
        exceptionChain = null
    }
    fun meterType(): Int = if ((heldSource ?: source()) == 0) 2 else 1
    private fun source(): Int {
        // Cache failures too: a broken vehicle service must not create a per-frame Binder retry loop.
        val result = sourceResult ?: runCatching {
            sourceMethod.invoke(sourceController) as Int
        }.also { sourceResult = it }
        return result.getOrThrow().also { selectedSource = it }
    }
    fun snapshot(): JSONObject {
        // Observability must not issue extra vehicle Binder calls on every route frame.
        val selected = selectedSource
        val filterState = filter.snapshot()
        return JSONObject().put("held", held && filterState.optBoolean("ready")).put("state", state)
            .put("error", error ?: JSONObject.NULL).put("exceptionChain", exceptionChain ?: JSONObject.NULL).put("mapType", selected)
            .put("meterType", if (selected == 0) 2 else 1).put("pausedPackage", JSONObject.NULL)
            .put("filter", filterState)
    }
}
