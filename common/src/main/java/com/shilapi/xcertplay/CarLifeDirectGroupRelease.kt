package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.app.Application
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock

/** Captures the old session's group before stopConnect and verifies its removal afterwards. */
@SuppressLint("MissingPermission")
internal class CarLifeDirectGroupRelease(private val app: Application, private val main: Handler) {
    internal data class Identity(val name: String, val networkInterface: String, val owner: String?) {
        companion object {
            fun of(group: WifiP2pGroup): Identity? {
                val name = group.networkName?.takeIf { it.isNotBlank() } ?: return null
                val networkInterface = group.`interface`?.takeIf { it.isNotBlank() } ?: return null
                return Identity(name, networkInterface, group.owner?.deviceAddress)
            }
        }
    }

    private val manager = app.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var cancelled = false
    private var captured: Identity? = null
    private var removing = false
    private var absentSince: Long? = null
    private var completion: ((Boolean) -> Unit)? = null
    private var poll: Runnable? = null

    fun capture(connectedDirect: Boolean, expected: Identity?, complete: (Boolean) -> Unit) {
        completion = complete
        try {
            val service = manager ?: return finish(false)
            channel = service.initialize(app, main.looper) { finish(false) }
            val connection = channel ?: return finish(false)
            service.requestGroupInfo(connection) { group ->
                if (cancelled) return@requestGroupInfo
                val identity = group?.let(Identity::of)
                if (group != null && (identity == null || !connectedDirect && identity != expected)) {
                    return@requestGroupInfo finish(false)
                }
                captured = identity
                completion = null
                complete(true)
            }
        } catch (_: RuntimeException) {
            finish(false)
        }
    }

    fun release(complete: (Boolean) -> Unit) {
        if (cancelled) return complete(false)
        completion = complete
        checkGroup()
    }

    private fun checkGroup() {
        if (cancelled) return
        val connection = channel ?: return finish(false)
        try {
            manager!!.requestGroupInfo(connection) { group ->
                if (cancelled) return@requestGroupInfo
                if (group == null) {
                    val now = SystemClock.elapsedRealtime()
                    if (captured == null || absentSince?.let { now - it >= 300L } == true) {
                        return@requestGroupInfo finish(true)
                    }
                    if (absentSince == null) absentSince = now
                    return@requestGroupInfo pollAgain()
                }
                absentSince = null
                if (captured == null || Identity.of(group) != captured) return@requestGroupInfo finish(false)
                if (removing) {
                    pollAgain()
                } else {
                    removing = true
                    manager.removeGroup(connection, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { if (!cancelled) checkGroup() }
                        override fun onFailure(reason: Int) { finish(false) }
                    })
                }
            }
        } catch (_: RuntimeException) {
            finish(false)
        }
    }

    private fun pollAgain() {
        poll = Runnable { checkGroup() }.also { main.postDelayed(it, 150L) }
    }

    private fun finish(success: Boolean) {
        if (cancelled) return
        val complete = completion
        cancel()
        complete?.invoke(success)
    }

    fun cancel() {
        cancelled = true
        completion = null
        poll?.let(main::removeCallbacks)
        poll = null
        if (Build.VERSION.SDK_INT >= 27) runCatching { channel?.close() }
        channel = null
    }
}
