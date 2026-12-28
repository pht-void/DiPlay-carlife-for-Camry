package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeBluetoothProgressTest {
    private val progress = CarLifeBluetoothProgress()

    @Test fun inFlightDialOnlyDefersSameSessionForFiveSeconds() {
        progress.started(1, 1000)
        assertTrue(progress.pending(1, 5999))
        assertFalse(progress.pending(2, 1001))
        assertFalse(progress.pending(1, 6000))
    }

    @Test fun successfulDialHasShortGraceForTargetHandshake() {
        progress.started(1, 1000)
        progress.finished(1, 2000, connected = true)
        assertTrue(progress.pending(1, 4999))
        assertFalse(progress.pending(1, 5000))
    }

    @Test fun failureDoesNotDelayRecovery() {
        progress.started(1, 1000)
        progress.finished(1, 1100, connected = false)
        assertFalse(progress.pending(1, 1101))
    }

    @Test fun oldDialCannotChangeNewSessionGrace() {
        progress.started(1, 1000)
        progress.started(2, 2000)
        progress.finished(1, 2500, connected = false)
        assertTrue(progress.pending(2, 6999))
        assertFalse(progress.pending(1, 3000))
        assertFalse(progress.pending(2, 7000))
    }
}
