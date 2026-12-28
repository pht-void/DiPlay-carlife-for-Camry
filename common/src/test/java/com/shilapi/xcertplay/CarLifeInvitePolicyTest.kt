package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeInvitePolicyTest {
    private val policy = CarLifeInvitePolicy()

    private fun exhaust() {
        repeat(3) { index -> assertEquals(index + 1, policy.take(index * 5000L, true)) }
    }

    @Test fun repeatedAutomaticLaunchCannotRefreshBudget() {
        exhaust()
        repeat(100) { index ->
            policy.start(manual = false)
            assertNull(policy.take(15_000L + index * 15_000L, true))
        }
    }

    @Test fun duplicateCallbacksDoNotConsumeAttempts() {
        assertEquals(1, policy.take(0L, false))
        repeat(30) { assertNull(policy.take(4999L, false)) }
        assertEquals(2, policy.take(5000L, false))
        assertEquals(3, policy.take(10_000L, false))
        assertNull(policy.take(15_000L, false))
    }

    @Test fun manualRetryStartsImmediately() {
        exhaust()
        policy.start(manual = true)
        assertEquals(1, policy.take(10_001L, true))
    }

    @Test fun ownBluetoothEventsCannotRefillBudget() {
        exhaust()
        assertFalse(policy.bluetoothConnected(10_500L))
        assertFalse(policy.bluetoothConnected(24_999L))
        assertTrue(policy.bluetoothConnected(25_000L))
        assertEquals(1, policy.take(25_000L, true))
        assertFalse(policy.bluetoothConnected(26_000L))
    }

    @Test fun successfulSessionRecoveryHasSeparateBoundedWindow() {
        repeat(10) { round ->
            val start = round * 100_000L
            policy.stop()
            policy.recover(start)
            repeat(4) { index -> assertEquals(index + 1, policy.take(start + index * 5000L, true)) }
            policy.start(manual = false)
            assertEquals(5, policy.take(start + 50_000L, true))
            assertNull(policy.take(start + 60_000L, true))
        }
    }

    @Test fun stoppingCancelsEvenAnActiveRecovery() {
        policy.recover(0L)
        policy.stop()
        assertFalse(policy.bluetoothConnected(45_000L))
        assertNull(policy.take(45_000L, true))
        policy.start(manual = true)
        assertEquals(1, policy.take(45_000L, true))
    }

    @Test fun recoveringKnownPhoneCanRetryAfterItsListenerRestartsLate() {
        repeat(2) { round ->
            val start = round * 100_000L
            policy.stop()
            policy.recover(start)
            val times = listOf(0L, 2500L, 5000L, 10_000L, 15_000L, 20_000L,
                25_000L, 30_000L, 35_000L, 40_000L, 45_000L, 50_000L, 55_000L)
            times.forEachIndexed { index, elapsed ->
                if (index > 0) assertNull(policy.take(start + elapsed - 1L, true))
                assertEquals(index + 1, policy.take(start + elapsed, true))
            }
            assertNull(policy.take(start + 60_000L, true))
        }
    }

    @Test fun shorterDelayOnlyAppliesToKnownPhoneDuringRecovery() {
        assertEquals(15_000L, policy.retryDelay(0L, 6, true))
        policy.recover(1000L)
        assertEquals(5000L, policy.retryDelay(2000L, 6, true))
        assertEquals(15_000L, policy.retryDelay(2000L, 6, false))
        policy.stop()
        assertEquals(15_000L, policy.retryDelay(3000L, 6, true))
        policy.recover(4000L)
        assertEquals(15_000L, policy.retryDelay(64_000L, 6, true))
        assertNull(policy.take(64_000L, true))
    }
}
