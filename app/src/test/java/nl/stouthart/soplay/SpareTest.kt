package nl.stouthart.soplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.ByteBuffer

class SpareTest {
    private class Fake(override var direct: Boolean = true) : Output {
        var closed = 0
        override val outputRate = 44100
        override val latencyMs = 0L
        override val underruns = 0
        override fun start() = Unit
        override fun pause() = Unit
        override fun flush() = Unit
        override fun write(buffer: ByteBuffer, offset: Int, length: Int) = length
        override fun close() {
            closed++
        }
    }

    private val timeouts = mutableListOf<Runnable>()
    private val spare = Spare { timeouts += it }
    private val cd = OpenedFor(44100, 16, 2, listOf(7))

    @Test
    fun theSameFormatTakesItOpen() {
        val out = Fake()
        spare.put(out, cd)
        assertSame(out, spare.take(cd.copy()))
        timeouts.forEach { it.run() } // Its time runs out after it was taken: it stays open
        assertEquals(0, out.closed)
        assertNull(spare.take(cd))
    }

    @Test
    fun anotherFormatOrDeviceClosesIt() {
        val others = listOf(
            cd.copy(rate = 48000), cd.copy(bits = 24), cd.copy(channels = 1), cd.copy(devices = listOf(8)),
        )
        for (other in others) {
            val out = Fake()
            spare.put(out, cd)
            assertNull(spare.take(other))
            assertEquals(1, out.closed)
        }
    }

    @Test
    fun oneNoLongerDirectCloses() {
        val out = Fake()
        spare.put(out, cd)
        out.direct = false
        assertNull(spare.take(cd))
        assertEquals(1, out.closed)
    }

    @Test
    fun untakenItClosesOnce() {
        val out = Fake()
        spare.put(out, cd)
        timeouts.forEach { it.run() }
        assertNull(spare.take(cd))
        spare.close()
        assertEquals(1, out.closed)
    }

    @Test
    fun aSecondOneClosesTheFirst() {
        val first = Fake()
        val second = Fake()
        spare.put(first, cd)
        spare.put(second, cd)
        assertEquals(1, first.closed)
        timeouts[0].run() // The first one's time says nothing of the second
        assertEquals(0, second.closed)
        assertSame(second, spare.take(cd))
    }

    @Test
    fun onlyItsOwnSampleFormKeepsIt() {
        val out = Fake()
        spare.put(out, cd)
        spare.only(44100, 16, 2)
        assertEquals(0, out.closed)
        spare.only(96000, 24, 2)
        assertEquals(1, out.closed)
        assertNull(spare.take(cd))
    }
}
