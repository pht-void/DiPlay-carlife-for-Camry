package com.shilapi.xcertplay

import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CarLifeBluetoothDialerTest {
    private class Socket : Closeable {
        var closes = 0
        override fun close() { closes++ }
    }
    private val dialer = CarLifeBluetoothDialer()

    @Test fun successfulSocketIsOwnedBySdk() {
        val socket = Socket()
        assertSame(socket, dialer.connect({ true }, { true }, { socket }, {}))
        assertEquals(0, socket.closes)
    }

    @Test fun failedConnectClosesOnlyItsSocketAndPreservesFailure() {
        val socket = Socket()
        val failure = IOException("failed")
        assertSame(failure, assertThrows(IOException::class.java) {
            dialer.connect({ true }, { true }, { socket }, { throw failure })
        })
        assertEquals(1, socket.closes)
        val next = Socket()
        assertSame(next, dialer.connect({ true }, { true }, { next }, {}))
        assertEquals(0, next.closes)
    }

    @Test fun staleSessionClosesLateConnection() {
        val socket = Socket()
        var valid = true
        assertNull(dialer.connect({ true }, { valid }, { socket }, { valid = false }))
        assertEquals(1, socket.closes)
    }

    @Test fun sessionChangedDuringCreationCannotStartDialing() {
        val socket = Socket()
        assertNull(dialer.connect({ true }, { false }, { socket }, { error("stale") }))
        assertEquals(1, socket.closes)
    }

    @Test fun duplicateDoesNotConsumeInvitationBudgetOrCreateSocket() {
        val socket = Socket()
        var invitations = 0
        assertSame(socket, dialer.connect({ true }, { true }, { socket }) {
            assertNull(dialer.connect({ invitations++; true }, { true }, { error("duplicate") }, {}))
        })
        assertEquals(0, invitations)
        assertEquals(0, socket.closes)
    }

    @Test fun rejectedInvitationDoesNotCreateSocketOrLockNextAttempt() {
        assertNull(dialer.connect({ false }, { true }, { error("rejected") }, {}))
        val socket = Socket()
        assertSame(socket, dialer.connect({ true }, { true }, { socket }, {}))
    }
}
