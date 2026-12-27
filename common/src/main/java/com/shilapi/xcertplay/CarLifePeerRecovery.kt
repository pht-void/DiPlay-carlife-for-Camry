package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@SuppressLint("MissingPermission")
internal object CarLifePeerRecovery {
    private const val TAG = "CarLifePeer"
    private val main = Handler(Looper.getMainLooper())
    private val connecting = AtomicBoolean()
    @Volatile private var pending: Runnable? = null
    private var rebuildAt = 0L
    private var peer: Peer? = null

    private data class Peer(
        val manager: WifiP2pManager,
        val channel: WifiP2pManager.Channel,
        val address: String,
        val local: Inet4Address,
        val remote: Inet4Address,
    )

    private fun Any.field(name: String): Any = javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(this)!!

    private fun Any.call(name: String): Any = javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(this)!!

    private fun Any.direct(): Any {
        val transport = (field("transports") as List<*>).single()!!
        check(transport.javaClass.simpleName == "WirlessP2PProtocolTransport")
        return transport
    }

    fun forget() {
        cancel()
        peer = null
    }

    fun remember(sdk: Any, manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        forget()
        runCatching {
            val groupTransport = sdk.field("transport")
            val transport = groupTransport.direct()
            val connector = transport.call("getMWirelessConnector")
            val command = (connector.field("communicators") as Map<*, *>)[1]!!
            val socket = command.field("socket") as Socket
            val local = socket.localAddress as Inet4Address
            val remote = socket.inetAddress as Inet4Address
            if (!remote.isSiteLocalAddress || !local.isSiteLocalAddress) return
            manager.requestGroupInfo(channel) { group ->
                if (!socket.isClosed && group?.isGroupOwner == true && CarLifeSession.connected() &&
                    runCatching { groupTransport.direct() === transport }.getOrDefault(false)) {
                    val address = group.clientList.singleOrNull()?.deviceAddress ?: return@requestGroupInfo
                    if (!CarLifeDirect.validAddress(address)) return@requestGroupInfo
                    peer = Peer(manager, channel, address, local, remote)
                    Log.i(TAG, "Confirmed direct endpoint")
                }
            }
        }.onFailure { Log.w(TAG, "Cannot retain direct endpoint", it) }
    }

    fun cancel() {
        pending?.let(main::removeCallbacks)
        pending = null
    }

    fun waiting() = pending != null && SystemClock.elapsedRealtime() < rebuildAt

    internal fun matches(owner: Boolean, saved: String, clients: List<String>): Boolean =
        owner && CarLifeDirect.validAddress(saved) && saved.equals(clients.singleOrNull(), true)

    fun schedule(sdk: Any, started: Long, eligible: () -> Boolean) {
        cancel()
        val saved = peer ?: return
        val deadline = started + 58_000L
        val now = SystemClock.elapsedRealtime()
        if (now >= deadline) return
        rebuildAt = started + 30_000L
        val task = object : Runnable {
            fun active() = pending === this && SystemClock.elapsedRealtime() < deadline && saved === peer && eligible()
            override fun run() {
                if (pending !== this) return
                if (!active()) return cancel()
                runCatching {
                    saved.manager.requestGroupInfo(saved.channel) { group ->
                        if (!active()) return@requestGroupInfo
                        runCatching {
                            val network = group?.getInterface()
                            if (network == null || !CarLifeDirect.knownGroup(group) || handshaking(sdk) ||
                                !matches(group.isGroupOwner, saved.address, group.clientList.map { it.deviceAddress })) {
                                main.postDelayed(this, 1500L)
                            } else {
                                resume(sdk, saved, network, this, ::active)
                            }
                        }.onFailure { Log.w(TAG, "Cannot check direct peer", it) }
                    }
                }.onFailure { Log.w(TAG, "Group check unavailable", it) }
            }
        }
        pending = task
        main.postDelayed(task, (started + 6500L - now).coerceAtLeast(1500L))
    }

    private fun handshaking(sdk: Any): Boolean = runCatching {
        val setup = sdk.field("transport").direct().call("getMInstantConnectionSetup")
        (setup.field("isProcessing") as AtomicBoolean).get()
    }.getOrDefault(true)

    private fun resume(sdk: Any, saved: Peer, network: String, task: Runnable, active: () -> Boolean) {
        val group = sdk.field("transport")
        val old = group.direct()
        if (!connecting.compareAndSet(false, true)) return
        CarLifeTiming.mark("resume_peer")
        thread(name = "CarLifePeerRecovery") {
            var connector: Any? = null
            val result = runCatching {
                check(NetworkInterface.getByInetAddress(saved.local)?.name == network)
                check(pending === task)
                val candidate = old.javaClass.constructors.single { it.parameterTypes.size == 2 }.newInstance(sdk, group)
                val wireless = candidate.call("getMWirelessConnector")
                connector = wireless
                check(wireless.javaClass.getMethod("startConnect", String::class.java)
                    .invoke(wireless, saved.remote.hostAddress) == true)
                val command = (wireless.field("communicators") as Map<*, *>)[1]!!
                check((command.field("socket") as Socket).localAddress == saved.local)
                candidate
            }
            main.post {
                connecting.set(false)
                val attached = runCatching {
                    val candidate = result.getOrThrow()
                    if (!active() || group.direct() !== old || handshaking(sdk)) return@runCatching false
                    val attach = candidate.javaClass.getMethod("onConnectionAttached")
                    @Suppress("UNCHECKED_CAST")
                    val transports = group.field("transports") as MutableList<Any>
                    group.javaClass.getMethod("stopConnect").invoke(group)
                    retire(sdk, old)
                    if (!active() || transports.isNotEmpty()) return@runCatching false
                    transports.add(candidate)
                    attach.invoke(candidate)
                    true
                }.onFailure { Log.w(TAG, "Peer recovery unavailable: " + (it.cause ?: it).javaClass.simpleName) }
                if (attached.getOrNull() != true) {
                    runCatching { connector?.javaClass?.getMethod("terminate")?.invoke(connector) }
                    if (active() && result.isFailure) main.postDelayed(task, 2000L)
                }
            }
        }
    }

    private fun retire(sdk: Any, old: Any) {
        runCatching {
            val setup = old.call("getMInstantConnectionSetup")
            val discover = setup.call("getBluetoothDeviceDiscover")
            val handler = sdk.javaClass.getMethod("main").invoke(sdk) as Handler
            handler.removeCallbacks(discover.field("discoverRunnable") as Runnable)
            val app = sdk.javaClass.getMethod("getApplicationContext").invoke(sdk) as Context
            for (receiver in listOf(discover, setup.field("wifiDirectManager"))) {
                try {
                    app.unregisterReceiver(receiver as BroadcastReceiver)
                } catch (_: IllegalArgumentException) {
                    Log.d(TAG, "Direct receiver already released")
                }
            }
            Log.i(TAG, "Retired direct discovery")
        }.onFailure { Log.w(TAG, "Direct receiver cleanup unavailable", it) }
    }
}
