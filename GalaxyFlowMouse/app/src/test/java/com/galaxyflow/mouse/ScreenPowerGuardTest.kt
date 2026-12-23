package com.galaxyflow.mouse

import com.galaxyflow.mouse.power.ScreenPowerGuard
import org.junit.Assert.*
import org.junit.Test

class ScreenPowerGuardTest {
    @Test fun blocksThousandSecondaryEventsWithoutWaking() {
        val g = ScreenPowerGuard()
        g.onEnterSecondary()
        repeat(1000) { g.onSecondaryPointerEvent() }
        assertTrue(g.isPrimarySleeping)
        assertFalse(g.keepScreenOn)
        assertEquals(1000, g.blockedEventsOnPrimary)
        assertEquals(0, g.wakeCount)
    }

    @Test fun wakesOnlyOnEdgeReturn() {
        val g = ScreenPowerGuard()
        g.onEnterSecondary()
        g.onEdgeReturnToPrimary()
        assertFalse(g.isPrimarySleeping)
        assertTrue(g.keepScreenOn)
        assertEquals(1, g.wakeCount)
    }
}
