package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.util.WeakHashMap

@Keep
@SuppressLint("MissingPermission")
internal object CarLifeDirect {
    private const val TAG = "CarLifeDirect"
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var current: Attempt? = null
    private class RetryWindow(var count: Int = 0, var next: Long = 0)
    private val retries = WeakHashMap<Any, RetryWindow>()
    private val prefs get() = app.getSharedPreferences("carlife_direct", Context.MODE_PRIVATE)

    @Synchronized fun disconnected() {
        retries.clear()
        cancel()
    }

    fun install(context: Context) {
        app = context.applicationContext
    }

    @JvmStatic @Synchronized fun retryBonded(owner: Any, device: BluetoothDevice): Boolean {
        if (CarLifeSession.usbTicket() == null || CarPlayBackgroundSession.hasProjection()) return false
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
            window.next = now + if (window.count >= 6) 15_000 else 5_000
            Log.i(TAG, "Paired phone retry " + window.count)
            true
        }.getOrDefault(false)
    }

    @JvmStatic fun handshake(socket: BluetoothSocket?, channel: WifiP2pManager.Channel?) {
        if (socket == null || channel == null) return
        val ticket = CarLifeSession.usbTicket() ?: return
        main.post {
            if (ticket != CarLifeSession.usbTicket() || current?.socket === socket) return@post
            if (!PioneerCarLife.accepts(socket.remoteDevice.address)) return@post
            val manager = app.getSystemService(WifiP2pManager::class.java) ?: return@post
            cancel()
            val attempt = Attempt(socket, channel, manager, ticket)
            current = attempt
            Log.i(TAG, "Bluetooth handshake, watching Wi-Fi Direct")
            attempt.run()
        }
    }

    fun cancel() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { current?.takeIf { it.ticket != CarLifeSession.usbTicket() }?.let { cancel() } }
            return
        }
        current?.let(main::removeCallbacks)
        current = null
    }

    fun established() {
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
        private var invited = false
        private var refreshed = false
        private var formed = false
        private val elapsed get() = SystemClock.elapsedRealtime() - start

        private fun active() = current === this && ticket == CarLifeSession.usbTicket() &&
            !formed && socket.isConnected && elapsed < 60_000 && !CarPlayBackgroundSession.hasProjection() &&
            !CarLifeUsbAttachActivity.waitingForPermission()

        override fun run() {
            if (!active()) return
            main.postDelayed(this, if (elapsed < 5_000) 500L else 2_500L)
            runCatching {
                manager.requestConnectionInfo(channel) { info ->
                    if (!active()) return@requestConnectionInfo
                    if (info?.groupFormed == true) {
                        formed = true
                        main.removeCallbacks(this)
                        Log.i(TAG, "Group formed, owner=" + info.isGroupOwner)
                    } else {
                        runCatching { manager.requestPeers(channel) { peers ->
                            runCatching { inspect(peers.deviceList) }.onFailure { Log.w(TAG, "Peer check failed", it) }
                        } }.onFailure { Log.w(TAG, "Peer list unavailable", it) }
                    }
                }
            }.onFailure { Log.w(TAG, "Direct channel unavailable", it) }
        }

        private fun inspect(peers: Collection<WifiP2pDevice>) {
            if (!active()) return
            val remote = socket.remoteDevice
            val known = prefs.getString(remote.address, null)
            val peer = peers.singleOrNull { known != null && known.equals(it.deviceAddress, true) }
            Log.i(TAG, "peers=" + peers.size + " states=" + peers.map { it.status } +
                " known=" + (known != null) + " match=" + (peer != null))
            if (invited || peers.any { it.status == WifiP2pDevice.INVITED || it.status == WifiP2pDevice.CONNECTED }) return
            if (elapsed >= 1_500 && peer?.status == WifiP2pDevice.AVAILABLE &&
                remote.bondState == BluetoothDevice.BOND_BONDED && validAddress(peer.deviceAddress)) {
                invited = true
                val config = WifiP2pConfig().apply {
                    deviceAddress = peer.deviceAddress
                    groupOwnerIntent = 14
                }
                manager.connect(channel, config, listener("Invite"))
            } else if (elapsed >= CarLifeStartup.refreshDelay(known != null) && peer == null && !refreshed) {
                refreshed = true
                manager.discoverPeers(channel, listener("Refresh"))
            }
        }

        private fun listener(operation: String) = object : WifiP2pManager.ActionListener {
            override fun onSuccess() { Log.i(TAG, "$operation accepted") }
            override fun onFailure(reason: Int) {
                if (operation == "Invite" && elapsed < 22_500) {
                    main.postDelayed({ if (active()) invited = false }, 22_500 - elapsed)
                }
                Log.w(TAG, "$operation failed code=$reason")
            }
        }
    }
}
