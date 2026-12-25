package com.shilapi.xcertplay

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import com.shilapi.xcertplay.hud.CarLifeHudOutput

@Keep
internal object CarLifeNavigation : CarLifeConnectionObserver, CarLifeHudCoordinator {
    private lateinit var app: Context
    @Volatile private var session: Any? = null

    fun install(context: Context) {
        app = context.applicationContext
        CarLifeExternalBridge.setHudCoordinator(this)
        CarLifeExternalBridge.addConnectionObserver(this)
    }

    override fun onConnectionEvent(event: CarLifeConnectionEvent) {
        when (event.phase) {
            CarLifeConnectionPhase.CONNECTED -> CarLifeExternalBridge.publishHudAvailability(true)
            CarLifeConnectionPhase.DISCONNECTED -> release()
            CarLifeConnectionPhase.DETECTED -> Unit
        }
    }

    @Synchronized override fun onHudAvailabilityChanged(available: Boolean) {
        if (!available) release()
        else if (session == null && CarLifeSession.allowed() && !CarPlayBackgroundSession.hasProjection()) {
            CarLifeHudOutput.start(app)
            session = Any()
        }
    }

    @Synchronized fun release() {
        if (session == null) return
        session = null
        CarLifeHudOutput.stop()
    }

    @JvmStatic fun receive(message: Any) {
        val token = session ?: return
        val guidance = runCatching {
            val payload = message.javaClass.getMethod("getProtoPayload").invoke(message) ?: return@runCatching null
            fun read(name: String) = payload.javaClass.getMethod(name).invoke(payload)
            if (read("getAction") != 2 || read("hasNextTurn") != true || read("hasRemainDistance") != true) {
                return@runCatching null
            }
            val distance = read("getRemainDistance") as Int
            val road = (read("getRoadName") as String).trim().take(128)
            if (distance !in 0..1_000_000 || (road == "目的地" && distance == 0)) return@runCatching null
            CarLifeHudGuidance(true, nextRoadName = road, distanceMeters = distance, turnIcon = read("getNextTurn") as Int)
        }.onFailure { Log.w("CarLifeHUD", "Invalid navigation message: ${it.javaClass.simpleName}") }.getOrNull()
        synchronized(this) {
            if (session === token && CarLifeSession.allowed()) {
                CarLifeExternalBridge.publishHudGuidance(guidance ?: CarLifeHudGuidance(false))
            }
        }
    }

    override fun onHudGuidanceChanged(guidance: CarLifeHudGuidance) {
        if (session == null) return
        CarLifeHudOutput.update(guidance.turnIcon.takeIf { guidance.active },
            guidance.nextRoadName.orEmpty(), guidance.distanceMeters)
    }
}
