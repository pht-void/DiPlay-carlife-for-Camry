package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import java.util.WeakHashMap
import java.util.UUID

@Keep
@SuppressLint("MissingPermission")
internal object CarLifeDirect {
    private const val TAG = "CarLifeDirect"
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var current: Attempt? = null
    @Volatile private var releasing: Attempt? = null
    private class RetryWindow(var count: Int = 0, var next: Long = 0)
    private val retries = WeakHashMap<Any, RetryWindow>()
    private val invitations = CarLifeInvitePolicy()
    private val bluetoothDialer = CarLifeBluetoothDialer()
    private val bluetoothProgress = CarLifeBluetoothProgress()
    @Volatile private var recoveringInvites = false
    private val programmatic = ThreadLocal<Boolean>()
    private val prefs get() = app.getSharedPreferences("carlife_direct", Context.MODE_PRIVATE)

    @Synchronized fun disconnected() {
        retries.clear()
        cancel()
    }

    fun install(context: Context) {
        app = context.applicationContext
        CarLifeBle.install(app)
        CarLifeDirectDatagram.install(app)
    }

    @Synchronized fun startInvites(manual: Boolean) {
        if (manual) {
            retries.clear()
            recoveringInvites = false
        }
        invitations.start(manual)
        CarLifeBle.begin(manual)
    }

    fun stopInvites() {
        recoveringInvites = false
        invitations.stop()
        CarLifeBle.stop()
    }

    fun recoverInvites() {
        recoveringInvites = true
        invitations.recover(SystemClock.elapsedRealtime())
        CarLifeBle.begin()
    }

    @Synchronized fun bluetoothConnected(address: String) {
        if (!::app.isInitialized || CarLifeSession.usbTicket() == null || CarLifeSession.connected()) return
        val last = prefs.getString("lastPhone", null)
        if ((last == null || last == address) && invitations.bluetoothConnected(SystemClock.elapsedRealtime())) {
            retries.clear()
        }
    }

    fun dispatchSelection(action: () -> Any?): Any? {
        programmatic.set(true)
        return try {
            action()
        } finally {
            programmatic.remove()
        }
    }

    @JvmStatic fun selected(type: Int) {
        if (programmatic.get() == true || !::app.isInitialized || !CarLifeSession.allowed() ||
            CarLifeSession.connected() || ProjectionMode.read(app) != ProjectionMode.CARLIFE) return
        if (type == 2) {
            if (!CarLifeUsbHandoff.ownsRoute()) CarLifeUsbRouter.retry(app)
            return
        }
        if (type != 9 && type != 5) return stopInvites()
        if (CarLifeUsbHandoff.ownsRoute()) return
        val mode = if (type == 9) LifeWireless.DIRECT else LifeWireless.HOTSPOT
        ProjectionMode.saveWireless(app, mode)
        PioneerCarLife.stop()
        CarLifeSession.activate()
        CarLifeSession.selectWireless(mode)
        if (mode == LifeWireless.HOTSPOT) return stopInvites()
        startInvites(manual = true)
    }

    @JvmStatic fun allowInvite(owner: Any, device: BluetoothDevice): Boolean = runCatching {
        if (!invitationAllowed(owner, device)) return false
        val known = prefs.getString("lastPhone", null) == device.address
        if (!known && device.bluetoothClass?.majorDeviceClass != BluetoothClass.Device.Major.PHONE) return false
        val attempt = invitations.take(SystemClock.elapsedRealtime(), known) ?: return false
        Log.i(TAG, "Bluetooth invitation attempt=$attempt")
        true
    }.getOrDefault(false)

    private fun invitationAllowed(owner: Any, device: BluetoothDevice): Boolean = runCatching {
        if (!::app.isInitialized || CarLifeSession.usbTicket() == null || releasing != null ||
            CarLifeSession.connected() || CarLifeSession.currentTransport()?.let { it != CarLifeTransport.WIFI_DIRECT } == true ||
            CarLifeSession.waitingWireless() != LifeWireless.DIRECT ||
            CarPlayBackgroundSession.hasSession() || ProjectionMode.read(app) != ProjectionMode.CARLIFE ||
            PioneerCarLife.managingHotspot() || CarLifeUsbHandoff.ownsRoute() || !PioneerCarLife.accepts(device.address)) return false
        if (!owner.javaClass.getDeclaredField("isReady").apply { isAccessible = true }.getBoolean(owner)) return false
        if (owner.javaClass.getDeclaredField("connectedCommunicator").apply { isAccessible = true }.get(owner) != null) return false
        true
    }.getOrDefault(false)

    @JvmStatic fun connectBluetooth(owner: Any, device: BluetoothDevice, uuid: UUID): BluetoothSocket? {
        val ticket = CarLifeSession.usbTicket() ?: return null
        var started: Long? = null
        var outcome = "rejected"
        try {
            return bluetoothDialer.connect(
                allowed = { ticket == CarLifeSession.usbTicket() && allowInvite(owner, device) },
                valid = { ticket == CarLifeSession.usbTicket() && invitationAllowed(owner, device) },
                create = {
                    started = SystemClock.elapsedRealtime()
                    bluetoothProgress.started(ticket, SystemClock.elapsedRealtime())
                    Log.i(TAG, "RFCOMM dial started")
                    device.createRfcommSocketToServiceRecord(uuid)
                },
                open = { socket -> socket.connect() },
            ).also { outcome = if (it != null) "connected" else "discarded" }
        } catch (failure: Exception) {
            outcome = failure.javaClass.simpleName
            throw failure
        } finally {
            if (started != null) bluetoothProgress.finished(ticket, SystemClock.elapsedRealtime(), outcome == "connected")
            started?.let { Log.i(TAG, "RFCOMM dial result=$outcome durationMs=${SystemClock.elapsedRealtime() - it}") }
        }
    }

    @JvmStatic @Synchronized fun retryBonded(owner: Any, device: BluetoothDevice): Boolean {
        val ticket = CarLifeSession.usbTicket() ?: return false
        if (CarLifeUsbHandoff.ownsRoute() || CarPlayBackgroundSession.hasProjection() || releasing?.ticket == ticket) return false
        val window = retries.getOrPut(owner) { RetryWindow() }
        val now = SystemClock.elapsedRealtime()
        if (now < window.next) return false
        return runCatching {
            if (!PioneerCarLife.accepts(device.address) || device.bondState != BluetoothDevice.BOND_BONDED ||
                device.bluetoothClass?.majorDeviceClass != BluetoothClass.Device.Major.PHONE) return false
            val last = prefs.getString("lastPhone", null)
            if (last != null) {
                if (last != device.address || (window.count >= 6 && !CarLifeLauncher.inForeground())) return false
            } else {
                if (!CarLifeLauncher.inForeground() || window.count >= 3) return false
                val paired = app.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices ?: return false
                if (paired.singleOrNull { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE } != device) return false
            }
            window.count++
            window.next = now + invitations.retryDelay(now, window.count, last == device.address)
            true
        }.getOrDefault(false)
    }

    @JvmStatic fun handshake(socket: BluetoothSocket?, channel: WifiP2pManager.Channel?) {
        if (socket == null || channel == null) return
        val ticket = CarLifeSession.usbTicket() ?: return
        main.post {
            if (CarLifeUsbHandoff.ownsRoute() || ticket != CarLifeSession.usbTicket() || current?.socket === socket || releasing?.ticket == ticket) return@post
            if (!PioneerCarLife.accepts(socket.remoteDevice.address)) return@post
            val manager = app.getSystemService(WifiP2pManager::class.java) ?: return@post
            CarLifeBle.stop()
            cancel()
            val attempt = Attempt(socket, channel, manager, ticket)
            current = attempt
            CarLifeTiming.handshake(socket.remoteDevice.address)
            Log.i(TAG, "Bluetooth handshake, watching Wi-Fi Direct")
            attempt.startWatching()
        }
    }

    fun bluetoothPending(ticket: Long) = bluetoothProgress.pending(ticket, SystemClock.elapsedRealtime())

    fun cancel() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { current?.takeIf { it.ticket != CarLifeSession.usbTicket() }?.let { cancel() } }
            return
        }
        current?.stopWatching()
        current = null
    }

    fun releasingRadio() = releasing != null

    fun negotiating() = current?.negotiating() == true

    fun datagramNegotiating(bluetoothEnded: Boolean) = current?.negotiating(bluetoothEnded) == true

    fun releasePending(sdk: Any): Boolean {
        val attempt = current ?: return false
        if (!attempt.requestedRadio()) return false
        if (!CarLifeHandoff.canRelease(
                sdk.javaClass.getMethod("getConnectionType").invoke(sdk) as Int,
                sdk.javaClass.getMethod("isAttached").invoke(sdk) as Boolean,
                sdk.javaClass.getMethod("isConnected").invoke(sdk) as Boolean,
            )) return false
        cancel()
        releasing = attempt
        try {
            sdk.javaClass.getMethod("stopConnect").invoke(sdk)
        } catch (failure: Exception) {
            releasing = null
            throw failure
        }
        main.postDelayed({
            if (releasing === attempt) {
                Log.w(TAG, "Direct release timed out")
                releasing = null
            }
        }, 2_000L)
        attempt.finishDiscovery()
        return true
    }

    fun activePhone(): String? = runCatching {
        val remote = current?.socket?.remoteDevice ?: return null
        remote.address.takeIf { remote.bondState == BluetoothDevice.BOND_BONDED && validAddress(it) }
    }.getOrNull()

    fun established() {
        recoveringInvites = false
        val attempt = current ?: return
        runCatching {
            val remote = attempt.socket.remoteDevice
            if (remote.bondState != BluetoothDevice.BOND_BONDED) return
            attempt.manager.requestGroupInfo(attempt.channel) { group ->
                if (group == null || !group.isGroupOwner) return@requestGroupInfo
                val peer = group.clientList.singleOrNull() ?: return@requestGroupInfo
                val address = peer.deviceAddress ?: return@requestGroupInfo
                if (!validAddress(address)) return@requestGroupInfo
                prefs.edit().putString(remote.address, address).putString("lastPhone", remote.address).apply()
                Log.i(TAG, "Remembered confirmed direct peer")
            }
        }.onFailure { Log.w(TAG, "Cannot remember peer", it) }
    }

    internal fun validAddress(address: String): Boolean =
        deviceAddressPattern.matches(address) && address != "02:00:00:00:00:00" && address != "00:00:00:00:00:00"

    private val deviceAddressPattern = Regex("(?i)[0-9a-f][02468ace](:[0-9a-f]{2}){5}")

    private class Attempt(
        val socket: BluetoothSocket,
        val channel: WifiP2pManager.Channel,
        val manager: WifiP2pManager,
        val ticket: Long,
    ) : Runnable {
        private val start = SystemClock.elapsedRealtime()
        private var invitedAddress: String? = null
        private var fastPeer: CarLifeStartup.FastPeer? = null
        private var fastInvite = false
        private var fastRefresh = false
        private var inviteAt = 0L
        private var inviteMissingChecks = 0
        private var refreshed = false
        private var discoveryAccepted = false
        private var formed = false
        private var listening = false
        private val endFastWindow = Runnable { stopListening() }
        private val checkChangedPeers = Runnable { query(fresh = true) }
        private val peerChanges = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!listening || !active()) return
                main.removeCallbacks(checkChangedPeers)
                main.postDelayed(checkChangedPeers, 150L)
            }
        }

        fun startWatching() {
            runCatching {
                val remote = socket.remoteDevice
                if (remote.bondState == BluetoothDevice.BOND_BONDED &&
                    remote.address == prefs.getString("lastPhone", null) &&
                    prefs.getString(remote.address, null)?.let(::validAddress) == true) {
                    val filter = IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                    ContextCompat.registerReceiver(app, peerChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                    listening = true
                    fastPeer = CarLifeStartup.FastPeer(allowInvite = !recoveringInvites)
                    main.postDelayed(endFastWindow, 15_000L)
                }
            }.onFailure { Log.w(TAG, "Peer events unavailable", it) }
            run()
        }

        private fun stopListening() {
            if (!listening) return
            listening = false
            main.removeCallbacks(checkChangedPeers)
            main.removeCallbacks(endFastWindow)
            runCatching { app.unregisterReceiver(peerChanges) }
        }

        fun stopWatching() {
            main.removeCallbacks(this)
            stopListening()
        }
        private val elapsed get() = SystemClock.elapsedRealtime() - start

        fun requestedRadio() = !formed && (fastRefresh || refreshed || invitedAddress != null)

        fun negotiating(bluetoothEnded: Boolean = false) = active() || (formed && !bluetoothEnded && elapsed < 75_000L) ||
            (invitedAddress != null && elapsed - inviteAt < 15_000L)

        private val handoff = CarLifeHandoff()

        fun finishDiscovery() {
            if (!discoveryAccepted) return checkRelease()
            runCatching {
                manager.stopPeerDiscovery(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = checkRelease()
                    override fun onFailure(reason: Int) {
                        Log.w(TAG, "Discovery stop failed code=$reason")
                        checkRelease()
                    }
                })
            }.onFailure { checkRelease() }
        }

        private fun checkRelease() {
            if (releasing !== this) return
            runCatching {
                manager.requestPeers(channel) { peers ->
                    if (releasing !== this) return@requestPeers
                    val busy = peers.deviceList.any {
                        it.deviceAddress.equals(invitedAddress, true) &&
                            (it.status == WifiP2pDevice.INVITED || it.status == WifiP2pDevice.CONNECTED)
                    }
                    if (handoff.ready(busy)) {
                        releasing = null
                        Log.i(TAG, "Direct release confirmed")
                    } else main.postDelayed({ checkRelease() }, 150L)
                }
            }.onFailure { Log.w(TAG, "Direct release check unavailable", it) }
        }

        private fun active() = current === this && ticket == CarLifeSession.usbTicket() &&
            !formed && socket.isConnected && elapsed < 60_000 && !CarPlayBackgroundSession.hasProjection() &&
            !CarLifeUsbHandoff.ownsRoute()

        override fun run() {
            if (!active()) return stopWatching()
            main.postDelayed(this, if (fastPeer != null && elapsed < 6_000L) 1_000L else 2_500L)
            query(fresh = false)
        }

        private fun query(fresh: Boolean) {
            if (!active()) return
            runCatching {
                manager.requestConnectionInfo(channel) { info ->
                    if (!active()) return@requestConnectionInfo
                    if (info == null) stopListening()
                    if (info?.groupFormed == true) {
                        formed = true
                        CarLifeTiming.mark("p2p_group")
                        stopWatching()
                        Log.i(TAG, "Group formed, owner=" + info.isGroupOwner)
                    } else {
                        runCatching { manager.requestPeers(channel) { peers ->
                            runCatching { inspect(peers.deviceList, fresh) }.onFailure { Log.w(TAG, "Peer check failed", it) }
                        } }.onFailure { Log.w(TAG, "Peer list unavailable", it) }
                    }
                }
            }.onFailure { Log.w(TAG, "Direct channel unavailable", it) }
        }

        private fun inspect(peers: Collection<WifiP2pDevice>, fresh: Boolean) {
            if (!active()) return
            val remote = socket.remoteDevice
            val known = prefs.getString(remote.address, null)
            val peer = peers.singleOrNull { known != null && known.equals(it.deviceAddress, true) }
            Log.i(TAG, "peers=" + peers.size + " states=" + peers.map { it.status } +
                " known=" + (known != null) + " match=" + (peer != null))
            val busy = peers.any { it.status == WifiP2pDevice.INVITED || it.status == WifiP2pDevice.CONNECTED }
            val fast = fastPeer?.action(elapsed, peer?.status == WifiP2pDevice.AVAILABLE && peers.size == 1,
                busy || peers.size > 1, fastRefresh || refreshed) ?: CarLifeStartup.DirectAction.WAIT
            if (invitedAddress != null && (fresh || fastInvite)) {
                if (busy || elapsed < inviteAt + 8_000L) {
                    inviteMissingChecks = 0
                } else if (++inviteMissingChecks >= 2) {
                    invitedAddress = null
                    inviteMissingChecks = 0
                    Log.w(TAG, "Invite no longer visible, returning to direct discovery")
                }
            }
            if (invitedAddress != null) return
            if (busy) return stopListening()
            val action = if (fast != CarLifeStartup.DirectAction.WAIT) fast
                else CarLifeStartup.directAction(elapsed, peer != null, refreshed)
            if (action == CarLifeStartup.DirectAction.INVITE && peer?.status == WifiP2pDevice.AVAILABLE &&
                remote.bondState == BluetoothDevice.BOND_BONDED && validAddress(peer.deviceAddress)) {
                invitedAddress = peer.deviceAddress
                fastInvite = fast == CarLifeStartup.DirectAction.INVITE
                CarLifeTiming.mark(if (fastInvite) "known_peer_invite" else "legacy_invite")
                inviteAt = elapsed
                inviteMissingChecks = 0
                val config = WifiP2pConfig().apply {
                    deviceAddress = peer.deviceAddress
                    groupOwnerIntent = 14
                }
                manager.connect(channel, config, listener("Invite"))
            } else if (action == CarLifeStartup.DirectAction.REFRESH) {
                if (fast == CarLifeStartup.DirectAction.REFRESH) fastRefresh = true else refreshed = true
                manager.discoverPeers(channel, listener("Refresh"))
            }
        }

        private fun listener(operation: String) = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (operation == "Refresh") discoveryAccepted = true
                Log.i(TAG, "$operation accepted")
            }
            override fun onFailure(reason: Int) {
                if (operation == "Invite" && fastInvite) invitedAddress = null
                Log.w(TAG, "$operation failed code=$reason")
            }
        }
    }
}
