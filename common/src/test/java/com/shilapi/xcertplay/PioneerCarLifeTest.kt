package com.shilapi.xcertplay

import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.PioneerVehicleWireless.Phone
import com.shilapi.xcertplay.PioneerCarLife.Deadline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PioneerCarLifeTest {
    @Test fun expiredHotspotCannotStopNewDirectOrUsbHandshake() {
        assertTrue(PioneerCarLife.canStopHotspot(5, 5, false))
        assertFalse(PioneerCarLife.canStopHotspot(5, 5, true))
        assertFalse(PioneerCarLife.canStopHotspot(9, 5, false))
        assertFalse(PioneerCarLife.canStopHotspot(5, 9, false))
        assertFalse(PioneerCarLife.canStopHotspot(2, 2, false))
        assertFalse(PioneerCarLife.canStopHotspot(-1, 5, false))
    }

    @Test fun connectionWinsEvenIfCallbackIsQueuedAtDeadline() {
        assertEquals(Deadline.KEEP, PioneerCarLife.deadline(true, true, true, true))
        assertEquals(Deadline.KEEP, PioneerCarLife.deadline(true, false, false, false))
    }

    @Test fun unfinishedHandshakeGetsOnlyOneExtension() {
        assertEquals(Deadline.GRACE, PioneerCarLife.deadline(false, true, false, true))
        assertEquals(Deadline.RELEASE, PioneerCarLife.deadline(false, true, true, true))
    }

    @Test fun directTimeoutRechecksBluetoothButHotspotTimeoutDoesNotLoop() {
        assertEquals(Deadline.CHECK_PHONE, PioneerCarLife.deadline(false, false, false, false))
        assertEquals(Deadline.RELEASE, PioneerCarLife.deadline(false, false, false, true))
    }

    private val target = Phone("Xiaomi", "AA:BB:CC:DD:EE:FF", true, false)

    @Test fun acceptsOnlyOriginalConnectedPhone() {
        val other = target.copy(address = "AA:BB:CC:DD:EE:10")
        assertTrue(PioneerCarLife.matchesTarget(target.address.lowercase(), listOf(target, other.copy(connected = false))))
        assertFalse(PioneerCarLife.matchesTarget(target.address, listOf(other)))
        assertFalse(PioneerCarLife.matchesTarget(target.address, listOf(target, other)))
        assertFalse(PioneerCarLife.matchesTarget(target.address, listOf(target.copy(connected = false))))
    }

    @Test fun appleEvidenceCancelsFallback() {
        assertFalse(PioneerCarLife.matchesTarget(target.address, listOf(target.copy(appleSerial = true))))
        assertFalse(PioneerCarLife.matchesTarget(target.address, listOf(target.copy(name = "iPhone"))))
    }

    @Test fun lateDirectInitializationIsAllowedButManualModeChangeStopsFallback() {
        assertTrue(PioneerCarLife.canSwitch(2, 9, true, 1, 1))
        assertTrue(PioneerCarLife.canSwitch(9, 9, true, 1, 1))
        assertFalse(PioneerCarLife.canSwitch(9, 2, true, 1, 1))
        assertFalse(PioneerCarLife.canSwitch(9, 5, true, 1, 1))
        assertFalse(PioneerCarLife.canSwitch(-1, -1, true, 1, 1))
    }

    @Test fun connectionOrCancellationInvalidatesPendingTimeout() {
        assertFalse(PioneerCarLife.canSwitch(9, 9, true, 1, 2))
        assertFalse(PioneerCarLife.canSwitch(9, 9, true, 1, null))
        assertFalse(PioneerCarLife.canSwitch(9, 9, true, null, null))
    }

    @Test fun manualHotspotDoesNotDependOnAutomaticConnectSettings() {
        assertTrue(PioneerCarLife.automaticRouteEnabled(false, autoConnect = false, autoWireless = false))
        assertFalse(PioneerCarLife.automaticRouteEnabled(true, autoConnect = false, autoWireless = true))
        assertTrue(PioneerCarLife.automaticRouteEnabled(true, autoConnect = true, autoWireless = true))
    }

    @Test fun failureDetailKeepsReasonWithoutSecretsOrAddresses() {
        val detail = PioneerCarLife.failureDetail(IllegalStateException(
            "AP AA:BB:CC:DD:EE:FF password=secret failed"))
        assertTrue(detail.contains("IllegalStateException"))
        assertTrue(detail.contains("failed"))
        assertFalse(detail.contains("AA:BB"))
        assertFalse(detail.contains("secret"))
    }
}
