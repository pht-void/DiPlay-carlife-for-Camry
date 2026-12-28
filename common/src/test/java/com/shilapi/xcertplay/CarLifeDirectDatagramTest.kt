package com.shilapi.xcertplay

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeDirectDatagramTest {
    private val local = InetAddress.getByName("192.168.49.1")
    private val payload = "{\"deviceInfo\":{\"wifiP2pName\":\"phone\"}}"

    private fun accepts(remote: String, body: String = payload, prefix: Int = 24) =
        CarLifeDirectDatagram.accepts(local, prefix, InetAddress.getByName(remote), "phone", body)

    @Test fun acceptsOnlyTheCurrentP2pPeerOnItsSubnet() {
        assertTrue(accepts("192.168.49.241"))
        assertFalse(accepts("192.168.31.12"))
        assertFalse(accepts("192.168.49.241", payload.replace("phone", "vivo Pad Air")))
    }

    @Test fun rejectsLocalNetworkBroadcastAndInvalidDiscovery() {
        for (remote in listOf("192.168.49.1", "192.168.49.0", "192.168.49.255", "::1")) {
            assertFalse(accepts(remote))
        }
        for (body in listOf("CarlifeHost", "{}", "invalid", "{\"deviceInfo\":null}")) {
            assertFalse(accepts("192.168.49.241", body))
        }
        assertFalse(accepts("192.168.49.241", prefix = 0))
        assertFalse(accepts("192.168.49.241", prefix = 32))
    }
}
