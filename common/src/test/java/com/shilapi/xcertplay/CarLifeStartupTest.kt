package com.shilapi.xcertplay

import com.shilapi.xcertplay.CarLifeStartup.DirectAction
import com.shilapi.xcertplay.CarLifeStartup.TransportAction
import org.junit.Assert.assertEquals
import org.junit.Test

class CarLifeStartupTest {
    @Test fun usbRequestRestartsIdleReceiverButPreservesAttachedAccessory() {
        assertEquals(TransportAction.USB,
            CarLifeStartup.transportAction(usb = true, wireless = false, stopped = false, type = 2) { false })
        assertEquals(TransportAction.NONE,
            CarLifeStartup.transportAction(usb = true, wireless = false, stopped = false, type = 2) { true })
    }

    @Test fun usbAttachPreemptsUnobservedWirelessLaunch() {
        assertEquals(true, CarLifeStartup.usbPreemptsLaunch(true, true, null))
        assertEquals(true, CarLifeStartup.usbPreemptsLaunch(true, true, CarLifeTransport.WIFI_DIRECT))
        assertEquals(true, CarLifeStartup.usbPreemptsLaunch(true, true, CarLifeTransport.WIFI_HOTSPOT))
        assertEquals(false, CarLifeStartup.usbPreemptsLaunch(false, true, CarLifeTransport.WIFI_DIRECT))
        assertEquals(false, CarLifeStartup.usbPreemptsLaunch(true, false, null))
        assertEquals(false, CarLifeStartup.usbPreemptsLaunch(true, true, CarLifeTransport.USB))
    }

    @Test fun usbHandoffWaitsForReenumerationBeforeWirelessFallback() {
        assertEquals(CarLifeStartup.UsbHandoffAction.USB, CarLifeStartup.usbHandoffAction(true, false, false))
        assertEquals(CarLifeStartup.UsbHandoffAction.WAIT, CarLifeStartup.usbHandoffAction(false, false, false))
        assertEquals(CarLifeStartup.UsbHandoffAction.WAIT, CarLifeStartup.usbHandoffAction(null, false, false))
        assertEquals(CarLifeStartup.UsbHandoffAction.WAIT, CarLifeStartup.usbHandoffAction(false, true, true))
        assertEquals(CarLifeStartup.UsbHandoffAction.WIRELESS, CarLifeStartup.usbHandoffAction(false, false, true))
    }

    @Test fun recoveryLeavesGroupInitiationToPhoneBeforeLegacyFallback() {
        val peer = CarLifeStartup.FastPeer(allowInvite = false)
        assertEquals(DirectAction.WAIT, peer.action(0, true, false, false))
        assertEquals(DirectAction.WAIT, peer.action(3000, true, false, false))
        assertEquals(DirectAction.WAIT, peer.action(15_000, true, false, false))
        assertEquals(DirectAction.REFRESH, peer.action(16_000, false, false, false))
        assertEquals(DirectAction.WAIT, peer.action(22_500, true, false, true))
        assertEquals(DirectAction.INVITE, CarLifeStartup.directAction(22_500, true, true))
    }

    @Test fun fastPeerRequiresStablePresenceAndOnlyInvitesOnce() {
        val peer = CarLifeStartup.FastPeer()
        assertEquals(DirectAction.WAIT, peer.action(2800, true, false, false))
        assertEquals(DirectAction.WAIT, peer.action(3000, true, false, false))
        assertEquals(DirectAction.INVITE, peer.action(3800, true, false, false))
        assertEquals(DirectAction.WAIT, peer.action(6000, true, false, false))
        assertEquals(DirectAction.INVITE, CarLifeStartup.directAction(22_500, true, false))
    }

    @Test fun phoneInitiatedNegotiationDisablesFastInvite() {
        val peer = CarLifeStartup.FastPeer()
        peer.action(0, true, false, false)
        assertEquals(DirectAction.WAIT, peer.action(3000, true, true, false))
        assertEquals(DirectAction.WAIT, peer.action(4000, true, false, false))
    }

    @Test fun knownPeerDiscoveryAndBluetoothRetriesAreBounded() {
        val peer = CarLifeStartup.FastPeer()
        assertEquals(DirectAction.WAIT, peer.action(3999, false, false, false))
        assertEquals(DirectAction.REFRESH, peer.action(4000, false, false, false))
        assertEquals(DirectAction.WAIT, peer.action(5000, false, false, true))
        assertEquals(2500L, CarLifeStartup.retryDelay(1, true))
        assertEquals(5000L, CarLifeStartup.retryDelay(1, false))
        assertEquals(5000L, CarLifeStartup.retryDelay(3, true))
        assertEquals(15000L, CarLifeStartup.retryDelay(6, true))
    }

    @Test fun leaveTimeForPhoneInitiatedNegotiation() {
        assertEquals(DirectAction.WAIT, CarLifeStartup.directAction(1_000, false, false))
        assertEquals(DirectAction.WAIT, CarLifeStartup.directAction(1_499, true, false))
        assertEquals(DirectAction.WAIT, CarLifeStartup.directAction(14_999, false, false))
    }

    @Test fun refreshOnlyOnceAndInviteOnlyMatchedPeer() {
        assertEquals(DirectAction.REFRESH, CarLifeStartup.directAction(15_000, false, false))
        assertEquals(DirectAction.WAIT, CarLifeStartup.directAction(1_500, false, true))
        assertEquals(DirectAction.WAIT, CarLifeStartup.directAction(22_499, true, true))
        assertEquals(DirectAction.INVITE, CarLifeStartup.directAction(22_500, true, true))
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
            CarLifeStartup.transportAction(usb = true, wireless = false, stopped = true, type = 2) { false })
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
