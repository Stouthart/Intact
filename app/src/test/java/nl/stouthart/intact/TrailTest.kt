package nl.stouthart.intact

import org.junit.Assert.assertEquals
import org.junit.Test

class TrailTest {
    @Test
    fun theAppsNameWholeOrNone() {
        assertEquals(300, wholeAbove(900, 300, 600))
        assertEquals(0, wholeAbove(900, 300, 601)) // The page's name alone
        assertEquals(0, wholeAbove(0, 300, 0))
    }
}
