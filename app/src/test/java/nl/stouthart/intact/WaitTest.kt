package nl.stouthart.intact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wait for the stream to sleep after a pause, on a clock of its own: a wait takes the time it is told to. */
class WaitTest {
    private var clock = 0L

    private fun wait(awakeUntil: Long, playingAt: Long = Long.MAX_VALUE, playing: Boolean? = false, limit: Long = SLEEP_WAIT_MS) =
        waitForSleep(
            awake = { clock < awakeUntil },
            playing = { if (playing == null) null else playing || clock >= playingAt },
            now = { clock },
            sleep = { clock += it },
            limitMs = limit,
        )

    @Test
    fun aStreamThatSleepsInAboutThreeSecondsIsWaitedFor() {
        assertTrue(wait(awakeUntil = 3100))
        assertTrue("it waited about as long as the stream stayed awake", clock in 3100..3300)
    }

    // Each ms between the stream's sleep and the lock going on is one the lock takes longer.
    @Test
    fun aStreamThatSleepsIsSeenWithin25Ms() {
        for (asleepAt in listOf(1001L, 1010L, 1024L, 2999L)) {
            clock = 0
            assertTrue(wait(awakeUntil = asleepAt))
            assertTrue("seen ${clock - asleepAt} ms after it slept at $asleepAt ms", clock - asleepAt in 0..25)
        }
    }

    @Test
    fun musicThatPlaysIsRefusedAtOnce() {
        assertFalse(wait(awakeUntil = 3100, playing = true))
        assertEquals(0L, clock)
    }

    @Test
    fun whatCantBeToldFromAPauseIsRefused() {
        assertFalse(wait(awakeUntil = 3100, playing = null))
        assertEquals(0L, clock)
    }

    @Test
    fun musicThatStartsAgainMeanwhileEndsTheWait() {
        assertFalse(wait(awakeUntil = 3100, playingAt = 1000))
        assertTrue("it stopped when it saw the music play again", clock in 1000..1700)
    }

    @Test
    fun aStreamThatStaysAwakeIsRefusedAfterTheLimit() {
        assertFalse(wait(awakeUntil = Long.MAX_VALUE))
        assertTrue(clock >= SLEEP_WAIT_MS)
    }

    @Test
    fun autoLockWaitsForAStreamKeptAwakeLonger() {
        // Measured on a Legion Tab: another sound on the headphones as one app went to the next, asleep after about 7 s.
        assertFalse(wait(awakeUntil = 7000))
        clock = 0
        assertTrue(wait(awakeUntil = 7000, limit = AUTO_SLEEP_WAIT_MS))
        assertTrue(clock in 7000..7025)
        clock = 0
        assertFalse(wait(awakeUntil = Long.MAX_VALUE, limit = AUTO_SLEEP_WAIT_MS))
        assertTrue(clock >= AUTO_SLEEP_WAIT_MS)
    }

    @Test
    fun aStreamAlreadyAsleepIsNoWait() {
        assertTrue(wait(awakeUntil = 0))
        assertEquals(0L, clock)
    }

    @Test
    fun losingThePlaybackReadingEndsTheWait() {
        val ready = waitForSleep(
            awake = { clock < 1200 },
            playing = { if (clock < 500) false else null },
            now = { clock },
            sleep = { clock += it },
        )
        assertFalse("a lost playback reading accepted a lock at $clock ms", ready)
        assertEquals(500L, clock)
    }

    @Test
    fun aSlowReadCannotAcceptSleepAfterTheDeadline() {
        val ready = waitForSleep(
            awake = { clock < 6000 },
            playing = {
                if (clock >= 4500) clock += 2000
                false
            },
            now = { clock },
            sleep = { clock += it },
        )
        assertFalse("a late sleep was accepted at $clock ms", ready)
    }

    @Test
    fun theLastPollDoesNotExtendTheDeadline() {
        for (asleepAt in listOf(250L, 300L)) {
            clock = 0
            assertFalse("sleep at or after the deadline must not count", wait(awakeUntil = asleepAt, limit = 250))
            assertEquals(250L, clock)
        }
    }

    @Test
    fun playbackReadsShareTheWaitBudget() {
        val budgets = mutableListOf<Long>()
        assertFalse(
            waitForSleep(
                awake = { true },
                playing = { budget ->
                    budgets += budget
                    clock += minOf(1000L, budget)
                    if (budget < 1000) null else false
                },
                now = { clock },
                sleep = { clock += it },
            ),
        )
        assertEquals(SLEEP_WAIT_MS, clock)
        assertEquals(500L, budgets.last())
    }

    @Test
    fun aSlowBluetoothReadCannotAcceptSleepAfterTheDeadline() {
        val ready = waitForSleep(
            awake = {
                if (clock >= 4500) clock += 2000
                clock < 6000
            },
            playing = { false },
            now = { clock },
            sleep = { clock += it },
        )
        assertFalse("a late Bluetooth read accepted a lock at $clock ms", ready)
    }
}
