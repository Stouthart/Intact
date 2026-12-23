package nl.stouthart.intact

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class UnderrunTest {
    @After
    fun noRelay() = Detour.set(Detour.State.OFF, null)

    @Test
    fun anAppsUnderrunsCountOnTillAnotherAppIsRelayed() {
        Detour.set(Detour.State.READY, 1)
        Detour.dry(2)
        Detour.set(Detour.State.UNCONFIRMED, 1) // The same app: its count goes on
        Detour.dry(1)
        assertEquals(3, Detour.underruns)
        Detour.set(Detour.State.READY, 2) // Another app
        assertEquals(0, Detour.underruns)
        Detour.dry(1)
        Detour.set(Detour.State.READY, null) // None
        assertEquals(0, Detour.underruns)
    }

    @Test
    fun aLateUnderrunWithNoAppRelayedCountsForNone() {
        Detour.set(Detour.State.READY, 1)
        Detour.set(Detour.State.OFF, null) // Stopped, with a write still under way
        Detour.dry(1)
        assertEquals(0, Detour.underruns)
        Detour.set(Detour.State.READY, 1) // The next connection's app: from 0
        assertEquals(0, Detour.underruns)
    }
}
