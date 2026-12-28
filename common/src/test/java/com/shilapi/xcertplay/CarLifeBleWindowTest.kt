package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeBleWindowTest {
    private val window = CarLifeBleWindow()

    @Test fun assistWaitsForNormalConnectionBeforeAdvertisingOnce() {
        window.begin(1000L, manual = true)
        assertFalse(window.take(8999L))
        assertTrue(window.take(9000L))
        assertFalse(window.take(9500L))
        assertTrue(window.broadcasting(23_999L))
        assertFalse(window.broadcasting(24_000L))
        assertFalse(window.pending(24_000L))
    }

    @Test fun automaticLaunchCannotExtendOrRefillTheWindow() {
        window.begin(0L, manual = false)
        assertTrue(window.take(8000L))
        repeat(100) { index ->
            val now = 23_000L + index * 500L
            window.begin(now, manual = false)
            assertFalse(window.pending(now))
            assertFalse(window.take(now))
        }
    }

    @Test fun manualRetryCreatesANewDelayedWindow() {
        window.begin(0L, manual = false)
        assertTrue(window.take(8000L))
        window.begin(20_000L, manual = true)
        assertFalse(window.broadcasting(20_000L))
        assertFalse(window.take(27_999L))
        assertTrue(window.take(28_000L))
    }

    @Test fun stopCancelsTheWindowAndLaterRefreshCannotAdvertise() {
        window.begin(0L, manual = true)
        assertTrue(window.take(8000L))
        window.stop()
        assertFalse(window.pending(8001L))
        assertFalse(window.broadcasting(8001L))
        assertFalse(window.take(8001L))
        window.begin(9000L, manual = false)
        assertFalse(window.take(9000L))
        assertTrue(window.take(17_000L))
    }

    @Test fun LatePermissionCannotStartAnExpiredAttempt() {
        window.begin(0L, manual = true)
        assertFalse(window.take(23_000L))
        assertFalse(window.broadcasting(23_000L))
    }
}
