package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject

@Keep
@SuppressLint("MissingPermission")
internal object CarLifeDirectDatagram {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    @Volatile private var current: Listener? = null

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
            listener.run()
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

        private fun eligible() = !closed && current === this && ticket == CarLifeSession.usbTicket() &&
            CarLifeSession.waitingWireless() == LifeWireless.DIRECT && CarLifeLauncher.directRecoveryAllowed()

        fun close() {
            closed = true
            validUntil = 0L
            main.removeCallbacks(this)
            socket?.close()
            socket = null
        }

        override fun run() {
            if (!eligible()) return close()
            main.postDelayed(this, 1000L)
            runCatching {
                manager.requestGroupInfo(channel) { group ->
                    if (!eligible()) return@requestGroupInfo
                    val client = group?.clientList?.singleOrNull()
                    val network = group?.`interface`?.let { NetworkInterface.getByName(it) }
                    val local = network?.interfaceAddresses?.singleOrNull { it.address is Inet4Address }
                    val peerName = client?.deviceName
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
            }.onFailure { validUntil = 0L }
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
                        lastAttempt = now
                        val allowed = FutureTask {
                            eligible() && socket === receiver && SystemClock.elapsedRealtime() < validUntil &&
                                CarLifeSession.idle() && !CarLifeDirect.negotiating()
                        }
                        main.post(allowed)
                        val ready = runCatching { allowed.get(1500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                        allowed.cancel(false)
                        if (!ready || closed || current !== this || socket !== receiver ||
                            ticket != CarLifeSession.usbTicket() || SystemClock.elapsedRealtime() >= validUntil) continue
                        runCatching {
                            val callback = owner.javaClass.getDeclaredField("callback").apply { isAccessible = true }.get(owner)
                            val method = callback.javaClass.getMethod("onDeviceConnected", String::class.java).apply { isAccessible = true }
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
