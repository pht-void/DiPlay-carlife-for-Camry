package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessPhoneRouterTest {
    private val android = WirelessPhoneRouter.Candidate("aa", "Xiaomi", PhoneProfiles.Hint.ANDROID_NAME)
    private val apple = WirelessPhoneRouter.Candidate("bb", "Phone", PhoneProfiles.Hint.APPLE_SERVICE)

    @Test fun selectedAndroidDoesNotStartCarPlay() {
        assertEquals(WirelessPhoneRouter.Route.CARLIFE, WirelessPhoneRouter.choose(listOf(android), "AA"))
    }

    @Test fun mixedPhonesRequireUnambiguousSelection() {
        val phones = listOf(android, apple)
        assertEquals(WirelessPhoneRouter.Route.WAIT, WirelessPhoneRouter.choose(phones, null))
        assertEquals(WirelessPhoneRouter.Route.WAIT, WirelessPhoneRouter.choose(phones, "aa"))
        assertEquals(WirelessPhoneRouter.Route.CARPLAY, WirelessPhoneRouter.choose(phones, "BB"))
    }

    @Test fun unknownOrMissingPhoneWaits() {
        val unknown = android.copy(hint = PhoneProfiles.Hint.UNKNOWN)
        assertEquals(WirelessPhoneRouter.Route.WAIT, WirelessPhoneRouter.choose(listOf(unknown), null))
        assertEquals(WirelessPhoneRouter.Route.WAIT, WirelessPhoneRouter.choose(emptyList(), null))
    }

    @Test fun directRequiresBothRadioAndSystemBond() {
        assertEquals(true, WirelessPhoneRouter.useDirect(true, true))
        assertEquals(false, WirelessPhoneRouter.useDirect(true, false))
        assertEquals(false, WirelessPhoneRouter.useDirect(false, true))
        assertEquals(false, WirelessPhoneRouter.useDirect(false, false))
    }

    @Test fun hotspotFallbackIsLimitedToPioneerCarLifeWithoutDirect() {
        val carLife = WirelessPhoneRouter.Route.CARLIFE
        assertTrue(WirelessPhoneRouter.shouldUseHotspot(true, carLife, direct = false))
        assertFalse(WirelessPhoneRouter.shouldUseHotspot(false, carLife, direct = false))
        assertFalse(WirelessPhoneRouter.shouldUseHotspot(true, WirelessPhoneRouter.Route.CARPLAY, false))
        assertFalse(WirelessPhoneRouter.shouldUseHotspot(true, carLife, direct = true))
    }
}
