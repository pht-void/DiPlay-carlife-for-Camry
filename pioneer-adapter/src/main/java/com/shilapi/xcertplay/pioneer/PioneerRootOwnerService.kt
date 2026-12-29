package com.shilapi.xcertplay.pioneer

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val READY = "OWNER_READY"
private const val BOOTSTRAP_MS = 60_000L
private const val POLL_MS = 250L

private fun FileDescriptor.poll(events: Int, timeoutMs: Int): Boolean {
    val descriptor = StructPollfd().also {
        it.fd = this
        it.events = events.toShort()
    }
    // POLLERR and POLLHUP are also reported when events == 0.
    return Os.poll(arrayOf(descriptor), timeoutMs) > 0
}

/** App-to-app only. The default process retains the authenticated socket, token and cancellation ID. */
internal object PioneerRootOwner {
    private val processName by lazy {
        if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else File("/proc/self/cmdline").readText().substringBefore('\u0000')
    }
    private val warming = AtomicBoolean()

    fun isOwner(context: Context): Boolean = processName == context.applicationInfo.processName

    fun warm(app: Context) {
        if (!warming.compareAndSet(false, true)) return
        Thread({
            try {
                ready(app) { true }
            } catch (failure: Exception) {
                android.util.Log.w("DiPlayRoot", "Owner warm-up failed", failure)
            } finally {
                warming.set(false)
            }
        }, "root-owner-warm").apply { isDaemon = true; start() }
    }

    fun ready(app: Context, current: () -> Boolean): JSONObject {
        PioneerConnectionTasks.once("root", "RUNNING")
        return request(app, READY, JSONObject(), 0, current).also {
            PioneerConnectionTasks.update("root", "COMPLETE")
        }
    }

    fun request(app: Context, operation: String, payload: JSONObject, timeoutMs: Long,
                current: () -> Boolean): JSONObject {
        val data = payload.toString()
        require(data.toByteArray().size <= PioneerRootIpc.MAX_REQUEST_BYTES)
        val bindDeadline = SystemClock.elapsedRealtime() + BOOTSTRAP_MS
        val expiresAt = bindDeadline + timeoutMs
        val connected = CountDownLatch(1)
        var owner: IPioneerRootOwner? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                owner = IPioneerRootOwner.Stub.asInterface(service)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
            override fun onBindingDied(name: ComponentName) = connected.countDown()
            override fun onNullBinding(name: ComponentName) = connected.countDown()
        }
        check(current()) { "ROOT_IPC_CANCELLED" }
        try {
            check(app.bindService(Intent(app, PioneerRootOwnerService::class.java), connection, Context.BIND_AUTO_CREATE)) {
                "ROOT_OWNER_BIND_FAILED"
            }
            while (!connected.await(POLL_MS, TimeUnit.MILLISECONDS)) {
                check(current()) { "ROOT_IPC_CANCELLED" }
                check(SystemClock.elapsedRealtime() < bindDeadline) { "ROOT_SERVICE_READY_TIMEOUT" }
            }
            val endpoint = checkNotNull(owner) { "ROOT_OWNER_DISCONNECTED" }
            check(current()) { "ROOT_IPC_CANCELLED" }
            check(SystemClock.elapsedRealtime() < bindDeadline) { "ROOT_SERVICE_READY_TIMEOUT" }
            // Pin this Binder. A reconnect cannot resubmit an operation whose reply was lost.
            val result = try {
                endpoint.submit(operation, data, timeoutMs, expiresAt).use { pipe ->
                    readResult(pipe, expiresAt, current)
                }
            } catch (error: Exception) {
                if (operation == READY) throw error
                throw PioneerRootIpc.CompletionUnknown("ROOT_OWNER_UNCONFIRMED operation=$operation", error)
            }
            return decode(result).also { check(current()) { "ROOT_IPC_CANCELLED" } }
        } finally {
            runCatching { app.unbindService(connection) }
        }
    }

    internal fun decode(frame: JSONObject): JSONObject {
        if (frame.has("error")) {
            val message = frame.getString("error")
            if (frame.optBoolean("unknown")) throw PioneerRootIpc.CompletionUnknown(message)
            error(message)
        }
        return frame.getJSONObject("result")
    }

    private fun readResult(pipe: ParcelFileDescriptor, expiresAt: Long, current: () -> Boolean): JSONObject {
        // No Binder transaction carries a potentially multi-megabyte diagnostic response.
        val input = object : InputStream() {
            override fun read(): Int = error("Only framed reads supported")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val fd = pipe.fileDescriptor
                while (true) {
                    check(current()) { "ROOT_IPC_CANCELLED" }
                    val remaining = expiresAt - SystemClock.elapsedRealtime()
                    check(remaining > 0) { "ROOT_IPC_DEADLINE_EXCEEDED" }
                    if (fd.poll(OsConstants.POLLIN, minOf(POLL_MS, remaining).toInt())) {
                        val count = Os.read(fd, buffer, offset, length)
                        return if (count == 0) -1 else count
                    }
                }
            }
        }
        return PioneerRootIpc.Reader(PioneerRootIpc.MAX_RESPONSE_BYTES).read(input)
    }
}

/** Short Binder admission only; a stalled hotspot or diagnostic cannot occupy a HUD or permission worker. */
class PioneerRootOwnerService : Service() {
    private val binder = object : IPioneerRootOwner.Stub() {
        override fun submit(operation: String, payload: String, timeoutMs: Long, expiresAtMs: Long): ParcelFileDescriptor {
            check(Binder.getCallingUid() == Process.myUid() && PioneerRootOwner.isOwner(applicationContext))
            require(operation.length in 1..64 && payload.toByteArray().size <= PioneerRootIpc.MAX_REQUEST_BYTES)
            require(if (operation == READY) timeoutMs == 0L else timeoutMs in 1..180_000)
            require(expiresAtMs - SystemClock.elapsedRealtime() in 1..(BOOTSTRAP_MS + timeoutMs))
            val pool = when {
                operation.startsWith("HUD_") || operation == "HOTSPOT_INTENT" -> control
                operation == "TASK" -> permissions
                else -> requests
            }
            val (reader, writer) = ParcelFileDescriptor.createPipe()
            try {
                pool.execute {
                    writer.use {
                        val fd = it.fileDescriptor
                        // Closing the read end (also on client death) cancels the original exchange.
                        val current = { SystemClock.elapsedRealtime() < expiresAtMs && !fd.poll(0, 0) }
                        val frame = runCatching {
                            check(PioneerUsbPolicy.matchesDevice()) { "ROOT_SERVICE_UNSUPPORTED_DEVICE" }
                            check(current()) { "ROOT_IPC_CANCELLED" }
                            val result = if (operation == READY) {
                                ownerIdentity(PioneerRootSession.ready(applicationContext, current))
                            } else {
                                PioneerRootSession.request(applicationContext, operation, JSONObject(payload), timeoutMs, current)
                            }
                            JSONObject().put("result", result)
                        }.getOrElse(::failureFrame)
                        runCatching { writeResult(fd, frame) }
                    }
                }
            } catch (error: Exception) {
                reader.close()
                writer.close()
                throw IllegalStateException("ROOT_OWNER_BUSY", error)
            }
            return reader
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    internal companion object {
        // Process-wide bounds also cover requests finishing after a client unbinds.
        private fun workers(name: String, count: Int) = ThreadPoolExecutor(
            0, count, 15, TimeUnit.SECONDS, SynchronousQueue(),
            { task -> Thread(task, name).apply { isDaemon = true } },
        )
        private val control = workers("root-owner-control", 3)
        private val permissions = workers("root-owner-permission", 3)
        private val requests = workers("root-owner-request", 10)

        internal fun ownerIdentity(status: JSONObject): JSONObject = JSONObject()
            .put("state", status.getString("state")).put("appPid", status.getInt("appPid"))
            .put("appStart", status.getString("appStart"))

        internal fun failureFrame(error: Throwable): JSONObject = JSONObject()
            .put("error", error.message ?: error.javaClass.simpleName)
            .put("unknown", error is PioneerRootIpc.CompletionUnknown)

        private fun writeResult(fd: FileDescriptor, frame: JSONObject) {
            val buffer = ByteArrayOutputStream()
            PioneerRootIpc.write(buffer, frame, PioneerRootIpc.MAX_RESPONSE_BYTES)
            val bytes = buffer.toByteArray()
            val deadline = SystemClock.elapsedRealtime() + 3000
            var offset = 0
            while (offset < bytes.size) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0 || !fd.poll(OsConstants.POLLOUT, remaining.toInt())) return
                // A single writer and chunks no larger than Linux PIPE_BUF keep each write bounded.
                offset += Os.write(fd, bytes, offset, minOf(4096, bytes.size - offset))
            }
        }
    }
}
