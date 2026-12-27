package nl.stouthart.soplay

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** The platform's native player with the direct flag: direct.c. */
object Direct {
    /**
     * Whether this Android has that player in a form direct.c knows. Asked on Android 14 to 17 alone, the versions
     * it was read on: a later one may keep the names and change what is behind them.
     */
    val ready: Boolean by lazy {
        if (Build.VERSION.SDK_INT !in 34..37) return@lazy false
        try {
            System.loadLibrary("soplay")
            init()
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "direct output unavailable", e)
            false
        }
    }

    private external fun init(): Boolean

    external fun open(rate: Int, format: Int, mask: Int): Long

    external fun outputRate(handle: Long): Int

    external fun outputFormat(handle: Long): Int

    external fun granted(handle: Long): Boolean

    external fun latency(handle: Long): Int

    external fun underruns(handle: Long): Int

    external fun start(handle: Long): Int

    external fun pause(handle: Long)

    external fun flush(handle: Long)

    external fun write(handle: Long, buffer: ByteBuffer, offset: Int, length: Int): Int

    external fun close(handle: Long)
}

/** How long after a direct stream closed the next first asks for one: Android lets go 0.4 s or later. */
private const val FIRST_TRY_MS = 300L

/** How long after a direct stream closed a 16-bit one is tried in 24-bit too: Android has let go by then. */
private const val WIDEN_AFTER_MS = 600L

/** Where the samples go: 16-bit or packed 24-bit, mono or stereo, at the track's own rate. */
interface Output {
    /** The rate the output behind the stream runs at, as it is now; 0 when Android doesn't tell. */
    val outputRate: Int

    /**
     * The stream is on the direct output: the output runs in the stream's own rate and sample format, and the phone
     * has a direct output for what it plays to now. A mixer that happens to run in that rate and format isn't one.
     */
    val direct: Boolean

    /** From a sample handed over to the same sample heard, in ms, as near as Android tells. */
    val latencyMs: Long

    /** The times the output ran out of what it was handed since this stream opened, as Android counts them. */
    val underruns: Int

    fun start()

    fun pause()

    /** Drops what is waiting; while paused only. */
    fun flush()

    /**
     * Bytes taken from [buffer], waiting for room while playing; 0 while paused; negative when it failed, [DEAD] where
     * Android let go of the stream.
     */
    fun write(buffer: ByteBuffer, offset: Int, length: Int): Int

    fun close()

    companion object {
        /**
         * The native player's DEAD_OBJECT: Android let go of the stream, as when it moves the music to another output,
         * and the player couldn't make it anew, as it doesn't for one that asked for the direct output. The public
         * player's ERROR_DEAD_OBJECT is told as this too.
         */
        const val DEAD = -32

        /**
         * The direct output where the phone has one for the device in use: Android falls back to its mixer by
         * itself where it hasn't. A 16-bit stream goes to it in 24-bit where it takes that and refuses 16-bit.
         * The public player only on an Android whose native player direct.c doesn't know. Null once [gone], as for a
         * Stop or Next that came meanwhile, which waits for this to end: a try then would only hold the next track up.
         */
        fun open(audio: AudioManager, rate: Int, bits: Int, channels: Int, gone: () -> Boolean = { false }): Output? {
            if (Direct.ready) {
                // Android lets go of a direct output a moment after its stream closes, and has only one: a stream
                // opened right after another lands on the mixer. Seen by what the stream got, and tried again,
                // every 50 ms, as soon as Android lets go:
                // only where the phone has a direct output for this stream on the device in use. Without one there
                // is nothing to wait for, and the tries would be a second of silence at each change of format.
                val closed = closedAt // A try that lands on the mixer sets it anew
                val since = SystemClock.elapsedRealtime() - closed
                val widens = bits == 16 && directHere(rate, 24, channels)
                val wait = since < 1000 && (widens || directHere(rate, bits, channels))
                // While the stream before is still held, 16-bit and 24-bit both land on the mixer. Let go between those
                // two tries, the 24-bit one would get it also where 16-bit is taken: 24-bit only once Android has.
                val widenFrom = if (wait) closed + WIDEN_AFTER_MS else 0L
                // Android takes 0.4 to 0.55 s to let go: a try before that only opens a stream on its mixer, to the same
                // device, and shuts it again, for nothing. The first waits for most of it, then every 50 ms.
                while (wait && !gone() && SystemClock.elapsedRealtime() < closed + FIRST_TRY_MS) Thread.sleep(10)
                var tries = if (wait) 18 else 1
                val format = if (bits == 16) 1 else 6
                while (true) {
                    if (gone()) return null
                    val handle = Direct.open(rate, format, if (channels == 1) 1 else 3)
                    if (handle == 0L) break
                    val o = NativeOutput(handle, rate, bits, channels)
                    if (o.outputRate == 0 || o.own && (!widens || o.direct)) return o
                    if (widens && SystemClock.elapsedRealtime() >= widenFrom) {
                        widened(rate, channels)?.let {
                            o.close()
                            return it
                        }
                    }
                    if (--tries == 0) return o
                    o.close()
                    Thread.sleep(50)
                }
            }
            return PublicOutput.open(audio, rate, bits, channels)
        }

        /** The direct output in 24-bit for a 16-bit stream, or null where that doesn't get it either. */
        private fun widened(rate: Int, channels: Int): Output? {
            val handle = Direct.open(rate, 6, if (channels == 1) 1 else 3)
            if (handle == 0L) return null
            val o = NativeOutput(handle, rate, 24, channels)
            if (o.own) return WidenedOutput(o)
            o.close()
            return null
        }

        /** The uptime the last direct stream closed at. */
        @Volatile
        var closedAt = 0L
    }
}

/** What an output was opened for: the samples' form, and the devices Android played music to then. */
internal data class OpenedFor(val rate: Int, val bits: Int, val channels: Int, val devices: List<Int>)

/**
 * The direct output of a track just stopped, held open for the next. Android has one, and takes about half a second to
 * let go of it before another stream gets it: a track of the same rate, depth and channels, to the same device, starts
 * on the held one without that wait. It comes paused and emptied. [later] runs the close of one that nothing took.
 * One call at a time: a close under way is done, and Output.closedAt set, before the next track asks.
 */
internal class Spare(private val later: (Runnable) -> Unit) {
    private class Held(val out: Output, val format: OpenedFor)

    private var held: Held? = null

    @Synchronized
    fun put(out: Output, format: OpenedFor) {
        close()
        val h = Held(out, format)
        held = h
        later { synchronized(this) { if (held === h) close() } }
    }

    /** The one held, when it was opened for [format] and is still direct; null for none, and any other is closed. */
    @Synchronized
    fun take(format: OpenedFor): Output? {
        val h = held ?: return null
        if (h.format == format && h.out.direct) {
            held = null
            return h.out
        }
        close()
        return null
    }

    /** Closes the one held unless it is for samples of this form. */
    @Synchronized
    fun only(rate: Int, bits: Int, channels: Int) {
        val f = held?.format ?: return
        if (f.rate != rate || f.bits != bits || f.channels != channels) close()
    }

    @Synchronized
    fun close() {
        held?.out?.close()
        held = null
    }
}

/**
 * Takes 16-bit samples for a 24-bit stream, where a direct output refuses 16-bit and takes 24-bit, as a Legion Tab's
 * over Bluetooth at 44.1 kHz. The zero byte below each sample changes none of them.
 */
private class WidenedOutput(private val wide: Output) : Output by wide {
    private var packed = ByteBuffer.allocateDirect(0)

    /** Bytes of [buffer] taken, as 16-bit counts them: the stream takes whole frames, so whole samples. */
    override fun write(buffer: ByteBuffer, offset: Int, length: Int): Int {
        val size = length / 2 * 3
        if (packed.capacity() < size) packed = ByteBuffer.allocateDirect(size)
        widen(buffer, offset, length, packed)
        val taken = wide.write(packed, 0, size)
        return if (taken < 0) taken else taken / 3 * 2
    }
}

/**
 * The highest sample rate the music's output takes as it is now, for SoDeck to choose a music service's quality by
 * (X-Deck-Rate, in Hz): for a USB DAC, the highest it takes at 24-bit the way SoPlay plays to it (the direct output
 * where direct.c knows this Android, else a bit-perfect mixer); for Bluetooth, 96 kHz, the most LDAC takes; else, and
 * for a DAC that takes none of those as it is, Android's mixer's 48 kHz.
 */
fun outputMaxRate(audio: AudioManager): Int {
    // The route asked once, and in here: where Android can't tell it, the mixer's rate, and the track plays all the same.
    val top = try {
        val device = audio.getAudioDevicesForAttributes(MUSIC).singleOrNull() ?: return MIXER_RATE
        if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return 96_000
        if (!device.isUsbOutput()) return MIXER_RATE
        if (Direct.ready) {
            HIGH_RATES.firstOrNull { directHere(it, 24, 2) }
        } else {
            val mixers = audio.getSupportedMixerAttributes(device)
            HIGH_RATES.firstOrNull { rate ->
                mixers.any {
                    it.bitPerfectFor(rate, AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.CHANNEL_OUT_STEREO)
                }
            }
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "output rate: audio route", e)
        null
    }
    return top ?: MIXER_RATE
}

private const val MIXER_RATE = 48_000
private val HIGH_RATES = intArrayOf(384_000, 352_800, 192_000, 176_400, 96_000, 88_200) // The highest first

/** Where music goes now: the devices, by Android's numbers for them (a device plugged in anew gets a new one), and
 * whether that is Bluetooth (A2DP, LE Audio or a hearing aid), headphones that lock onto every stream anew. */
internal data class OutputRoute(val devices: List<Int>, val bluetooth: Boolean)

/** Where music goes now; null where Android can't tell, so the Resync delay's silence is kept. */
internal fun AudioManager.outputRoute(): OutputRoute? = try {
    getAudioDevicesForAttributes(MUSIC).takeIf { it.isNotEmpty() }?.let { all ->
        OutputRoute(all.map { it.id }.sorted(), all.any { it.type in BLUETOOTH })
    }
} catch (e: RuntimeException) {
    Log.w(TAG, "resync: audio route", e)
    null
}

private val BLUETOOTH = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_BLE_BROADCAST,
)

/** The USB DAC Android plays music to now, of either kind; null while the music goes elsewhere, or to more than one. */
fun AudioManager.usbOutput(): AudioDeviceInfo? = getAudioDevicesForAttributes(MUSIC).singleOrNull()
    ?.takeIf { it.isUsbOutput() }

private fun AudioDeviceInfo.isUsbOutput() =
    type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET

private fun AudioMixerAttributes.bitPerfectFor(rate: Int, encoding: Int, mask: Int) =
    mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
        format.sampleRate == rate && format.encoding == encoding && format.channelMask == mask

/** Android's media volume, 0 to 100: its step of the steps it has, where the music plays now; 0 while muted. */
fun mediaVolume(audio: AudioManager): Int =
    (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).roundToInt()

/**
 * What the music plays to, by the name Android has for it: a USB DAC's, the headphones'. Not the phone's own
 * speaker, which needs none; null where Android has no name.
 */
fun outputName(audio: AudioManager): String? {
    val device = audio.getAudioDevicesForAttributes(MUSIC).firstOrNull() ?: return null
    if (device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || device.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return null
    return device.productName?.toString()?.let(::deviceName)
}

/**
 * A device's own name from what Android calls it: some phones name a USB device after its class too, and its driver
 * after what it does, "USB-Audio - Cayin RU7 Playback", where the device is the Cayin RU7. Null where nothing is left.
 */
internal fun deviceName(product: String): String? =
    product.replace(USB_CLASS, "").replace(PLAYBACK, "").trim().takeIf { it.isNotEmpty() }

private val USB_CLASS = Regex("""^\s*USB[- ]Audio\s*[-–:]\s*""", RegexOption.IGNORE_CASE)
private val PLAYBACK = Regex("""\s+Playback\s*$""", RegexOption.IGNORE_CASE)

internal val MUSIC = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
    .build()

/**
 * What Android itself says of this kind of stream on the device it plays to now: whether a direct output takes it.
 * Asked each time: the device may be another by now, as headphones for the phone's speaker.
 */
internal fun directHere(rate: Int, bits: Int, channels: Int): Boolean {
    val format = AudioFormat.Builder()
        .setSampleRate(rate)
        .setEncoding(if (bits == 16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_24BIT_PACKED)
        .setChannelMask(if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO)
        .build()
    return AudioManager.getDirectPlaybackSupport(format, MUSIC) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
}

private class NativeOutput(
    private val handle: Long, private val rate: Int, private val bits: Int, private val channels: Int,
) : Output {
    /** On a direct output, not a mixer standing in for one, that runs in the stream's own rate and sample format. */
    val own
        get() = Direct.granted(handle) && Direct.outputRate(handle) == rate &&
            Direct.outputFormat(handle) == if (bits == 16) 1 else 6

    override val direct get() = own && directHere(rate, bits, channels)

    override val outputRate get() = Direct.outputRate(handle) // Asked each time: it follows a change of the codec's rate
    override val latencyMs = Direct.latency(handle).toLong().coerceIn(0, 3000)
    override val underruns get() = Direct.underruns(handle) // Asked each time: it grows as the stream plays

    override fun start() {
        Direct.start(handle)
    }

    override fun pause() = Direct.pause(handle)

    override fun flush() = Direct.flush(handle)

    override fun write(buffer: ByteBuffer, offset: Int, length: Int) = Direct.write(handle, buffer, offset, length)

    override fun close() {
        Direct.close(handle)
        Output.closedAt = SystemClock.elapsedRealtime()
    }
}

private class PublicOutput(private val track: AudioTrack, private val unset: (() -> Unit)? = null) : Output {
    override val outputRate = 0
    override val direct = false
    override val latencyMs = 300L // Not told: about what a mixer and its output hold
    override val underruns get() = track.underrunCount

    override fun start() = track.play()

    override fun pause() = track.pause()

    override fun flush() = track.flush()

    private var source: ByteBuffer? = null // The buffer written from last, and a view of it each write sets the bounds of
    private var view: ByteBuffer? = null

    override fun write(buffer: ByteBuffer, offset: Int, length: Int): Int {
        val part = view?.takeIf { source === buffer } ?: buffer.duplicate().also { source = buffer; view = it }
        part.limit(offset + length).position(offset)
        val n = track.write(part, length, AudioTrack.WRITE_BLOCKING)
        return if (n == AudioTrack.ERROR_DEAD_OBJECT) Output.DEAD else n
    }

    override fun close() {
        track.release()
        unset?.invoke()
    }

    companion object {
        fun open(audio: AudioManager, rate: Int, bits: Int, channels: Int): Output? = try {
            val encoding = if (bits == 16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_24BIT_PACKED
            val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val format = AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding).setChannelMask(mask).build()
            val device = bitPerfect(audio, format)
            try {
                PublicOutput(
                    AudioTrack.Builder()
                        .setAudioAttributes(MUSIC)
                        .setAudioFormat(format)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(AudioTrack.getMinBufferSize(rate, mask, encoding).coerceAtLeast(1) * 2)
                        .build(),
                    device?.let { { audio.clearPreferredMixerAttributes(MUSIC, it) } },
                )
            } catch (e: RuntimeException) {
                device?.let { audio.clearPreferredMixerAttributes(MUSIC, it) }
                throw e
            }
        } catch (e: RuntimeException) { // A format this phone's public player refuses.
            null
        }

        /**
         * A USB DAC's bit-perfect mixer, where Android offers it for this format: the mixer then hands the stream
         * on as it is, with no resample. Asked before the stream opens, for the device and format it will use. The
         * device it was set for, or null where there is no such mixer; the setting is cleared when the stream closes.
         */
        private fun bitPerfect(audio: AudioManager, format: AudioFormat): AudioDeviceInfo? {
            return try {
                val device = audio.usbOutput() ?: return null
                val mixer = audio.getSupportedMixerAttributes(device).firstOrNull {
                    it.bitPerfectFor(format.sampleRate, format.encoding, format.channelMask)
                } ?: return null
                device.takeIf { audio.setPreferredMixerAttributes(MUSIC, it, mixer) }
            } catch (e: RuntimeException) {
                Log.w(TAG, "bit-perfect mixer", e)
                null
            }
        }
    }
}
