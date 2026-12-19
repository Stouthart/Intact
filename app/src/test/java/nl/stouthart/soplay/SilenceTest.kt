package nl.stouthart.soplay

import org.junit.Assert.assertEquals
import org.junit.Test

class SilenceTest {
    @Test
    fun silenceIsWholeFramesOfTheOutput() {
        assertEquals(150 * 48 * 4, silenceBytes(48000, 2, 16, 150)) // 7,200 frames of 4 bytes
        assertEquals(300 * 96 * 6, silenceBytes(96000, 2, 24, 300)) // packed 24-bit: 6 bytes a frame
        assertEquals(0, silenceBytes(48000, 2, 16, 0)) // Off
        assertEquals(0, silenceBytes(0, 2, 16, 150)) // no output yet
        assertEquals(0, silenceBytes(44100, 0, 16, 150))
    }

    @Test
    fun aFrameIsNeverCut() {
        // 44.1 kHz at 150 ms is 6,615 frames: a whole number; 1 ms of 44.1 kHz is 44 frames, the rest is dropped
        assertEquals(6615 * 4, silenceBytes(44100, 2, 16, 150))
        assertEquals(44 * 4, silenceBytes(44100, 2, 16, 1))
        assertEquals(0, silenceBytes(44100, 2, 16, 1) % 4)
    }
}
