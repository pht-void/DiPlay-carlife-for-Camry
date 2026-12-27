package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeHandoffTest {
    @Test fun onlyPendingDirectCanBeStopped() {
        assertTrue(CarLifeHandoff.canRelease(9, attached = false, connected = false))
        assertFalse(CarLifeHandoff.canRelease(9, attached = true, connected = false))
        assertFalse(CarLifeHandoff.canRelease(9, attached = false, connected = true))
        assertFalse(CarLifeHandoff.canRelease(2, attached = false, connected = false))
        assertFalse(CarLifeHandoff.canRelease(5, attached = false, connected = false))
    }

    @Test fun lateInvitationRestartsIdleCheck() {
        val release = CarLifeHandoff()
        assertFalse(release.ready(busy = false))
        assertFalse(release.ready(busy = true))
        assertFalse(release.ready(busy = false))
        assertTrue(release.ready(busy = false))
    }

    @Test fun previousAttemptCannotSupplyIdleSample() {
        val previous = CarLifeHandoff()
        val current = CarLifeHandoff()
        assertFalse(previous.ready(busy = false))
        assertTrue(previous.ready(busy = false))
        assertFalse(current.ready(busy = false))
    }
}
