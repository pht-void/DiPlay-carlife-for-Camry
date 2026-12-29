package com.shilapi.xcertplay

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.shilapi.xcertplay.CarLifeUsbPermission.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeUsbPermissionTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = mock(UsbManager::class.java)
    private val node = mock(UsbDevice::class.java).apply {
        `when`(deviceName).thenReturn("/dev/bus/usb/001/007")
        `when`(vendorId).thenReturn(0x2717)
        `when`(productId).thenReturn(0xff40)
        `when`(interfaceCount).thenReturn(1)
        val usb = mock(UsbInterface::class.java)
        `when`(getInterface(0)).thenReturn(usb)
        `when`(usb.interfaceClass).thenReturn(6)
        `when`(usb.endpointCount).thenReturn(2)
        repeat(2) { index ->
            val bulk = mock(UsbEndpoint::class.java)
            `when`(usb.getEndpoint(index)).thenReturn(bulk)
            `when`(bulk.type).thenReturn(2)
            `when`(bulk.direction).thenReturn(index * 128)
        }
    }

    @Test fun staleDenialCannotConsumePermissionForTheSameNodeAfterRetry() {
        val devices = hashMapOf(node.deviceName to node)
        `when`(manager.deviceList).thenReturn(devices)
        val outcomes = mutableListOf<Result>()
        // Exercise receiver arbitration independently of the platform permission dialog.
        fun request() = CarLifeUsbPermission(app, manager, node) { outcomes.add(it) }
        val first = request()
        first.cancel()
        val second = request()
        try {
            val (oldAction, newAction) = listOf(first, second).map {
                ReflectionHelpers.getField<String>(it, "action")
            }
            assertNotEquals(oldAction, newAction)
            val denial = Intent(oldAction).putExtra(UsbManager.EXTRA_DEVICE, node)
                .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            first.onReceive(app, denial)
            second.onReceive(app, denial)
            assertEquals(emptyList<Result>(), outcomes)
            second.onReceive(app, denial.setAction(newAction))
            assertEquals(listOf(Result.DENIED), outcomes)
        } finally {
            second.cancel()
        }
    }
}
