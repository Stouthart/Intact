package nl.stouthart.intact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When Auto lock locks, and at which rate, from what the phone reports and the music that plays. */
class AutoTest {
    private val high = Quality.HIGH

    @Test
    fun aConnectionGetsALock() {
        // The S25 sets LDAC up at 96 kHz, 32-bit, adaptive; the Legion Tab at 96/32 with quality 0, or on aptX Adaptive.
        assertEquals(44100, autoLock(true, Reported(true, 96000, 32, 0), 44100, high, false, null))
        assertEquals(48000, autoLock(true, Reported(true, 96000, 32, 0, 32), 48000, high, true, null))
        assertEquals(48000, autoLock(true, Reported(false, 48000, 24, 0), 48000, high, true, null))
        // Music that plays as they connect: the rate Sample rate followed it to, as the service hands it over.
        assertEquals(96000, autoLock(true, Reported(true, 44100, 24, 0), 96000, high, false, 96000))
    }

    @Test
    fun aLockThatHoldsIsLeft() {
        // The S25's report after a lock: its quality reads 0, so the rate and the depth tell.
        assertNull(autoLock(true, Reported(true, 44100, 24, 0), 44100, high, false, null))
        // The Astra's and the Legion Tab's reports are faithful: the quality counts there.
        assertNull(autoLock(true, Reported(true, 48000, 24, high), 48000, high, true, null))
        assertNull(autoLock(true, Reported(true, 48000, 32, high, 32), 48000, high, true, null))
        assertEquals(48000, autoLock(true, Reported(true, 48000, 24, Quality.MID), 48000, high, true, null))
    }

    @Test
    fun laterTheMusicsRate() {
        val ldac48 = Reported(true, 48000, 24, high)
        assertEquals(44100, autoLock(false, ldac48, 44100, high, true, 44100))
        assertEquals(44100, autoLock(false, ldac48, 44100, high, true, 44100, setOf(48000)))
        assertNull(autoLock(false, ldac48, 48000, high, true, 48000)) // At the music's rate already
        assertNull(autoLock(false, ldac48, 48000, high, true, null)) // No music read
        assertNull(autoLock(false, Reported(false, 44100, 16, 0), 44100, high, true, 96000)) // Not LDAC: left
        assertNull(autoLock(false, null, 44100, high, true, 44100))
    }

    @Test
    fun aFailedLockIsntTriedAgainAndAgain() {
        // A lock at 44.1 kHz that didn't land: not again for the same music, which would pause it each time.
        val ldac48 = Reported(true, 48000, 24, high)
        assertNull(autoLock(false, ldac48, 44100, high, true, 44100, setOf(44100, 96000)))
        assertEquals(88200, autoLock(false, ldac48, 88200, high, true, 88200, setOf(44100, 96000)))
    }

    @Test
    fun musicAtAnotherRateClearsAFailedLock() {
        // A video app at 48 kHz, then music at 44.1 whose lock failed: the next turn from one to the other tries again.
        val ldac48 = Reported(true, 48000, 32, high, 32)
        val tried = mutableSetOf(44100)
        forget(tried, 44100, ldac48) // The same music, still playing: not again
        assertNull(autoLock(false, ldac48, 44100, high, true, 44100, tried))
        forget(tried, null, ldac48) // No music read: nothing to go by
        assertEquals(setOf(44100), tried)
        forget(tried, 48000, ldac48) // The video app
        assertEquals(44100, autoLock(false, ldac48, 44100, high, true, 44100, tried))
    }

    @Test
    fun aLockThatHeldMayGoAgain() {
        val tried = mutableSetOf(44100)
        forget(tried, 44100, Reported(true, 44100, 32, high, 32))
        assertEquals(emptySet<Int>(), tried)
    }
}
