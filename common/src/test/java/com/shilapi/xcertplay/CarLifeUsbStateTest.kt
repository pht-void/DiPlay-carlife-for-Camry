package com.shilapi.xcertplay

import com.shilapi.xcertplay.CarLifeUsbState.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeUsbStateTest {
    @Test fun onlyAConfirmedPairCanAutomaticallyReplaceAnEstablishedSession() {
        val phone = "10:20:30:40:50:60"
        val key = CarLifeUsbState.pair(phone, 0x2717, "phoneSerial001")
        assertNotNull(key)
        assertNotEquals(key, CarLifeUsbState.pair(phone, 0x2717, "phoneSerial002"))
        assertNotEquals(key, CarLifeUsbState.pair("10:20:30:40:50:61", 0x2717, "phoneSerial001"))
        assertNull(CarLifeUsbState.pair(null, 0x2717, "phoneSerial001"))
        assertNull(CarLifeUsbState.pair(phone, 0x2717, "0123456789ABCDEF"))
        assertNull(CarLifeUsbState.pair(phone, 0x2717, "00000000"))
        assertTrue(CarLifeUsbState.requiresConfirmation(true, key, false))
        assertTrue(CarLifeUsbState.requiresConfirmation(true, null, true))
        assertFalse(CarLifeUsbState.requiresConfirmation(true, key, true))
        assertFalse(CarLifeUsbState.requiresConfirmation(false, null, false))
    }

    @Test fun permissionDenialDuringPreflightNeverTakesWirelessOffline() {
        val state = CarLifeUsbState()
        val grant = state.enter(Stage.PERMISSION)
        assertFalse(state.ownsRoute)
        assertEquals(Stage.PAUSED, state.failure(recoverable = false))
        state.enter(Stage.PAUSED)
        assertNotEquals(grant, state.token)
        assertFalse(state.ownsRoute)
    }

    @Test fun reenumerationAndLatePermissionsShareTheSameRetryBudget() {
        val state = CarLifeUsbState()
        state.enter(Stage.CONFIRM)
        assertFalse(state.ownsRoute)
        state.enter(Stage.RELEASE)
        assertTrue(state.ownsRoute)
        state.enter(Stage.ENUMERATE)
        val stale = state.enter(Stage.PERMISSION)
        state.enter(state.failure(recoverable = true))
        assertEquals(Stage.RETRY, state.stage)
        assertTrue(state.ownsRoute)
        state.enter(Stage.RELEASE)
        val next = state.enter(Stage.PERMISSION)
        assertNotEquals(stale, next)
        state.enter(Stage.HANDSHAKE)
        assertEquals(Stage.RECOVER, state.failure(recoverable = true))
        state.enter(Stage.PAUSED)
        assertFalse(state.ownsRoute)
        assertEquals(Stage.RETRY, CarLifeUsbState().failure(recoverable = true))
    }

    @Test fun explicitDenialAfterReleaseRecoversWithoutRetry() {
        val state = CarLifeUsbState()
        state.enter(Stage.RELEASE)
        state.enter(Stage.PERMISSION)
        assertEquals(Stage.RECOVER, state.failure(recoverable = false))
    }

    @Test fun oldTransportCannotDetachOrScheduleAfterNewOwnerIsBound() {
        val wireless = Any()
        val usb = Any()
        CarLifeSession.activate(newTransport = true)
        CarLifeSession.bindTransport(wireless)
        assertTrue(CarLifeSession.acceptsTransport(wireless, false))
        CarLifeSession.activate(newTransport = true)
        assertFalse(CarLifeSession.acceptsTransport(wireless, false))
        assertTrue(CarLifeSession.acceptsTransport(wireless, true))
        CarLifeSession.bindTransport(usb)
        assertFalse(CarLifeSession.acceptsTransport(wireless, true))
        assertTrue(CarLifeSession.acceptsTransport(usb, false))
        CarLifeSession.manualDisconnect()
        assertFalse(CarLifeSession.acceptsTransport(usb, false))
        CarLifeSession.activate()
    }

    @Test fun onlyTheExpectedAoaNodeBelongsToTheOriginalRequest() {
        val state = CarLifeUsbState()
        state.enter(Stage.RELEASE)
        assertFalse(state.expectedAccessory(ordinaryToAccessory = true))
        state.enter(Stage.ENUMERATE)
        assertTrue(state.expectedAccessory(ordinaryToAccessory = true))
        assertFalse(state.expectedAccessory(ordinaryToAccessory = false))
        state.enter(Stage.RETRY)
        assertTrue(state.expectedAccessory(ordinaryToAccessory = true))
        state.enter(Stage.CONNECTED)
        assertFalse(state.expectedAccessory(ordinaryToAccessory = false))
    }

    @Test fun coldStartPrefersUsbWhileExistingRecoveryCanContinueUntilRelease() {
        val state = CarLifeUsbState()
        for (stage in listOf(Stage.DEBOUNCE, Stage.PERMISSION, Stage.PROBE, Stage.CONFIRM)) {
            state.enter(stage)
            assertTrue(state.blocksStartup(manual = false, recoveringWireless = false))
            assertFalse(state.blocksStartup(manual = false, recoveringWireless = true))
            assertTrue(state.blocksStartup(manual = true, recoveringWireless = true))
        }
        state.enter(Stage.RELEASE)
        assertTrue(state.blocksStartup(manual = false, recoveringWireless = true))
        state.enter(Stage.PAUSED)
        assertFalse(state.blocksStartup(manual = false, recoveringWireless = false))
    }

    @Test fun eachStageHasItsOwnDeadline() {
        assertEquals(500L, Stage.DEBOUNCE.timeoutMs)
        assertEquals(5_000L, Stage.RELEASE.timeoutMs)
        assertEquals(8_000L, Stage.ENUMERATE.timeoutMs)
        assertEquals(30_000L, Stage.PERMISSION.timeoutMs)
        assertEquals(15_000L, Stage.HANDSHAKE.timeoutMs)
        assertEquals(2_000L, Stage.RETRY.timeoutMs)
        assertEquals(2_000L, CarLifeUsbState.DETACH_MS)
        assertEquals(0L, Stage.CONNECTED.timeoutMs)
    }
}
