package com.shilapi.xcertplay

import com.shilapi.xcertplay.CarLifeStartup.TransportAction
import org.junit.Assert.assertEquals
import org.junit.Test

class CarLifeStartupTest {
    @Test fun fastDiscoveryOnlyForRememberedPhones() {
        assertEquals(1_000L, CarLifeStartup.refreshDelay(true))
        assertEquals(15_000L, CarLifeStartup.refreshDelay(false))
    }

    @Test fun onlyConnectedUnfocusedHotspotNeedsForegroundRetry() {
        val hotspot = CarLifeTransport.WIFI_HOTSPOT
        assertEquals(true, CarLifeStartup.needsForeground(hotspot, false, true))
        assertEquals(false, CarLifeStartup.needsForeground(hotspot, true, true))
        assertEquals(false, CarLifeStartup.needsForeground(hotspot, false, false))
        assertEquals(false, CarLifeStartup.needsForeground(null, false, true))
        assertEquals(false, CarLifeStartup.needsForeground(CarLifeTransport.USB, false, true))
        assertEquals(false, CarLifeStartup.needsForeground(CarLifeTransport.WIFI_DIRECT, false, true))
    }

    @Test fun wirelessRequestNeverStartsPreviousTransport() {
        assertEquals(TransportAction.NONE,
            CarLifeStartup.transportAction(usb = false, wireless = true, stopped = true, type = 2) {
                error("wireless request must not inspect or resume the old transport")
            })
    }

    @Test fun usbStillSwitchesToUsbTransport() {
        assertEquals(TransportAction.USB,
            CarLifeStartup.transportAction(usb = true, wireless = false, stopped = true, type = 9) { false })
    }

    @Test fun manualOpenStillResumesStoppedDetachedSession() {
        assertEquals(TransportAction.RESUME,
            CarLifeStartup.transportAction(usb = false, wireless = false, stopped = true, type = 2) { false })
        assertEquals(TransportAction.NONE,
            CarLifeStartup.transportAction(usb = false, wireless = false, stopped = true, type = 2) { true })
    }
}
