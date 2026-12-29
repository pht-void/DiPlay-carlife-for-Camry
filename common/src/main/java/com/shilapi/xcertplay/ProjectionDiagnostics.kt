package com.shilapi.xcertplay

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile

/** One writer per process. Only stage names, enums, counters and timings belong in events. */
internal object ProjectionDiagnostics : Application.ActivityLifecycleCallbacks {
    @Volatile private var writer: BoundedDiagnosticWriter<String>? = null
    internal val role: String get() = if (CarPlayProcess.remote) "carplay" else "main"

    @Synchronized
    fun install(app: Application) {
        if (writer != null) return
        CrashRecord.ensureOutermost(app)
        val log = ProjectionEventLog(app.noBackupFilesDir, role)
        writer = BoundedDiagnosticWriter(maxPending = 128, write = log::append)
        com.shilapi.xcertplay.pioneer.ProjectionEvents.record = ::record
        record("process", "stage=start api=${Build.VERSION.SDK_INT}")
        app.registerActivityLifecycleCallbacks(this)
    }

    fun record(category: String, detail: String) {
        val target = writer ?: return
        val event = ProjectionEventLog.redact("$category $detail") ?: return
        target.enqueue("${System.currentTimeMillis()} bootMs=${SystemClock.elapsedRealtime()} " +
            "process=$role pid=${Process.myPid()} $event")
    }

    fun beforeProcessExit() {
        record("process", "stage=exit_requested")
        runCatching { writer?.awaitIdle(150) }
    }

    /** Called only by the explicit local export, on the existing diagnostics worker. */
    fun report(context: Context, version: String): String = buildString {
        appendLine("Projection $version API ${Build.VERSION.SDK_INT} atEpochMs=${System.currentTimeMillis()}")
        appendLine("Selected protocol=${ProjectionMode.read(context)}")
        appendLine(ProcessExitDiagnostics.report(context))
        appendLine("--- Latest uncaught exceptions by process ---")
        appendLine(CrashRecord.projectionReport(context))
        appendLine("--- Connection events (epoch milliseconds) ---")
        if (writer?.awaitIdle(500) == false) appendLine("Pending local writes at export")
        appendLine("Local queue dropped=${writer?.droppedCount ?: 0}")
        ProjectionEventLog.read(context.noBackupFilesDir).forEach { appendLine(it) }
    }

    private fun lifecycle(activity: Activity, stage: String) {
        record("activity", "class=${activity.javaClass.simpleName} stage=$stage " +
            "finishing=${activity.isFinishing} changingConfig=${activity.isChangingConfigurations}")
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = lifecycle(activity, "created")
    override fun onActivityStarted(activity: Activity) = lifecycle(activity, "started")
    override fun onActivityResumed(activity: Activity) = lifecycle(activity, "resumed")
    override fun onActivityPaused(activity: Activity) = lifecycle(activity, "paused")
    override fun onActivityStopped(activity: Activity) = lifecycle(activity, "stopped")
    override fun onActivityDestroyed(activity: Activity) = lifecycle(activity, "destroyed")
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/** Each role has an independent current file, archive and stable lock file across rotations. */
internal class ProjectionEventLog(directory: File, role: String) {
    private val current = File(directory, "projection-$role.log")
    private val previous = File(directory, "projection-$role.previous.log")
    private val lockFile = File(directory, "projection-$role.lock")
    private val monitor = monitors.getValue(role)

    // A second FileChannel.lock() in this VM throws instead of waiting, so serialize locally first.
    private inline fun <T> locked(action: () -> T): T = synchronized(monitor) {
        RandomAccessFile(lockFile, "rw").use { handle ->
            val lock = handle.channel.lock()
            try {
                action()
            } finally {
                lock.release()
            }
        }
    }

    fun append(line: String) {
        val bytes = (line + "\n").toByteArray()
        locked {
            if (current.length() + bytes.size > MAX_BYTES) {
                if (previous.exists() && !previous.delete()) return
                if (!current.renameTo(previous)) return
            }
            current.appendBytes(bytes)
        }
    }

    private fun snapshot(): List<String> = locked {
        listOf(previous, current).filter { it.isFile }.map { it.readText() }
    }

    companion object {
        const val MAX_BYTES = 128 * 1024L
        private val monitors = mapOf("main" to Any(), "carplay" to Any())
        private val sensitive = Regex(
            "(?i)\\b(serial(number)?|imei|imsi|pin|psk|secret|credential|phone|address|auth|key|uri|url)\\s*[:=]|" +
                "(?:[a-f0-9]{2}-){5}[a-f0-9]{2}|\\b[a-f0-9]{12}\\b"
        )

        fun redact(line: String): String? {
            if (line.length > 700 || sensitive.containsMatchIn(line)) return null
            return DiagnosticRedactor.redact(line)
        }

        fun read(directory: File): List<String> {
            val events = mutableListOf<String>()
            for (role in monitors.keys) {
                val log = ProjectionEventLog(directory, role)
                val snapshot = runCatching { log.snapshot() }.getOrElse {
                    events.add("process=$role snapshotFailed=${it.javaClass.simpleName}")
                    emptyList()
                }
                for (text in snapshot) {
                    text.lineSequence().filter { it.isNotEmpty() }.mapNotNull(::redact).forEach(events::add)
                }
            }
            return events.sortedBy { it.substringBefore(' ').toLongOrNull() ?: Long.MAX_VALUE }
        }
    }
}
