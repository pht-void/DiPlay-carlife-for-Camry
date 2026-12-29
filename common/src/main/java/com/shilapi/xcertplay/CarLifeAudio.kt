package com.shilapi.xcertplay

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.Keep
import com.shilapi.xcertplay.media.AudioChannel
import com.shilapi.xcertplay.media.CarLifeTrackFocus
import com.shilapi.xcertplay.vehicle.api.MediaCommand
import com.shilapi.xcertplay.vehicle.api.NowPlayingSnapshot
import com.shilapi.xcertplay.vehicle.runtime.VehicleAudioRouting
import com.shilapi.xcertplay.vehicle.runtime.VehicleMediaRuntime
import java.util.concurrent.Executors

@Keep
internal object CarLifeAudio : CarLifeAudioCoordinator, CarLifeConnectionObserver {
    private const val TAG = "CarLifeAudio"
    private val main = Handler(Looper.getMainLooper())
    private val routing = Executors.newSingleThreadExecutor { Thread(it, "carlife-source") }
    private lateinit var app: Context
    private var runtime: VehicleMediaRuntime? = null
    private var focusOwner: CarLifeTrackFocus? = null
    private val created = java.util.WeakHashMap<AudioTrack, Int>()
    private val playing = mutableMapOf<Int, AudioTrack>()
    private val managed = mutableSetOf<Int>()
    @Volatile private var owner: Any? = null
    @Volatile private var calling = false
    @Volatile private var voice = false
    @Volatile private var media = false
    private var track = NowPlayingSnapshot()

    fun install(context: Context) {
        app = context.applicationContext
        CarLifeExternalBridge.setAudioCoordinator(this)
        CarLifeExternalBridge.addConnectionObserver(this)
    }

    @Synchronized override fun onConnectionEvent(event: CarLifeConnectionEvent) {
        when (event.phase) {
            CarLifeConnectionPhase.DISCONNECTED -> release()
            CarLifeConnectionPhase.DETECTED -> return
            CarLifeConnectionPhase.CONNECTED -> {
                if (owner != null || !CarLifeSession.allowed() || CarPlayBackgroundSession.hasProjection()) return
                val token = Any()
                val next = VehicleMediaRuntime.create(app, { command -> send(token, command) }, { Log.i(TAG, it) })
                focusOwner = next?.let { CarLifeTrackFocus(app) }
                owner = token
                runtime = next
                next?.sessionChanged(token, true)
            }
        }
    }

    @Synchronized fun release() {
        owner = null
        created.clear()
        playing.clear()
        managed.clear()
        val previous = focusOwner
        focusOwner = null
        runCatching { previous?.close() }.onFailure(::focusError)
        runtime?.close()
        runtime = null
        calling = false
        voice = false
        media = false
        track = NowPlayingSnapshot()
    }

    private fun interrupted(): Boolean = calling || voice || app.getSystemService(AudioManager::class.java)?.mode in
        listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_RINGTONE)

    private fun send(token: Any, command: MediaCommand): Boolean {
        if (owner !== token || !CarLifeSession.allowed()) return false
        val key = when (command) {
            MediaCommand.PLAY -> 31
            MediaCommand.PAUSE -> 32
            MediaCommand.NEXT -> 6
            MediaCommand.PREVIOUS -> 7
        }
        return main.post {
            if (owner !== token || !CarLifeSession.allowed()) return@post
            if (command != MediaCommand.PAUSE && interrupted()) return@post
            runCatching {
                Class.forName("z7.s1").getMethod("a", Int::class.javaPrimitiveType).invoke(null, key)
            }.onFailure { Log.w(TAG, "Media command failed", it) }
        }
    }

    private fun update(action: () -> Unit) {
        val token = owner ?: return
        main.post { if (owner === token && CarLifeSession.allowed()) action() }
    }

    private fun channel(id: Int) = when (id) {
        3 -> CarLifeAudioStream.MEDIA
        4 -> CarLifeAudioStream.NAVIGATION
        5 -> CarLifeAudioStream.VOICE
        else -> null
    }

    private fun audioChannel(id: Int) = when (id) {
        3 -> AudioChannel.MEDIA
        4 -> AudioChannel.NAVIGATION
        5 -> AudioChannel.ASSISTANT
        else -> null
    }

    @JvmStatic fun stream(id: Int): Int =
        audioChannel(id)?.let { VehicleAudioRouting.selected.streamType(it) } ?: -1

    private fun focusError(error: Throwable) {
        ProjectionDiagnostics.record("audio", "focusError=" + error.javaClass.simpleName)
    }

    @JvmStatic fun trackCreated(player: AudioTrack?, id: Int): Unit = synchronized(this) {
        if (player == null || owner == null) return
        created[player] = id
        ProjectionDiagnostics.record("audio", "track=$id stream=${player.streamType}")
    }

    @JvmStatic fun trackStarted(player: AudioTrack): Unit = synchronized(this) {
        val id = created[player] ?: return
        val channel = audioChannel(id) ?: return
        val previous = playing.put(id, player)
        if (previous === player) return
        if (previous != null) releaseFocus(previous, id)
        val focus = focusOwner
        if (focus != null) {
            val acquired = runCatching { focus.acquire(player, channel) }.onFailure(::focusError).getOrDefault(false)
            if (acquired) managed.add(id) else releaseFocus(player, id)
        }
        playback(id, true)
    }

    @JvmStatic fun trackEnded(player: AudioTrack?): Unit = synchronized(this) {
        if (player == null) return
        val id = created.remove(player) ?: return
        if (playing[id] !== player) return
        playing.remove(id)
        releaseFocus(player, id)
        playback(id, false)
    }

    private fun releaseFocus(player: AudioTrack, id: Int) {
        managed.remove(id)
        runCatching { focusOwner?.release(player) }.onFailure(::focusError)
    }

    // The SDK uses priorities 1/2/3 for playback channels 3/4/5.
    @JvmStatic fun managesFocus(priority: Int): Boolean = synchronized(this) {
        priority in 1..3 && priority + 2 in managed
    }

    private fun playback(id: Int, active: Boolean) {
        val stream = channel(id) ?: return
        update { CarLifeExternalBridge.publishAudioChanged(stream, active) }
    }

    @JvmStatic fun focus(id: Int, change: Int) {
        val stream = channel(id) ?: return
        update { CarLifeExternalBridge.publishAudioFocusChanged(stream, change > 0) }
        if (change == AudioManager.AUDIOFOCUS_LOSS) playback(id, false)
    }

    @JvmStatic fun service(code: Int) {
        if (code in 65556..65559) update {
            val wasCalling = calling
            calling = code != 65558
            if (wasCalling && !calling && media) {
                if (managesFocus(1)) runCatching { focusOwner?.recoverMedia() }.onFailure(::focusError)
                selectSource()
            }
        }
    }

    @JvmStatic fun progress(info: Any) = update {
        val elapsed = runCatching { info.javaClass.getMethod("getProgressBar").invoke(info) as Int }
            .getOrNull() ?: return@update
        if (elapsed < 0) return@update
        track = track.copy(elapsedMillis = elapsed.toLong(), positionKnown = true)
        runtime?.nowPlaying(track)
    }

    @JvmStatic fun metadata(info: Any) = update {
        runCatching {
            fun read(method: String) = info.javaClass.getMethod(method).invoke(info)
            val duration = (read("getDuration") as Int).coerceAtLeast(0).toLong()
            track = NowPlayingSnapshot(title = read("getSong") as String, artist = read("getArtist") as String,
                album = read("getAlbum") as String, playing = media,
                durationMillis = if (duration < 10_000) duration * 1000 else duration)
            runtime?.nowPlaying(track)
        }.onFailure { Log.w(TAG, "Invalid track metadata", it) }
    }

    override fun onCarLifeAudioChanged(stream: CarLifeAudioStream, active: Boolean) {
        when (stream) {
            CarLifeAudioStream.VOICE -> {
                if (voice == active) return
                voice = active
                if (!active && media) selectSource()
            }
            CarLifeAudioStream.NAVIGATION -> return
            CarLifeAudioStream.MEDIA -> {
                if (media == active) return
                media = active
                track = track.copy(playing = active)
                runtime?.nowPlaying(track)
                if (active) selectSource()
            }
        }
    }

    override fun onCarLifeAudioFocusChanged(stream: CarLifeAudioStream, hasFocus: Boolean) {
        if (stream == CarLifeAudioStream.MEDIA && hasFocus && media) selectSource()
    }

    private fun selectSource() {
        val token = owner ?: return
        if (runtime == null) return
        routing.execute {
            if (owner === token && media && !interrupted() && CarLifeSession.allowed()) {
                VehicleAudioRouting.selected.selectMediaSource { Log.i(TAG, it) }
            }
        }
    }
}
