package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import android.widget.CheckBox
import androidx.annotation.Keep
import androidx.core.content.edit
import com.shilapi.xcertplay.CarLifeUsbState.Stage
import com.shilapi.xcertplay.host.R
import java.util.concurrent.Executors

/** Main-thread owner of enumeration, permissions and the SDK handshake for one cable insertion. */
internal class CarLifeUsbHandoff private constructor(
    private val app: Application,
    private val manager: UsbManager,
    @Volatile private var device: UsbDevice,
) {
    private val state = CarLifeUsbState()
    private var permission: CarLifeUsbPermission? = null
    private var dialog: AlertDialog? = null
    private var timeout: Runnable? = null
    private var removal: Runnable? = null
    private var detached = false
    private var replacement: UsbDevice? = null
    private var originalMode: LifeWireless? = null
    private var previousAccessories = emptySet<String>()
    private var confirmPair: String? = null
    private var confirmSession: Long? = null
    private var acceptedPair: String? = null
    private var resetOnRetry = false
    private var resetting = false
    private val originalVendor = device.vendorId
    private val originalProduct = device.productId
    private val pairs get() = app.getSharedPreferences("carlife_usb_pairs", Context.MODE_PRIVATE)

    private fun active(token: Long) = current === this && state.token == token

    private fun enter(stage: Stage, expired: () -> Unit = { fail("timeout") }): Long {
        timeout?.let(main::removeCallbacks)
        permission?.cancel()
        permission = null
        dialog?.dismiss()
        dialog = null
        if (stage != Stage.ENUMERATE) resetting = false
        val token = state.enter(stage)
        record("stage=$stage")
        CarLifeModeSwitch.refresh()
        if (stage.timeoutMs > 0 && stage != Stage.RELEASE) {
            timeout = Runnable { if (active(token)) expired() }.also { main.postDelayed(it, stage.timeoutMs) }
        }
        return token
    }

    private fun validMode() = ProjectionMode.read(app) == ProjectionMode.CARLIFE &&
        !CarPlayBackgroundSession.hasProjection() && Disclaimer.acceptedForCurrentVersion(app)

    private fun preflight() {
        if (!validMode()) return cancel()
        val live = manager.live(device) ?: return fail("device_absent", false)
        authorize(live) { probe(live) }
    }

    private fun authorize(node: UsbDevice, granted: () -> Unit) {
        if (runCatching { manager.hasPermission(node) }.getOrDefault(false)) return granted()
        val token = enter(Stage.PERMISSION)
        val request = CarLifeUsbPermission(app, manager, node) { outcome ->
            if (!active(token)) return@CarLifeUsbPermission
            when (outcome) {
                CarLifeUsbPermission.Result.GRANTED -> granted()
                CarLifeUsbPermission.Result.DENIED -> fail("permission_denied", false)
                CarLifeUsbPermission.Result.FAILED -> fail("permission_failed")
            }
        }
        permission = request
        request.start(worker)
    }

    private fun probe(node: UsbDevice) {
        val token = enter(Stage.PROBE)
        worker.execute {
            val capable = runCatching {
                if (!active(token) || manager.live(node) == null || !manager.hasPermission(node)) return@runCatching false
                val connection = manager.openDevice(node) ?: return@runCatching false
                try {
                    // GET_PROTOCOL is read-only. Claiming the interface and START happen after release.
                    val version = ByteArray(2)
                    node.isCarLifeAccessory() ||
                        (connection.controlTransfer(0xc0, 51, 0, 0, version, 2, 1000) == 2 &&
                            (version[0].toInt() != 0 || version[1].toInt() != 0))
                } finally {
                    connection.close()
                }
            }.getOrDefault(false)
            val serial = if (capable) runCatching { node.serialNumber }.getOrNull() else null
            main.post {
                if (!active(token)) return@post
                if (!capable) return@post fail("preflight_failed")
                if (state.ownsRoute) return@post startAccessory()
                val pair = CarLifeUsbState.pair(CarLifeSession.wirelessIdentity(), node.vendorId, serial)
                if (CarLifeUsbState.requiresConfirmation(CarLifeSession.connected(), pair,
                        pair != null && pairs.getBoolean(pair, false))) {
                    confirmSession = CarLifeSession.usbTicket()
                    confirmPair = pair
                    enter(Stage.CONFIRM)
                    CarLifeLauncher.confirmUsb()
                } else takeOver()
            }
        }
    }

    private fun confirm(activity: Activity) {
        if (state.stage != Stage.CONFIRM || dialog != null || activity.isFinishing || activity.isDestroyed) return
        val token = state.token
        val remember = CheckBox(activity).apply { setText(R.string.carlife_usb_remember) }
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.carlife_usb_switch)
            .setMessage(R.string.carlife_usb_question)
            .setPositiveButton(R.string.carlife_usb_switch) { _, _ ->
                if (!active(token)) return@setPositiveButton
                if (confirmSession != CarLifeSession.usbTicket()) return@setPositiveButton preflight()
                if (remember.isChecked) acceptedPair = confirmPair
                takeOver()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> if (active(token)) fail("cancelled", false) }
            .setOnCancelListener { if (active(token)) fail("cancelled", false) }
        if (confirmPair != null) builder.setView(remember)
        runCatching {
            dialog = builder.create().apply {
                setOwnerActivity(activity)
                show()
            }
        }.onFailure { fail("confirmation_unavailable", false) }
    }

    private fun takeOver() {
        if (!validMode()) return cancel()
        if (manager.live(device) == null || !runCatching { manager.hasPermission(device) }.getOrDefault(false)) {
            return fail("preflight_expired", false)
        }
        originalMode = when (CarLifeSession.currentTransport()) {
            CarLifeTransport.WIFI_DIRECT -> LifeWireless.DIRECT
            CarLifeTransport.WIFI_HOTSPOT -> LifeWireless.HOTSPOT
            else -> originalMode ?: CarLifeSession.waitingWireless() ?: ProjectionMode.wireless(app)
        }
        release { startAccessory() }
    }

    private fun release(complete: () -> Unit) {
        val token = enter(Stage.RELEASE)
        CarLifeLauncher.releaseThen(usbHandoff = true, failed = {
            if (active(token)) {
                if (CarLifeSession.retainWirelessIfConnected()) {
                    record("release_failed_wireless_active")
                    enter(Stage.PAUSED)
                } else fail("release_failed")
            }
        }) {
            if (active(token)) {
                if (detached) recover() else complete()
            }
        }
    }

    private fun startAccessory() {
        if (!validMode()) return cancel()
        val node = manager.live(device) ?: return fail("node_lost")
        if (node.isCarLifeAccessory()) return authorize(node, ::handshake)
        previousAccessories = accessories()?.map { it.deviceName }?.toSet() ?: return fail("list_failed")
        val token = enter(Stage.ENUMERATE)
        worker.execute {
            val started = runCatching {
                if (!active(token) || manager.live(node) == null || !manager.hasPermission(node)) return@runCatching false
                val connection = manager.openDevice(node) ?: return@runCatching false
                try {
                    val type = Class.forName("com.baidu.carlife.sdk.receiver.transport.aoa.UsbAccessoryStarter")
                    val starter = type.getConstructor(UsbDevice::class.java, UsbDeviceConnection::class.java)
                        .newInstance(node, connection)
                    if (!active(token)) return@runCatching false
                    // The SDK returns false for all normal nodes. Only a new accessory proves success.
                    type.getMethod("openAccessory").invoke(starter)
                    true
                } finally {
                    connection.close()
                }
            }.getOrDefault(false)
            main.post {
                if (!active(token)) return@post
                if (!started) fail("aoa_start_failed") else pollAccessory(token)
            }
        }
    }

    private fun accessories() = runCatching {
        manager.deviceList.values.filter {
            it.isCarLifeAccessory() && CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.CARLIFE
        }
    }.getOrNull()

    private fun pollAccessory(token: Long) {
        if (!active(token)) return
        val candidates = accessories()?.filterNot { it.deviceName in previousAccessories }.orEmpty()
        if (candidates.size > 1) return fail("ambiguous_accessory", false)
        val accessory = candidates.singleOrNull()
        if (accessory == null || manager.live(device) != null) {
            main.postDelayed({ pollAccessory(token) }, 150L)
            return
        }
        replacement = null
        device = accessory
        authorize(accessory, ::handshake)
    }

    private fun handshake() {
        if (!validMode()) return cancel()
        if (manager.live(device) == null || !runCatching { manager.hasPermission(device) }.getOrDefault(false)) {
            return fail("accessory_unavailable")
        }
        enter(Stage.HANDSHAKE)
        CarLifeSession.usbHandoff = false
        CarLifeLauncher.open(app, usb = true)
    }

    private fun fail(reason: String, recoverable: Boolean = true) {
        record("failed=${state.stage} reason=$reason")
        if (state.stage == Stage.HANDSHAKE || state.stage == Stage.CONNECTED) resetOnRetry = true
        if (state.stage == Stage.ENUMERATE && replacement != null && manager.live(device) == null) {
            detached = true
            return recover()
        }
        when (state.failure(recoverable)) {
            Stage.RETRY -> enter(Stage.RETRY) {
                if (!validMode()) return@enter cancel()
                if (state.ownsRoute) {
                    release {
                        // A late AOA node still belongs to this insertion.
                        if (!device.isCarLifeAccessory() && manager.live(device) == null) {
                            val late = accessories()?.filterNot { it.deviceName in previousAccessories }?.singleOrNull()
                            if (late != null) device = late
                        }
                        if (resetOnRetry) resetAccessory() else preflight()
                    }
                } else preflight()
            }
            Stage.RECOVER -> recover()
            else -> {
                enter(Stage.PAUSED)
                if (!CarLifeSession.connected() && CarLifeSession.currentTransport() == null && validMode()) {
                    val mode = originalMode
                    if (mode != null) CarLifeLauncher.restoreWireless(app, mode)
                    else CarLifeLauncher.startSelected(app)
                }
            }
        }
    }

    /** A hard reset belongs to the bounded retry, never to ordinary SDK close/terminate. */
    private fun resetAccessory() {
        resetOnRetry = false
        val node = manager.live(device) ?: return fail("reset_device_absent")
        val previous = runCatching { manager.deviceList.keys.toSet() }.getOrElse { return fail("list_failed") }
        val token = enter(Stage.ENUMERATE)
        resetting = true
        worker.execute {
            val reset = runCatching {
                if (Build.VERSION.SDK_INT < 26 || !active(token) || !manager.hasPermission(node)) return@runCatching false
                val connection = manager.openDevice(node) ?: return@runCatching false
                try {
                    record("reset=requested")
                    UsbDeviceConnection::class.java.getMethod("resetDevice").invoke(connection) == true
                } finally {
                    connection.close()
                }
            }.getOrDefault(false)
            main.post {
                if (!active(token)) return@post
                if (!reset) {
                    resetting = false
                    record("reset=unavailable")
                    preflight()
                } else pollReset(token, previous, SystemClock.elapsedRealtime() + 500L)
            }
        }
    }

    private fun replacementCandidate(node: UsbDevice) =
        node.isCarLifeAccessory() || node.vendorId == originalVendor && node.productId == originalProduct

    private fun pollReset(token: Long, previous: Set<String>, readyAt: Long) {
        if (!active(token)) return
        val nodes = runCatching { manager.deviceList.values.toList() }.getOrElse { return fail("list_failed") }
        val next = nodes.singleOrNull { it.sameNode(device) } ?: nodes.singleOrNull {
            it.deviceName !in previous && replacementCandidate(it) &&
                CarLifeUsbMatcher.classify(it) == CarLifeUsbMatcher.Result.CARLIFE
        }
        if (next == null || SystemClock.elapsedRealtime() < readyAt) {
            main.postDelayed({ pollReset(token, previous, readyAt) }, 150L)
            return
        }
        removal?.let(main::removeCallbacks)
        removal = null
        device = next
        replacement = null
        detached = false
        resetting = false
        record("reset=ready")
        preflight()
    }

    private fun recover() {
        val token = enter(Stage.RECOVER)
        fun finish() {
            if (!active(token)) return
            CarLifeSession.usbHandoff = false
            enter(Stage.PAUSED)
            if (detached) finishRemoval()
            if (validMode() && CarLifeSession.idle() && DiPlayPreferences.autoConnect(app)) {
                CarLifeLauncher.restoreWireless(app, originalMode ?: ProjectionMode.wireless(app))
            }
        }
        CarLifeLauncher.releaseThen(usbHandoff = true, failed = {
            if (active(token)) {
                record("cleanup_failed")
                CarLifeSession.retainWirelessIfConnected()
                finish()
            }
        }, complete = ::finish)
    }

    // A replacement inside the grace period cannot prove a new physical insertion. Keep its budget.
    private fun finishRemoval() {
        val next = replacement?.let(manager::live)
        if (next != null && replacementCandidate(next)) {
            device = next
            replacement = null
            detached = false
            return
        }
        cancel()
    }

    private fun removed() {
        if (state.stage == Stage.ENUMERATE || removal != null) return
        removal = Runnable {
            removal = null
            if (current !== this || state.stage == Stage.ENUMERATE) return@Runnable
            val present = runCatching { manager.deviceList[device.deviceName]?.let(device::sameNode) == true }
                .getOrNull() ?: return@Runnable removed()
            if (present) {
                replacement = null
                if ((state.stage == Stage.CONNECTED || state.stage == Stage.HANDSHAKE) &&
                    !CarLifeSession.connected()) fail("usb_link_lost")
                return@Runnable
            }
            val next = replacement?.let(manager::live)?.takeIf(::replacementCandidate)
            if (state.ownsRoute && next != null) {
                device = next
                replacement = null
                record("reenumerated=same_insertion")
                return@Runnable fail("usb_node_replaced")
            }
            record("detached")
            detached = true
            when {
                state.stage == Stage.RELEASE || state.stage == Stage.RECOVER -> Unit
                state.ownsRoute -> recover()
                else -> {
                    val pendingStartup = state.stage != Stage.PAUSED
                    finishRemoval()
                    if (pendingStartup && validMode() &&
                        !CarLifeSession.connected() && CarLifeSession.currentTransport() == null) {
                        CarLifeLauncher.startSelected(app)
                    }
                }
            }
        }.also { main.postDelayed(it, CarLifeUsbState.DETACH_MS) }
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val worker = Executors.newSingleThreadExecutor { Thread(it, "carlife-usb") }
        @Volatile private var current: CarLifeUsbHandoff? = null
        private fun record(message: String) = ProjectionDiagnostics.record("usb", message)

        fun ownsRoute() = current?.state?.ownsRoute == true
        fun paused() = current?.state?.stage == Stage.PAUSED
        fun handshaking() = current?.state?.stage == Stage.HANDSHAKE
        fun stage() = current?.state?.stage

        fun attach(context: Context, node: UsbDevice, manual: Boolean = false): Boolean {
            val app = context.applicationContext as? Application ?: return false
            val manager = app.getSystemService(UsbManager::class.java) ?: return false
            val old = current
            if (old != null) {
                if (old.resetting) return true
                val expected = old.state.expectedAccessory(!old.device.isCarLifeAccessory() && node.isCarLifeAccessory())
                if (!paused() || !manual && old.removal != null) {
                    if (!expected && !old.device.sameNode(node) &&
                        (old.detached || old.removal != null || manager.live(old.device) == null)) {
                        old.replacement = node
                        if (!old.detached) old.removed()
                    }
                    return old.state.blocksStartup(manual, CarLifeSession.recoveringWireless())
                }
                if (!manual) {
                    if (old.device.sameNode(node) || manager.live(old.device) != null) return false
                    if (expected) {
                        old.device = node
                        return false
                    }
                }
            }
            if (!manual && CarLifeSession.manuallyDisconnected()) return false
            val attempt = CarLifeUsbHandoff(app, manager, node)
            if (!attempt.validMode()) return false
            current = attempt
            attempt.enter(Stage.DEBOUNCE) { attempt.preflight() }
            CarLifeExternalBridge.publishConnection(CarLifeConnectionEvent(
                CarLifeTransport.USB, CarLifeConnectionPhase.DETECTED,
                peerName = node.productName,
                detail = "${node.vendorId.toString(16)}:${node.productId.toString(16)}",
            ))
            return attempt.state.blocksStartup(manual, CarLifeSession.recoveringWireless())
        }

        fun detach(node: UsbDevice) {
            current?.takeIf { it.device.sameNode(node) }?.removed()
        }

        fun showConfirmation(activity: Activity) { current?.confirm(activity) }

        fun destroyed(activity: Activity) {
            val attempt = current ?: return
            if (attempt.dialog?.ownerActivity === activity) {
                attempt.dialog?.dismiss()
                attempt.dialog = null
            }
        }

        fun connected() {
            val attempt = current ?: return
            if (!handshaking()) return
            attempt.enter(Stage.CONNECTED)
            attempt.acceptedPair?.let { key -> attempt.pairs.edit { putBoolean(key, true) } }
        }

        fun lost() {
            val attempt = current ?: return
            if (attempt.state.stage == Stage.CONNECTED || handshaking()) attempt.removed()
        }

        fun failed(reason: String, recoverable: Boolean = true) {
            if (handshaking()) current?.fail(reason, recoverable)
        }

        fun cancel(pause: Boolean = false) {
            val attempt = current ?: return
            attempt.enter(Stage.PAUSED)
            attempt.replacement = null
            if (!pause) {
                attempt.removal?.let(main::removeCallbacks)
                current = null
            }
        }

        @JvmStatic @Keep fun scannerDevice(scanner: Any): UsbDevice? {
            val attempt = current ?: return null
            if (!handshaking() || !CarLifeSession.ownsScanner(scanner)) return null
            val live = attempt.manager.live(attempt.device) ?: return null
            return live.takeIf { it.isCarLifeAccessory() && runCatching { attempt.manager.hasPermission(it) }.getOrDefault(false) }
        }
    }
}
