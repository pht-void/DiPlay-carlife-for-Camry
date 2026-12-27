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

    @Test fun idleRoutesAlternateWithoutImmediateBounce() {
        assertNull(plan.next(0, DIRECT, false, false))
        assertNull(plan.next(9_999, DIRECT, false, false))
        assertEquals(HOTSPOT, plan.next(10_000, DIRECT, false, false))
        assertNull(plan.next(11_000, HOTSPOT, true, false))
        assertNull(plan.next(24_999, HOTSPOT, true, false))
        assertEquals(DIRECT, plan.next(25_000, HOTSPOT, true, false))
        assertNull(plan.next(26_000, DIRECT, true, false))
    }

    @Test fun managedVehicleHotspotGetsTimeToJoin() {
        assertNull(plan.next(0, HOTSPOT, true, false, vehicleAp = true))
        assertNull(plan.next(59_999, HOTSPOT, true, false, vehicleAp = true))
        assertEquals(DIRECT, plan.next(60_000, HOTSPOT, true, false, vehicleAp = true))
    }

    @Test fun usbOrHandshakeResetsIdleWindow() {
        plan.next(0, DIRECT, false, false)
        assertNull(plan.next(11_000, DIRECT, false, true))
        assertNull(plan.next(20_999, DIRECT, false, false))
        assertEquals(HOTSPOT, plan.next(21_000, DIRECT, false, false))
    }

    @Test fun newApCanWakeIdleDirectButNeverInterruptsHandshake() {
        plan.next(0, DIRECT, false, false)
        assertEquals(HOTSPOT, plan.next(2000, DIRECT, true, false))
        plan.next(3000, DIRECT, false, false)
        assertNull(plan.next(60_000, DIRECT, true, true))
        assertNull(plan.next(61_000, DIRECT, true, false))
    }

    @Test fun manualSdkChangeAndPauseInvalidateOldDeadline() {
        plan.next(0, DIRECT, null, false)
        assertNull(plan.next(46_000, HOTSPOT, null, false))
        plan.reset()
        assertNull(plan.next(120_000, HOTSPOT, null, false))
    }

    @Test fun hotspotShutdownOffersDirectWithoutWaitingForTimeout() {
        assertNull(plan.next(0, HOTSPOT, true, false))
        assertNull(plan.next(1000, HOTSPOT, null, false))
        assertEquals(DIRECT, plan.next(2000, HOTSPOT, false, false))
    }
}
