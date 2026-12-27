package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionModeTest {
    @Test fun firstLaunchAndInvalidValuesRequireSelection() {
        assertEquals(ProjectionMode.CHOOSE, ProjectionMode.restore(null))
        assertEquals(ProjectionMode.CHOOSE, ProjectionMode.restore("invalid"))
    }

    @Test fun restoredProtocolOnlyAcceptsMatchingPhones() {
        for (mode in ProjectionMode.entries) {
            val restored = ProjectionMode.restore(mode.name)
            assertEquals(mode, restored)
            val expected = when (mode) {
                ProjectionMode.CHOOSE -> emptyList()
                ProjectionMode.CARPLAY -> listOf(CarLifeUsbMatcher.Result.APPLE)
                ProjectionMode.CARLIFE -> listOf(CarLifeUsbMatcher.Result.CARLIFE)
            }
            assertEquals(expected, CarLifeUsbMatcher.Result.entries.filter(restored::accepts))
        }
    }
}
