package nl.stouthart.intact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wait for the codecs to be agreed on, right after a connection, on a clock of its own. */
class AgreeTest {
    private var clock = 0L
    private var reads = 0

    /** Agreed from [at] ms on; no status at all, as Android gives one before the stream is set up, before [known]. */
    private fun wait(at: Long, known: Long = 0) = untilAgreed(
        read = { reads++; if (clock < known) null else clock >= at },
        agreed = { it },
        now = { clock },
        sleep = { clock += it },
    )

    @Test
    fun codecsAgreedOnAlreadyAreTakenAtOnce() {
        assertEquals(true, wait(at = 0))
        assertEquals(0L, clock)
        assertEquals(1, reads)
    }

    // Each ms between the agreement and the lock's first change is one the lock takes longer.
    @Test
    fun anAgreementIsSeenWithin25Ms() {
        for (at in listOf(1L, 10L, 24L, 990L)) {
            clock = 0
            assertEquals(true, wait(at))
            assertTrue("agreed at $at ms, seen at $clock", clock - at in 0..25)
        }
    }

    @Test
    fun noStatusYetIsWaitedForToo() {
        assertEquals(true, wait(at = 300, known = 200))
        assertTrue(clock in 300..325)
    }

    @Test
    fun codecsNeverAgreedOnAreGivenUpAfterFiveSeconds() {
        assertNull(wait(at = Long.MAX_VALUE))
        assertTrue("given up at $clock ms", clock in 5000..5025)
    }
}
