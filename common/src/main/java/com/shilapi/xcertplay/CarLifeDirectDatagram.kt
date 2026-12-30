package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

@Keep
@SuppressLint("MissingPermission")
internal object CarLifeDirectDatagram {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    @Volatile private var current: Listener? = null

    fun groupIdentity(): CarLifeDirectGroupRelease.Identity? =
        current?.takeIf { it.ticket == CarLifeSession.usbTicket() }?.groupIdentity

    fun install(context: Context) {
        app = context.applicationContext
    }

    @JvmStatic fun start(owner: Any, channel: WifiP2pManager.Channel) {
        main.post {
            current?.close()
            current = null
            if (!::app.isInitialized) return@post
            val ticket = CarLifeSession.usbTicket() ?: return@post
            val manager = app.getSystemService(WifiP2pManager::class.java) ?: return@post
            val listener = Listener(owner, channel, manager, ticket)
            current = listener
            listener.start()
        }
    }

    @JvmStatic fun stop(owner: Any) {
        main.post {
            current?.takeIf { it.owner === owner }?.close()
        }
    }

    internal fun accepts(local: InetAddress, prefix: Int, remote: InetAddress, peerName: String, payload: String): Boolean {
        if (local !is Inet4Address || remote !is Inet4Address || prefix !in 1..30 || local == remote || peerName.isBlank()) return false
        val localBytes = local.address
        val remoteBytes = remote.address
        val mask = -1 shl (32 - prefix)
        fun number(bytes: ByteArray) = bytes.fold(0) { result, octet -> (result shl 8) or (octet.toInt() and 255) }
        val remoteNumber = number(remoteBytes)
        val network = number(localBytes) and mask
        if ((remoteNumber and mask) != network || remoteNumber == network || remoteNumber == (network or mask.inv())) return false
        return runCatching {
            JSONObject(payload).optJSONObject("deviceInfo")?.optString("wifiP2pName") == peerName
        }.getOrDefault(false)
    }

    internal class BluetoothProgress(private val owner: Any) {
        @Volatile private var wasActive = false

        fun ended(): Boolean = runCatching {
            val processing = owner.javaClass.getDeclaredField("isProcessing").apply { isAccessible = true }
                .get(owner) as AtomicBoolean
            if (processing.get()) {
                wasActive = true
                false
            } else {
                val communicator = owner.javaClass.getDeclaredField("communicator").apply { isAccessible = true }
                wasActive && communicator.get(owner) == null && !processing.get()
            }
        }.getOrDefault(false)
    }

    private class Listener(
        val owner: Any,
        val channel: WifiP2pManager.Channel,
        val manager: WifiP2pManager,
        val ticket: Long,
    ) : Runnable {
        @Volatile private var socket: DatagramSocket? = null
        @Volatile private var validUntil = 0L
        @Volatile private var closed = false
        private var address: InetAddress? = null
        private var peer: String? = null
        private var nextDiscovery = SystemClock.elapsedRealtime() + 30_000L
        private var listening = false
        private var snapshotState: String? = null
        var groupIdentity: CarLifeDirectGroupRelease.Identity? = null
            private set
        private var querySerial = 0L
        private var queryUntil = 0L
        private val bluetooth = BluetoothProgress(owner)
        private val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!eligible()) return
                main.removeCallbacks(this@Listener)
                main.post(this@Listener)
            }
        }

        fun start() {
            runCatching {
                val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION).apply {
                    addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                }
                ContextCompat.registerReceiver(app, changes, filter, ContextCompat.RECEIVER_EXPORTED)
                listening = true
            }.onFailure { Log.w("CarLifeDirect", "P2P datagram events unavailable; using polling", it) }
            run()
        }

        private fun eligible() = !closed && current === this && ticket == CarLifeSession.usbTicket() &&
            CarLifeSession.waitingWireless() == LifeWireless.DIRECT && CarLifeLauncher.directRecoveryAllowed()

        fun close() {
            closed = true
            validUntil = 0L
            main.removeCallbacks(this)
            if (listening) {
                listening = false
                runCatching { app.unregisterReceiver(changes) }
            }
            socket?.close()
            socket = null
        }

        override fun run() {
            if (!eligible()) return close()
            bluetooth.ended()
            main.removeCallbacks(this)
            main.postDelayed(this, 1000L)
            val now = SystemClock.elapsedRealtime()
            if (now < queryUntil) return
            val serial = ++querySerial
            queryUntil = now + 2000L
            runCatching {
                manager.requestGroupInfo(channel) { group ->
                    if (serial != querySerial || !eligible()) return@requestGroupInfo
                    queryUntil = 0L
                    val client = group?.clientList?.singleOrNull()
                    groupIdentity = group?.let(CarLifeDirectGroupRelease.Identity::of)
                    val network = group?.`interface`?.let { NetworkInterface.getByName(it) }
                    val local = network?.interfaceAddresses?.singleOrNull { it.address is Inet4Address }
                    val peerName = client?.deviceName
                    val state = "owner=${group?.isGroupOwner} clients=${group?.clientList?.size ?: 0} " +
                        "interface=${network != null} ipv4=${local != null} peerName=${!peerName.isNullOrBlank()}"
                    if (snapshotState != state) {
                        snapshotState = state
                        Log.i("CarLifeDirect", "P2P datagram readiness $state")
                    }
                    if (group?.isGroupOwner != true || client == null || local == null || peerName.isNullOrBlank()) {
                        validUntil = 0L
                        if (group == null) renewDiscovery()
                        return@requestGroupInfo
                    }
                    if (socket != null && (address != local.address || peer != peerName)) {
                        socket?.close()
                        socket = null
                    }
                    address = local.address
                    peer = peerName
                    validUntil = SystemClock.elapsedRealtime() + 2500L
                    if (socket == null) listen(local.address, local.networkPrefixLength.toInt(), peerName)
                }
            }.onFailure {
                if (serial == querySerial) {
                    queryUntil = 0L
                    validUntil = 0L
                }
            }
        }

        private fun renewDiscovery() {
            if (SystemClock.elapsedRealtime() < nextDiscovery || CarLifeDirect.negotiating()) return
            nextDiscovery = SystemClock.elapsedRealtime() + 30_000L
            manager.requestPeers(channel) { peers ->
                if (!eligible() || CarLifeDirect.negotiating() || peers.deviceList.any {
                    it.status == WifiP2pDevice.INVITED || it.status == WifiP2pDevice.CONNECTED
                }) return@requestPeers
                manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { Log.i("CarLifeDirect", "Renewed idle direct peer discovery") }
                    override fun onFailure(reason: Int) { Log.i("CarLifeDirect", "Direct discovery deferred reason=$reason") }
                })
            }
        }

        private fun listen(local: InetAddress, prefix: Int, peerName: String) {
            val receiver = runCatching { DatagramSocket(null).apply {
                soTimeout = 1000
                bind(InetSocketAddress(local, 8999))
            } }.onFailure { Log.w("CarLifeDirect", "P2P datagram listener unavailable", it) }.getOrNull() ?: return
            socket = receiver
            Log.i("CarLifeDirect", "P2P phone datagram listener ready")
            Thread({
                try {
                    val bytes = ByteArray(4096)
                    var lastAttempt = 0L
                    while (!closed && socket === receiver) {
                        val packet = DatagramPacket(bytes, bytes.size)
                        try { receiver.receive(packet) } catch (_: SocketTimeoutException) { continue }
                        val now = SystemClock.elapsedRealtime()
                        if (now >= validUntil || now - lastAttempt < 5000L) continue
                        val payload = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        if (!accepts(local, prefix, packet.address, peerName, payload)) continue
                        val allowed = FutureTask {
                            when {
                                !eligible() || socket !== receiver || SystemClock.elapsedRealtime() >= validUntil ||
                                    !CarLifeSession.idle() -> 0
                                !CarLifeDirect.negotiating() -> 1
                                bluetooth.ended() && !CarLifeDirect.datagramNegotiating(bluetoothEnded = true) -> 2
                                else -> 0
                            }
                        }
                        main.post(allowed)
                        val ready = runCatching { allowed.get(1500L, TimeUnit.MILLISECONDS) }.getOrDefault(0)
                        allowed.cancel(false)
                        if (ready == 0 || closed || current !== this || socket !== receiver ||
                            ticket != CarLifeSession.usbTicket() || SystemClock.elapsedRealtime() >= validUntil) continue
                        if (!eligible() || !CarLifeSession.idle()) continue
                        if (ready == 2 && !bluetooth.ended()) continue
                        lastAttempt = SystemClock.elapsedRealtime()
                        runCatching {
                            val callback = owner.javaClass.getDeclaredField("callback").apply { isAccessible = true }.get(owner)
                            val method = callback.javaClass.getMethod("onDeviceConnected", String::class.java).apply { isAccessible = true }
                            if (ready == 2) Log.i("CarLifeDirect", "Bluetooth processing ended; resuming validated P2P discovery")
                            Log.i("CarLifeDirect", "P2P phone datagram accepted; using existing direct connector")
                            CarLifeTiming.mark("phone_datagram")
                            method.invoke(callback, packet.address.hostAddress)
                        }.onFailure { Log.w("CarLifeDirect", "P2P datagram connector failed", it) }
                    }
                } catch (failure: Exception) {
                    if (!closed && socket === receiver) Log.w("CarLifeDirect", "P2P datagram receiver stopped", failure)
                } finally {
                    receiver.close()
                    main.post { if (socket === receiver) socket = null }
                }
            }, "CarLifeP2pDatagram").apply { isDaemon = true }.start()
        }
    }
}
