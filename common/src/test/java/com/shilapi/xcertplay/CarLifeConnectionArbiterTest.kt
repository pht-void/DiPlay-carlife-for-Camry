package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeConnectionArbiterTest {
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
}
