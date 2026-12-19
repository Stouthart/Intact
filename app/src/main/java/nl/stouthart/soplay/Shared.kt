// The direct output, as SoPlay has it: direct.c and Output.kt are SoPlay's files as they are, so a change to one is
// copied to the other unchanged. Hence SoPlay's package, which direct.c's native names are bound to. What Output.kt
// uses beside it, SoPlay keeps in its player: here, as it is there, the log's name aside.
package nl.stouthart.soplay

import java.nio.ByteBuffer

const val TAG = "Intact"

/** The bytes of [ms] of silence for an output of [rate] Hz, [channels] and [bits] (16 or packed 24): whole frames. */
internal fun silenceBytes(rate: Int, channels: Int, bits: Int, ms: Int): Int {
    val frame = channels * (bits / 8)
    return if (rate <= 0 || frame <= 0 || ms <= 0) 0 else (rate.toLong() * ms / 1000).toInt() * frame
}

/** The 16-bit samples of [from] as packed 24-bit at the start of [to], each with a zero byte below it. */
internal fun widen(from: ByteBuffer, offset: Int, length: Int, to: ByteBuffer) {
    for (i in 0 until length / 2) {
        to.put(3 * i, 0)
        to.put(3 * i + 1, from.get(offset + 2 * i))
        to.put(3 * i + 2, from.get(offset + 2 * i + 1))
    }
}
