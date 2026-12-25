package com.shilapi.xcertplay

import com.shilapi.xcertplay.CarLifeStartup.TransportAction
import org.junit.Assert.assertEquals
import org.junit.Test

class CarLifeStartupTest {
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
