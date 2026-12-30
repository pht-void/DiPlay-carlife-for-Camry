package com.shilapi.xcertplay

import android.os.SystemClock
import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicLong

/** Counts frames submitted to the Surface, with no changes to decoder or rendering behavior. */
@Keep
internal object CarLifeVideoProgress {
    private class Decoder(val codec: Any, val epoch: Long) {
        val frames = AtomicLong()
        val nextReport = AtomicLong()
    }

    @Volatile private var current: Decoder? = null

    @JvmStatic fun created(codec: Any?) {
        if (codec == null) return
        val epoch = CarLifeSession.videoEpoch() ?: return
        current = Decoder(codec, epoch)
    }

    fun frames(): Long {
        val decoder = current ?: return 0L
        return if (decoder.epoch == CarLifeSession.videoEpoch()) decoder.frames.get() else 0L
    }

    @JvmStatic fun rendered(codec: Any, render: Boolean) {
        val decoder = current ?: return
        if (!render || decoder.codec !== codec || decoder.epoch != CarLifeSession.videoEpoch()) return
        val frames = decoder.frames.incrementAndGet()
        val now = SystemClock.elapsedRealtime()
        val next = decoder.nextReport.get()
        if (now >= next && decoder.nextReport.compareAndSet(next, now + 5000L)) {
            ProjectionDiagnostics.record("CarLife", "stage=video frames=$frames")
        }
    }
}
