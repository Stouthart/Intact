package nl.stouthart.intact

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RateCheckTest {
    @Test
    fun theOutputsRateIsLookedAtEveryFiveSeconds() {
        assertTrue(rateDue(now = 10_000, at = 0)) // The first look of a route
        assertFalse(rateDue(now = 14_999, at = 10_000))
        assertTrue(rateDue(now = 15_000, at = 10_000))
    }
}
