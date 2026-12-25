package com.shilapi.xcertplay

import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

enum class CarLifeTransport {
    USB,
    WIFI_DIRECT,
    WIFI_HOTSPOT,
}

enum class CarLifeConnectionPhase {
    DETECTED,
    CONNECTED,
    DISCONNECTED,
}

data class CarLifeConnectionEvent(
    val transport: CarLifeTransport,
    val phase: CarLifeConnectionPhase,
    val peerName: String? = null,
    val detail: String? = null,
)

fun interface CarLifeConnectionObserver {
    fun onConnectionEvent(event: CarLifeConnectionEvent)
}

enum class CarLifeAudioStream {
    MEDIA,
    NAVIGATION,
    VOICE,
}

/**
 * Optional adapter for coordinating CarLife audio with the head unit's media stack.
 * Implementations must return promptly; audio and IPC work belongs on their own workers.
 */
interface CarLifeAudioCoordinator {
    fun onCarLifeAudioChanged(stream: CarLifeAudioStream, active: Boolean) {}

    fun onCarLifeAudioFocusChanged(stream: CarLifeAudioStream, hasFocus: Boolean) {}
}

data class CarLifeHudGuidance(
    val active: Boolean,
    val maneuver: String? = null,
    val distanceMeters: Int? = null,
    val turnIcon: Int? = null,
    val nextRoadName: String? = null,
)

/** Optional adapter between CarLife navigation and the head unit HUD pipeline. */
interface CarLifeHudCoordinator {
    fun onHudAvailabilityChanged(available: Boolean) {}

    fun onHudGuidanceChanged(guidance: CarLifeHudGuidance) {}
}

/**
 * Extension points used by CarLife transport, audio, and HUD integrations.
 * Publishers are synchronous and isolate listener failures so a coordinator cannot break CarLife.
 */
object CarLifeExternalBridge {
    private const val TAG = "CarLifeExternalBridge"

    private val connectionObservers = CopyOnWriteArraySet<CarLifeConnectionObserver>()

    @Volatile
    private var audioCoordinator: CarLifeAudioCoordinator? = null

    @Volatile
    private var hudCoordinator: CarLifeHudCoordinator? = null

    fun addConnectionObserver(observer: CarLifeConnectionObserver): Boolean =
        connectionObservers.add(observer)

    fun removeConnectionObserver(observer: CarLifeConnectionObserver): Boolean =
        connectionObservers.remove(observer)

    fun setAudioCoordinator(coordinator: CarLifeAudioCoordinator?) {
        audioCoordinator = coordinator
    }

    fun setHudCoordinator(coordinator: CarLifeHudCoordinator?) {
        hudCoordinator = coordinator
    }

    fun publishConnection(event: CarLifeConnectionEvent) {
        for (observer in connectionObservers) {
            runCatching { observer.onConnectionEvent(event) }
                .onFailure { Log.w(TAG, "CarLife connection observer failed", it) }
        }
    }

    fun publishAudioChanged(stream: CarLifeAudioStream, active: Boolean) {
        runCatching { audioCoordinator?.onCarLifeAudioChanged(stream, active) }
            .onFailure { Log.w(TAG, "CarLife audio coordinator failed", it) }
    }

    fun publishAudioFocusChanged(stream: CarLifeAudioStream, hasFocus: Boolean) {
        runCatching { audioCoordinator?.onCarLifeAudioFocusChanged(stream, hasFocus) }
            .onFailure { Log.w(TAG, "CarLife audio focus coordinator failed", it) }
    }

    fun publishHudAvailability(available: Boolean) {
        runCatching { hudCoordinator?.onHudAvailabilityChanged(available) }
            .onFailure { Log.w(TAG, "CarLife HUD coordinator failed", it) }
    }

    fun publishHudGuidance(guidance: CarLifeHudGuidance) {
        runCatching { hudCoordinator?.onHudGuidanceChanged(guidance) }
            .onFailure { Log.w(TAG, "CarLife HUD coordinator failed", it) }
    }
}
