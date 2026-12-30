package com.shilapi.xcertplay

import android.os.Handler
import android.os.Looper
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeDirectRecoveryTest {
    private val recovery = CarLifeDirectRecovery(Handler(Looper.getMainLooper()))
    private var eligible = true
    private var busy = false
    private var rebuilds = 0

    private fun arm() = recovery.arm({ eligible }, { busy }) { rebuilds++ }
    private fun advance(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

    @Test fun allowsNormalRecoveryThenRebuildsOncePerDisconnect() {
        repeat(10) { index ->
            arm()
            advance(14)
            assertEquals(index, rebuilds)
            advance(60)
            assertEquals(index + 1, rebuilds)
        }
    }

    @Test fun successfulAttachOrManualDisconnectCancelsRecovery() {
        arm()
        advance(8)
        recovery.cancel()
        advance(60)
        assertEquals(0, rebuilds)
    }

    @Test fun newerDisconnectSupersedesEarlierDeadline() {
        arm()
        advance(10)
        arm()
        advance(6)
        assertEquals(0, rebuilds)
        advance(9)
        assertEquals(1, rebuilds)
    }

    @Test fun changedOwnerCannotResumeOldTransport() {
        arm()
        eligible = false
        advance(15)
        eligible = true
        advance(60)
        assertEquals(0, rebuilds)
    }

    @Test fun negotiationDefersRecoveryButNeverInterruptsLiveHandshake() {
        busy = true
        arm()
        advance(65)
        busy = false
        advance(5)
        assertEquals(0, rebuilds)
        busy = true
        arm()
        advance(17)
        busy = false
        advance(1)
        assertEquals(1, rebuilds)
    }

    @Test fun usbRestoreAllowsTheCapturedSixtyFourSecondHandshake() {
        busy = true
        var progress = 0L
        recovery.armAfterUsb({ eligible }, { busy }, { progress }) { rebuilds++ }
        advance(47)
        progress++
        advance(17)
        assertEquals(0, rebuilds)
        eligible = false // The new session has rendered its first frame.
        advance(40)
        assertEquals(0, rebuilds)
    }

    @Test fun usbRestoreRebuildsOnceAtDeadlineEvenWhenSdkRemainsBusy() {
        busy = true
        recovery.armAfterUsb({ eligible }, { busy }, { 0L }) { rebuilds++ }
        advance(89)
        assertEquals(0, rebuilds)
        advance(1)
        assertEquals(1, rebuilds)
        advance(180)
        assertEquals(1, rebuilds)
    }

    @Test fun usbRestoreProgressDefersAnOtherwiseIdleRebuild() {
        var progress = 0L
        recovery.armAfterUsb({ eligible }, { false }, { progress }) { rebuilds++ }
        advance(14)
        progress++
        advance(15)
        assertEquals(0, rebuilds)
        advance(1)
        assertEquals(1, rebuilds)
    }

    @Test fun usbRestoreCancellationDiscardsItsDeadline() {
        recovery.armAfterUsb({ eligible }, { true }, { 0L }) { rebuilds++ }
        advance(10)
        recovery.cancel()
        advance(100)
        assertEquals(0, rebuilds)
    }
}
