package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class CarLifeVideoProgressTest {
    @Test fun countsOnlyRenderedFramesFromTheCurrentDecoderAndTransport() {
        CarLifeSession.activate(newTransport = true)
        val old = Any()
        CarLifeVideoProgress.created(old)
        CarLifeVideoProgress.rendered(old, false)
        assertEquals(0L, CarLifeVideoProgress.frames())
        CarLifeVideoProgress.rendered(old, true)
        assertEquals(1L, CarLifeVideoProgress.frames())
        CarLifeSession.activate(newTransport = true)
        CarLifeVideoProgress.rendered(old, true)
        assertEquals(0L, CarLifeVideoProgress.frames())
        val current = Any()
        CarLifeVideoProgress.created(current)
        CarLifeVideoProgress.rendered(old, true)
        CarLifeVideoProgress.rendered(current, true)
        assertEquals(1L, CarLifeVideoProgress.frames())
        CarLifeSession.activate(preserveUsbRecovery = true)
        assertEquals(1L, CarLifeVideoProgress.frames())
        CarLifeSession.manualDisconnect()
        CarLifeVideoProgress.rendered(current, true)
        assertEquals(0L, CarLifeVideoProgress.frames())
        CarLifeSession.activate()
    }
}
