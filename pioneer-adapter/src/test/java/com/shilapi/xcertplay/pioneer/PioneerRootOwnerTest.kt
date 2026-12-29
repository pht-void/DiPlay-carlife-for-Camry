package com.shilapi.xcertplay.pioneer

import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PioneerRootOwnerTest {
    private class Client : ContextWrapper(RuntimeEnvironment.getApplication()) {
        var binds = 0
        var submissions = 0
        var unbound = false
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            binds++
            assertEquals(PioneerRootOwnerService::class.java.name, service.component!!.className)
            conn.onServiceConnected(service.component!!, object : IPioneerRootOwner.Stub() {
                override fun submit(operation: String, payload: String, timeoutMs: Long, expiresAtMs: Long): ParcelFileDescriptor {
                    submissions++
                    throw DeadObjectException()
                }
            })
            return true
        }
        override fun unbindService(conn: ServiceConnection) {
            unbound = true
        }
    }

    @Test fun ownerDeathDuringSubmissionDoesNotReplayTheOperation() {
        val client = Client()
        assertThrows(PioneerRootIpc.CompletionUnknown::class.java) {
            PioneerRootOwner.request(client, "HOTSPOT", JSONObject(), 1500) { true }
        }
        assertTrue(client.unbound)
        assertEquals(1, client.binds)
        assertEquals(1, client.submissions)
    }

    @Test fun cancellationWhileBindingPreventsSubmission() {
        val client = Client()
        val failure = assertThrows(IllegalStateException::class.java) {
            PioneerRootOwner.request(client, "TASK", JSONObject(), 1500) { client.binds == 0 }
        }
        assertEquals("ROOT_IPC_CANCELLED", failure.message)
        assertTrue(client.unbound)
        assertEquals(0, client.submissions)
    }

    @Test fun delegatedReadyExposesTheTaskOwnerWithoutRootCredentials() {
        val owner = JSONObject().put("state", "READY").put("appPid", 123).put("appStart", "456")
            .put("pid", 789).put("token", "secret").put("socket", "private")
        val identity = PioneerRootOwnerService.ownerIdentity(owner)
        assertEquals(123, identity.getInt("appPid"))
        assertEquals("456", identity.getString("appStart"))
        assertFalse(identity.has("token"))
        assertFalse(identity.has("socket"))
    }

    @Test fun ownerPreservesConfirmedRejectionAndUnknownCompletion() {
        val rejected = PioneerRootOwnerService.failureFrame(IllegalStateException("NOT_STARTED"))
        val unknown = PioneerRootOwnerService.failureFrame(PioneerRootIpc.CompletionUnknown("timeout"))
        val error = assertThrows(IllegalStateException::class.java) { PioneerRootOwner.decode(rejected) }
        assertEquals("NOT_STARTED", error.message)
        assertThrows(PioneerRootIpc.CompletionUnknown::class.java) { PioneerRootOwner.decode(unknown) }
    }
}
