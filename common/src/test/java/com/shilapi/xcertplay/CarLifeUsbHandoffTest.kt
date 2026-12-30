package com.shilapi.xcertplay

import android.app.Application
import android.app.Activity
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.CarLifeUsbState.Stage
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeUsbHandoffTest {
    private val manager = mock(UsbManager::class.java)
    private val first = node("/dev/bus/usb/001/007")
    private val next = node("/dev/bus/usb/001/008")
    private lateinit var handoff: CarLifeUsbHandoff
    private lateinit var state: CarLifeUsbState

    private fun node(name: String) = mock(UsbDevice::class.java).apply {
        `when`(deviceName).thenReturn(name)
        `when`(vendorId).thenReturn(0x18d1)
        `when`(productId).thenReturn(0x2d01)
        `when`(interfaceCount).thenReturn(1)
        val accessory = mock(UsbInterface::class.java)
        `when`(getInterface(0)).thenReturn(accessory)
        `when`(accessory.interfaceClass).thenReturn(255)
        `when`(accessory.interfaceSubclass).thenReturn(255)
        `when`(accessory.endpointCount).thenReturn(2)
        repeat(2) { index ->
            val endpoint = mock(UsbEndpoint::class.java)
            `when`(accessory.getEndpoint(index)).thenReturn(endpoint)
            `when`(endpoint.type).thenReturn(2)
            `when`(endpoint.direction).thenReturn(if (index == 0) 128 else 0)
        }
    }

    @Before fun setup() {
        CarLifeSession.manualDisconnect()
        CarLifeSession.activate()
        handoff = CarLifeUsbHandoff::class.java.getDeclaredConstructor(
            Application::class.java, UsbManager::class.java, UsbDevice::class.java,
        ).apply { isAccessible = true }.newInstance(RuntimeEnvironment.getApplication(), manager, first)
        ReflectionHelpers.setStaticField(CarLifeUsbHandoff::class.java, "current", handoff)
        state = ReflectionHelpers.getField(handoff, "state")
        state.enter(Stage.RELEASE)
        state.enter(Stage.HANDSHAKE)
    }

    @After fun cleanup() {
        CarLifeUsbHandoff.cancel()
        CarLifeSession.manualDisconnect()
        CarLifeSession.activate()
    }

    @Test fun sdkDetachWithNodeStillPresentConsumesTheBoundedRetry() {
        val devices = hashMapOf(first.deviceName to first)
        `when`(manager.deviceList).thenReturn(devices)
        CarLifeUsbHandoff.lost()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(Stage.RETRY, state.stage)
        assertEquals(Stage.RECOVER, state.failure(true))
    }

    @Test fun replacementDuringGraceContinuesTheSameInsertionAndRetryBudget() {
        val devices = hashMapOf(next.deviceName to next)
        `when`(manager.deviceList).thenReturn(devices)
        ReflectionHelpers.setField(handoff, "replacement", next)
        CarLifeUsbHandoff.lost()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertSame(handoff, ReflectionHelpers.getStaticField(CarLifeUsbHandoff::class.java, "current"))
        assertSame(next, ReflectionHelpers.getField(handoff, "device"))
        assertEquals(Stage.RETRY, state.stage)
        assertEquals(Stage.RECOVER, state.failure(true))
    }

    @Test fun lateNodeAfterRecoveryCannotCreateAFreshAutomaticBudget() {
        val devices = hashMapOf(next.deviceName to next)
        `when`(manager.deviceList).thenReturn(devices)
        state.failure(true)
        state.enter(Stage.PAUSED)
        ReflectionHelpers.setField(handoff, "replacement", next)
        ReflectionHelpers.callInstanceMethod<Void>(handoff, "finishRemoval")
        assertSame(handoff, ReflectionHelpers.getStaticField(CarLifeUsbHandoff::class.java, "current"))
        assertEquals(Stage.PAUSED, state.stage)
        assertEquals(Stage.PAUSED, state.failure(true))
    }

    @Test fun usbStatusShowsTheRealStageAndHidesAfterConnection() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            CarLifeModeSwitch.attach(activity)
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            val status = content.getChildAt(content.childCount - 1) as TextView
            assertEquals(View.VISIBLE, status.visibility)
            assertEquals(activity.getString(R.string.carlife_usb_handshake), status.text.toString())
            state.enter(Stage.CONNECTED)
            CarLifeModeSwitch.refresh()
            assertEquals(View.GONE, status.visibility)
        } finally {
            CarLifeModeSwitch.detach()
            controller.pause().stop().destroy()
        }
    }
}
