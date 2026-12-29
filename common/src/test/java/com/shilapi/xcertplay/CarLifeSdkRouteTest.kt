package com.shilapi.xcertplay

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeSdkRouteTest {
    @Test fun serviceCannotReconnectDuringUsbHandoffOrStopUsbOnLateWirelessEvent() {
        CarLifeSession.activate()
        try {
            check(CarLifeSession.serviceMayConnect())
            CarLifeSession.usbHandoff = true
            check(CarLifeSession.releaseForCarPlay())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(4))
            check(CarLifeSession.recovering())
            check(!CarLifeSession.serviceMayConnect())
            CarLifeSession.usbHandoff = false
            check(CarLifeSession.claim(CarLifeTransport.USB))
            CarLifeSession.activate(newTransport = true)
            check(!CarLifeSession.serviceMayConnect())
            val sdk = Receiver()
            val event = CarLifeSession::class.java.getDeclaredMethod("changed", Any::class.java, String::class.java)
            event.isAccessible = true
            event.invoke(CarLifeSession, sdk, "onConnectionEstablished")
            check(sdk.stops == 0)
            check(CarLifeSession.currentTransport() == CarLifeTransport.USB)
            check(!CarLifeSession.connected())
        } finally {
            CarLifeSession.manualDisconnect()
            CarLifeSession.activate()
        }
    }

    @Test fun transitionProtectionSurvivesReleaseButExpiresAndHonorsExplicitExit() {
        CarLifeSession.activate()
        CarLifeSession.protectTransition()
        try {
            check(CarLifeSession.releaseForCarPlay())
            check(CarLifeSession.recovering())
            CarLifeSession.activate()
            check(CarLifeSession.recovering())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1501))
            check(!CarLifeSession.recovering())
            CarLifeSession.protectTransition()
            CarLifeSession.manualDisconnect()
            check(!CarLifeSession.recovering())
        } finally {
            CarLifeSession.endTransition()
            CarLifeSession.activate()
        }
    }

    @Test fun profilesAreSeparateAndUsbCannotReplaceThem() {
        val app = RuntimeEnvironment.getApplication()
        CarLifeTiming.begin(CarLifeTransport.WIFI_DIRECT)
        CarLifeTiming.handshake("phone-a")
        CarLifeTiming.finish(app, CarLifeTransport.WIFI_DIRECT)
        CarLifeTiming.begin(CarLifeTransport.WIFI_HOTSPOT, "phone-b")
        CarLifeTiming.finish(app, CarLifeTransport.WIFI_HOTSPOT)
        CarLifeTiming.begin(CarLifeTransport.USB)
        CarLifeTiming.finish(app, CarLifeTransport.USB)
        check(CarLifeTiming.previous(app, "phone-a") == LifeWireless.DIRECT)
        check(CarLifeTiming.previous(app, "phone-b") == LifeWireless.HOTSPOT)
    }

    class Receiver {
        var type = 5
        var stops = 0
        fun isConnected() = true
        fun getConnectionType() = type
        fun getFeature(name: String, fallback: Int) = if (name == "CONNECT_TYPE") type else fallback
        fun stopConnect() { stops++ }
    }

    @Test fun retainedDirectSessionReattachesAudioAndHudAfterFailedUsbRelease() {
        val observed = CarLifeSession::class.java.getDeclaredField("observed").apply { isAccessible = true }
        val previous = observed.get(CarLifeSession)
        val events = mutableListOf<CarLifeConnectionEvent>()
        val observer = CarLifeConnectionObserver { events.add(it) }
        CarLifeExternalBridge.addConnectionObserver(observer)
        try {
            CarLifeSession.activate()
            CarLifeSession.usbHandoff = true
            observed.set(CarLifeSession, Receiver().apply { type = 9 })
            check(CarLifeSession.retainWirelessIfConnected())
            check(!CarLifeSession.usbHandoff)
            check(events.single() == CarLifeConnectionEvent(CarLifeTransport.WIFI_DIRECT, CarLifeConnectionPhase.CONNECTED))
        } finally {
            CarLifeExternalBridge.removeConnectionObserver(observer)
            observed.set(CarLifeSession, previous)
            CarLifeSession.manualDisconnect()
            CarLifeSession.activate()
        }
    }

    @Test fun hotspotEstablishedAfterDirectReservationIsNotStopped() {
        val app = RuntimeEnvironment.getApplication()
        CarLifeLauncher.install(app)
        val sdk = Receiver()
        val event = CarLifeSession::class.java.getDeclaredMethod("changed", Any::class.java, String::class.java)
        event.isAccessible = true
        try {
            CarLifeSession.activate()
            check(CarLifeSession.claim(CarLifeTransport.WIFI_DIRECT))
            event.invoke(CarLifeSession, sdk, "onConnectionEstablished")
            check(CarLifeSession.connected())
            check(CarLifeSession.currentTransport() == CarLifeTransport.WIFI_HOTSPOT)
            check(ProjectionMode.lastWireless(app) == LifeWireless.HOTSPOT)
            sdk.type = 9
            event.invoke(CarLifeSession, sdk, "onConnectionReattached")
            check(CarLifeSession.currentTransport() == CarLifeTransport.WIFI_HOTSPOT)
            check(sdk.stops == 0)
        } finally {
            event.invoke(CarLifeSession, sdk, "onConnectionDetached")
            app.unregisterActivityLifecycleCallbacks(CarLifeLauncher)
        }
    }
}
