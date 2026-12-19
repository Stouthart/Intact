package nl.stouthart.soplay

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WidenTest {
    /** Packed 24-bit samples as their values. */
    private fun values(b: ByteBuffer, samples: Int) = IntArray(samples) {
        val low = b.get(3 * it).toInt() and 0xff
        val middle = b.get(3 * it + 1).toInt() and 0xff
        low or (middle shl 8) or (b.get(3 * it + 2).toInt() shl 16) // The top byte carries the sign
    }

    @Test
    fun eachSampleGetsAZeroByteBelow() {
        val samples = shortArrayOf(0, 1, -1, 256, -256, 12345, Short.MAX_VALUE, Short.MIN_VALUE)
        // Behind a byte that isn't the stream's, as an offset into a decoder's buffer
        val from = ByteBuffer.allocateDirect(1 + 2 * samples.size).order(ByteOrder.LITTLE_ENDIAN)
        from.put(0, 99)
        samples.forEachIndexed { i, s -> from.putShort(1 + 2 * i, s) }
        val to = ByteBuffer.allocateDirect(3 * samples.size)
        widen(from, 1, 2 * samples.size, to)
        assertArrayEquals(IntArray(samples.size) { samples[it] * 256 }, values(to, samples.size))
    }
}
