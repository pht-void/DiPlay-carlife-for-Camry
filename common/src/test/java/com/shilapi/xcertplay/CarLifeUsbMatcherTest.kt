package com.shilapi.xcertplay

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import java.util.concurrent.atomic.AtomicBoolean
import com.shilapi.xcertplay.CarLifeUsbMatcher.Result
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class CarLifeUsbMatcherTest {
    @Test fun reconnectWaitEndsOnCallbackStopOrTimeout() {
        val requests = UsbRequestGate()
        val stopped = AtomicBoolean()
        requests.begin("003", stopped, 1)
        assertEquals(true, requests.waiting(30000))
        assertEquals(false, requests.waiting(30001))
        requests.begin("004", stopped, 30002)
        requests.finish("004")
        assertEquals(false, requests.waiting(30003))
        requests.begin("005", stopped, 30004)
        stopped.set(true)
        assertEquals(false, requests.waiting(30005))
    }

    @Test fun permissionFollowsEnumerationAndExpires() {
        val requests = UsbRequestGate()
        val stopped = AtomicBoolean()
        assertEquals(true, requests.begin("004", stopped, 0))
        assertEquals(false, requests.begin("004", stopped, 1))
        assertEquals(true, requests.begin("005", stopped, 2))
        assertEquals(true, requests.finish("004"))
        assertEquals(false, requests.finish("004"))
        assertEquals(false, requests.begin("005", stopped, 30001))
        assertEquals(true, requests.begin("005", stopped, 30002))
        stopped.set(true)
        assertEquals(false, requests.finish("005"))
        assertEquals(false, requests.begin("006", stopped, 30003))
    }

    @Test fun excludesVmwareMouseAndInvalidAccessoryInterfaces() {
        assertEquals(Result.IGNORE, route(0x0e0f, 3, 3))
        assertEquals(Result.IGNORE, route(0x18d1, 0x2d01, 3))
        assertEquals(Result.RETRY, route(0x18d1, 0x2d01))
        assertEquals(Result.IGNORE, route(0x18d1, 0x2d01, 255, endpoints = 1))
    }

    @Test fun activeAccessoryRequestBlocksOnlyTheSameNode() {
        for (product in listOf(0x2d00, 0x2d01, 0x2d04, 0x2d05)) {
            assertEquals(true, CarLifeUsbMatcher.scannerOwnsAccessory(0x18d1, product, true, false))
            assertEquals(false, CarLifeUsbMatcher.scannerOwnsAccessory(0x18d1, product, false, false))
            assertEquals(false, CarLifeUsbMatcher.scannerOwnsAccessory(0x18d1, product, true, true))
        }
        assertEquals(false, CarLifeUsbMatcher.scannerOwnsAccessory(0x18d1, 0x4e11, true, false))
    }

    @Test fun systemHandlerStartsPhoneButLeavesAccessoryPermissionToScanner() {
        for (product in listOf(0xff40, 0xff48)) {
            assertEquals(true, CarLifeUsbMatcher.hasSystemHandler(0x2717, product))
        }
        assertEquals(true, CarLifeUsbMatcher.hasSystemHandler(0x18d1, 0x4e11))
        for (product in listOf(0x2d00, 0x2d01, 0x2d04, 0x2d05)) {
            assertEquals(false, CarLifeUsbMatcher.hasSystemHandler(0x18d1, product))
        }
        assertEquals(false, CarLifeUsbMatcher.hasSystemHandler(0x18d1, 0x2d02))
        assertEquals(false, CarLifeUsbMatcher.hasSystemHandler(0x05ac, 0x12a8))
        assertEquals(false, CarLifeUsbMatcher.hasSystemHandler(0x1a86, 0x5512))
    }

    private fun route(vendor: Int, product: Int, type: Int = 0, adb: Boolean = false,
                      endpoints: Int = 2): Result {
        val device = mock(UsbDevice::class.java)
        `when`(device.vendorId).thenReturn(vendor)
        `when`(device.productId).thenReturn(product)
        if (type == 0) return CarLifeUsbMatcher.classify(device)
        val usb = mock(UsbInterface::class.java)
        `when`(device.interfaceCount).thenReturn(1)
        `when`(device.getInterface(0)).thenReturn(usb)
        `when`(usb.interfaceClass).thenReturn(type)
        if (type == 255 && !adb) `when`(usb.interfaceSubclass).thenReturn(255)
        if (adb) {
            `when`(usb.interfaceSubclass).thenReturn(66)
            `when`(usb.interfaceProtocol).thenReturn(1)
        }
        `when`(usb.endpointCount).thenReturn(endpoints)
        repeat(endpoints) { index ->
            val endpoint = mock(UsbEndpoint::class.java)
            `when`(endpoint.type).thenReturn(2)
            `when`(endpoint.direction).thenReturn(if (index == 0) 128 else 0)
            `when`(usb.getEndpoint(index)).thenReturn(endpoint)
        }
        return CarLifeUsbMatcher.classify(device)
    }

    @Test fun routesPhonesWithDataInterfaces() {
        assertEquals(Result.APPLE, route(0x05ac, 0x12a8))
        assertEquals(Result.CARLIFE, route(0x2717, 1, 6))
        assertEquals(Result.CARLIFE, route(0xffff, 1, 255, adb = true))
        for (product in listOf(0x2d00, 0x2d01, 0x2d04, 0x2d05)) {
            assertEquals(Result.CARLIFE, route(0x18d1, product, 255))
        }
    }

    @Test fun ignoresPeripheralsAndRetriesIncompleteEnumeration() {
        assertEquals(Result.IGNORE, route(0x05ac, 0x024f, 3))
        assertEquals(Result.IGNORE, route(0x1a86, 0x5512, 255))
        assertEquals(Result.IGNORE, route(0x18d1, 0x2d02))
        assertEquals(Result.IGNORE, route(0x2717, 1, 6, endpoints = 1))
        for (type in listOf(1, 3, 8, 9, 255)) {
            assertEquals(Result.IGNORE, route(0x04e8, 1, type))
        }
        assertEquals(Result.RETRY, route(0x2717, 1))
    }
}
