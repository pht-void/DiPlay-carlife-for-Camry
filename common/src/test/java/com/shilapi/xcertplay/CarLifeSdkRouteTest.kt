package com.shilapi.xcertplay

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeSdkRouteTest {
    class Receiver {
        var type = 5
        var stops = 0
        fun getConnectionType() = type
        fun getFeature(name: String, fallback: Int) = if (name == "CONNECT_TYPE") type else fallback
        fun stopConnect() { stops++ }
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
