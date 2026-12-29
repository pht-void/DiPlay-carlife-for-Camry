package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioTrack
import com.shilapi.xcertplay.vehicle.runtime.VehicleAudioRouting

/** One coordinator per CarLife connection, including when the SDK reuses its modules. */
class CarLifeTrackFocus(context: Context) {
    private val routing = VehicleAudioRouting.selected
    private val coordinator = AudioFocusCoordinator(context, enabled = true, audioRouting = routing, carLife = true)

    fun acquire(track: AudioTrack, channel: AudioChannel): Boolean {
        val stream = routing.streamType(channel) ?: return false
        val attributes = AudioAttributes.Builder().setLegacyStreamType(stream).build()
        if (routing.focusStream(attributes) != stream) return false
        coordinator.acquire(track, channel, attributes)
        return coordinator.hasFocusRequest(track)
    }

    fun release(track: AudioTrack) = coordinator.release(track)
    fun recoverMedia() = coordinator.recoverVehicleMedia()
    fun close() = coordinator.close()
}
