package com.shilapi.xcertplay

import com.shilapi.xcertplay.LifeWireless.DIRECT
import com.shilapi.xcertplay.LifeWireless.HOTSPOT
import com.shilapi.xcertplay.LifeWireless.SMART
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarLifeWirelessPlanTest {
    private val plan = CarLifeWirelessPlan()

    @Test fun manualChoiceWinsAndSmartUsesApAvailabilityOrLastSuccess() {
        assertEquals(DIRECT, CarLifeWirelessPlan.first(DIRECT, HOTSPOT, true, false))
        assertEquals(HOTSPOT, CarLifeWirelessPlan.first(HOTSPOT, DIRECT, false, true))
        assertEquals(HOTSPOT, CarLifeWirelessPlan.first(SMART, DIRECT, true, true))
        assertEquals(HOTSPOT, CarLifeWirelessPlan.first(SMART, HOTSPOT, false, true))
        assertEquals(HOTSPOT, CarLifeWirelessPlan.first(SMART, null, false, false))
        assertEquals(DIRECT, CarLifeWirelessPlan.first(SMART, null, false, true))
    }

    @Test fun noElapsedTimeOrMissingPeerAloneCanChangeTransport() {
        repeat(180) {
            assertNull(plan.next(DIRECT, false, false, false))
        }
        repeat(180) {
            assertNull(plan.next(HOTSPOT, false, true, false))
        }
    }

    @Test fun managedVehicleHotspotDoesNotMoveDuringPreparation() {
        assertNull(plan.next(HOTSPOT, true, false, true))
        assertNull(plan.next(HOTSPOT, false, false, true))
        assertNull(plan.next(HOTSPOT, false, false, false))
    }

    @Test fun usbOrHandshakeConsumesStaleSignals() {
        plan.next(DIRECT, false, false, false)
        assertNull(plan.next(DIRECT, true, true, true))
        assertNull(plan.next(DIRECT, true, true, false))
    }

    @Test fun newApCanWakeIdleDirect() {
        plan.next(DIRECT, false, false, false)
        assertEquals(HOTSPOT, plan.next(DIRECT, true, false, false))
        assertNull(plan.next(HOTSPOT, true, false, false))
    }

    @Test fun manualSdkChangeAndPauseDoNotTriggerHandoff() {
        plan.next(HOTSPOT, false, false, false)
        assertNull(plan.next(DIRECT, true, true, false))
        plan.reset()
        assertNull(plan.next(DIRECT, true, true, false))
    }

    @Test fun hotspotShutdownOffersDirectWithoutWaitingForTimeout() {
        assertNull(plan.next(HOTSPOT, true, false, false))
        assertNull(plan.next(HOTSPOT, null, false, false))
        assertEquals(DIRECT, plan.next(HOTSPOT, false, false, false))
    }

    @Test fun newlyJoinedKnownNetworkOffersHotspotOnce() {
        assertNull(plan.next(DIRECT, false, false, false))
        assertEquals(HOTSPOT, plan.next(DIRECT, false, true, false))
        assertNull(plan.next(DIRECT, false, true, false))
    }
}
