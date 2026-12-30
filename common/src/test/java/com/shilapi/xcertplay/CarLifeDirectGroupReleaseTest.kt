package com.shilapi.xcertplay

import android.app.Application
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CarLifeDirectGroupReleaseTest {
    private val context = mock(Application::class.java)
    private val manager = mock(WifiP2pManager::class.java)
    private val channel = mock(WifiP2pManager.Channel::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var group: WifiP2pGroup? = group("DIRECT-CarLife")
    private val outcomes = mutableListOf<Boolean>()
    private lateinit var release: CarLifeDirectGroupRelease

    private fun group(name: String) = mock(WifiP2pGroup::class.java).apply {
        `when`(networkName).thenReturn(name)
        `when`(getInterface()).thenReturn("p2p0")
        `when`(owner).thenReturn(WifiP2pDevice().apply { deviceAddress = "10:20:30:40:50:60" })
    }

    @Before fun setup() {
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.getSystemService(WifiP2pManager::class.java)).thenReturn(manager)
        `when`(manager.initialize(eq(context), eq(main.looper), any())).thenReturn(channel)
        doAnswer { call ->
            call.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(group)
            null
        }.`when`(manager).requestGroupInfo(eq(channel), any())
        doAnswer { call ->
            call.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.`when`(manager).removeGroup(eq(channel), any())
        release = CarLifeDirectGroupRelease(context, main)
    }

    @Test fun successfulRemoveCallbackStillWaitsForTheGroupToDisappear() {
        release.capture(true, null) { assertTrue(it) }
        release.release(outcomes::add)
        assertTrue(outcomes.isEmpty())
        group = null
        shadowOf(main.looper).idleFor(Duration.ofMillis(450))
        assertEquals(listOf(true), outcomes)
        verify(manager).removeGroup(eq(channel), any())
        verify(channel).close()
    }

    @Test fun groupReplacementCannotRemoveAnotherSessionsGroup() {
        release.capture(true, null) { assertTrue(it) }
        group = group("DIRECT-Other")
        release.release(outcomes::add)
        assertEquals(listOf(false), outcomes)
        verify(manager, never()).removeGroup(eq(channel), any())
    }

    @Test fun unknownGroupWhileConnectingIsPreserved() {
        release.capture(false, null, outcomes::add)
        assertEquals(listOf(false), outcomes)
        verify(manager, never()).removeGroup(eq(channel), any())
    }

    @Test fun confirmedConnectingGroupCanBeReleased() {
        release.capture(false, CarLifeDirectGroupRelease.Identity.of(group!!)) { assertTrue(it) }
        group = null
        release.release(outcomes::add)
        shadowOf(main.looper).idleFor(Duration.ofMillis(300))
        assertEquals(listOf(true), outcomes)
    }

    @Test fun cancelledRequestIgnoresLateCaptureCallbacks() {
        lateinit var callback: WifiP2pManager.GroupInfoListener
        doAnswer { call -> callback = call.getArgument(1); null }
            .`when`(manager).requestGroupInfo(eq(channel), any())
        release.capture(true, null, outcomes::add)
        release.cancel()
        callback.onGroupInfoAvailable(group)
        assertTrue(outcomes.isEmpty())
        verify(manager, never()).removeGroup(eq(channel), any())
    }
}
