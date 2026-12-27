package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeConnectionArbiterTest {
    @Test fun sdkHotspotSelectionReplacesOnlyAnUnconnectedWirelessReservation() {
        val arbiter = CarLifeConnectionArbiter()
        val direct = CarLifeTransport.WIFI_DIRECT
        val hotspot = CarLifeTransport.WIFI_HOTSPOT
        assertTrue(arbiter.claim(direct))
        assertFalse(arbiter.acceptSdkRoute(hotspot, locked = true, confirmed = true))
        assertFalse(arbiter.acceptSdkRoute(hotspot, locked = false, confirmed = false))
        assertTrue(arbiter.acceptSdkRoute(hotspot, locked = false, confirmed = true))
        assertTrue(arbiter.acceptSdkRoute(direct, locked = false, confirmed = true))
        arbiter.release()
        assertTrue(arbiter.claim(CarLifeTransport.USB))
        assertFalse(arbiter.acceptSdkRoute(hotspot, locked = false, confirmed = true))
    }

    @Test fun establishedWirelessBlocksUsbUntilReleased() {
        val arbiter = CarLifeConnectionArbiter()
        assertTrue(arbiter.claim(CarLifeTransport.WIFI_DIRECT))
        assertFalse(arbiter.canClaim(CarLifeTransport.USB))
        assertFalse(arbiter.claim(CarLifeTransport.USB))
        arbiter.release(CarLifeTransport.USB)
        assertFalse(arbiter.canClaim(CarLifeTransport.USB))
        arbiter.release(CarLifeTransport.WIFI_DIRECT)
        assertTrue(arbiter.claim(CarLifeTransport.USB))
    }

    @Test fun sameTransportDuplicateDoesNotTakeOver() {
        val arbiter = CarLifeConnectionArbiter()
        assertTrue(arbiter.claim(CarLifeTransport.WIFI_HOTSPOT))
        assertTrue(arbiter.claim(CarLifeTransport.WIFI_HOTSPOT))
        assertFalse(arbiter.claim(CarLifeTransport.WIFI_DIRECT))
    }

    @Test fun detachedUsbCanBeReplacedByManualWirelessRequest() {
        val arbiter = CarLifeConnectionArbiter()
        assertTrue(arbiter.claim(CarLifeTransport.USB))
        assertTrue(arbiter.canSwitchDetachedUsbTo(CarLifeTransport.WIFI_DIRECT, false))
        assertTrue(arbiter.switchDetachedUsbTo(CarLifeTransport.WIFI_DIRECT, false))
        assertFalse(arbiter.canClaim(CarLifeTransport.USB))
        assertTrue(arbiter.canClaim(CarLifeTransport.WIFI_DIRECT))
    }

    @Test fun usbOwnerIsPreservedWhileCableOrNonWirelessTransportIsPresent() {
        val arbiter = CarLifeConnectionArbiter()
        assertTrue(arbiter.claim(CarLifeTransport.USB))
        assertFalse(arbiter.switchDetachedUsbTo(CarLifeTransport.WIFI_DIRECT, true))
        assertFalse(arbiter.switchDetachedUsbTo(CarLifeTransport.USB, false))
        assertFalse(arbiter.switchDetachedUsbTo(CarLifeTransport.WIFI_HOTSPOT, true))
        assertTrue(arbiter.canClaim(CarLifeTransport.USB))
    }
}
