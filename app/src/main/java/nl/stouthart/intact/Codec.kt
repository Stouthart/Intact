// The int codec types are deprecated for BluetoothCodecType, which has no constructor: its objects
// cost a getSupportedCodecTypes() call, and it has two LDAC ids. The int path is what the stack logs.
@file:Suppress("DEPRECATION")

package nl.stouthart.intact

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecConfig.BITS_PER_SAMPLE_16
import android.bluetooth.BluetoothCodecConfig.BITS_PER_SAMPLE_24
import android.bluetooth.BluetoothCodecConfig.BITS_PER_SAMPLE_32
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_176400
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_192000
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_44100
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_48000
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_88200
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_96000
import android.bluetooth.BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC
import android.bluetooth.BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX
import android.bluetooth.BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD
import android.bluetooth.BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC
import android.bluetooth.BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.io.BufferedReader
import java.nio.charset.StandardCharsets
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

const val TAG = "Intact"

// Hidden broadcasts of the A2DP stack.
const val ACTION_CODEC_CONFIG_CHANGED = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"
const val ACTION_ACTIVE_DEVICE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"
const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED" // Hidden, as the others.

// A codec change comes as a burst of notices (a reconnect sends a dozen within 0.3 s): one look, this long after the
// last. On Samsung a look includes the encoder dump, which works inside the Bluetooth process, so never more often.
const val CODEC_QUIET_MS = 500L
// After the last playback notice, the screen reads the encoder again if nothing plays by then: music takes a moment
// to go quiet.
const val FRESH_MS = 1500L
private const val STEP_TIMEOUT_MS = 5000L
private const val DUMP_TIMEOUT_MS = 2000L
private const val QUALITY_WAIT_MS = 2000L // The hardware path takes a quality-only change a moment later.
private const val QUALITY_POLL_MS = 25L // How often a step reads the quality while it lands
private const val AGREE_POLL_MS = 25L // How often a lock reads the codecs right after a connection, until all are known

// Hidden from the SDK; reflection reaches them. An object initializes on first use, not when the app starts, and a
// lookup that fails is null: on a firmware without them the lock says so, rather than crashing.
private object Hidden {
    val getCodecStatus = find("getCodecStatus", BluetoothDevice::class.java)
    val setCodecConfigPreference =
        find("setCodecConfigPreference", BluetoothDevice::class.java, BluetoothCodecConfig::class.java)
    val getActiveDevice = find("getActiveDevice")
    val getBatteryLevel: Method? = try { // A pair's battery as it reports it, -1 when it doesn't.
        BluetoothDevice::class.java.getMethod("getBatteryLevel")
    } catch (e: Exception) {
        null
    }

    private fun find(name: String, vararg types: Class<*>): Method? = try {
        BluetoothA2dp::class.java.getMethod(name, *types)
    } catch (e: Exception) {
        null
    }
}

/** The app may read dumps: granted over adb, as the README says. */
fun Context.dumpable() = checkSelfPermission(Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED

private fun config(type: Int, rate: Int, bits: Int, quality: Long): BluetoothCodecConfig =
    BluetoothCodecConfig.Builder()
        .setCodecType(type)
        .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
        .setSampleRate(rate)
        .setBitsPerSample(bits)
        .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_STEREO)
        .setCodecSpecific1(quality)
        .build()

/**
 * How this phone encodes LDAC. Software (the Bluetooth stack: S25, Fold) needs the AAC hop and its mixer
 * follows the codec. Hardware (the audio DSP: Astra, Legion Tab) goes silent on any codec change while a stream runs
 * (the HAL can't reconfigure the offload path live), so it's changed only while paused; its mixer may be
 * fixed at 48 kHz.
 */
class Path(val hardware: Boolean, val hz: Int)

/**
 * Detects the path; needs DUMP and LDAC as the current codec. Null when it can't tell for sure, as after a dump that
 * timed out or came back without its A2DP part: the answer is kept for the firmware build, so no guesses, and a lock
 * asks again after each restart (detectionHolds).
 */
fun Context.detectPath(): Path? {
    if (!dumpable()) return null
    val software = dumpsys("bluetooth_manager") { parseSoftware(it) } ?: return null
    if (software) return Path(false, 44100)
    // Behind a fixed 48 kHz mixer, LDAC at 44.1 kHz means a second resample (48 → 44.1) in the DSP. Unread, the next
    // lock asks again rather than keeping 44.1 kHz for good.
    val mixer = a2dpMixerHz() ?: return null
    return Path(true, if (mixer == 48000) 48000 else 44100)
}

/**
 * From a Bluetooth dump: true for software LDAC, whose "A2DP LDAC State" block tells the encoder's quality mode; false
 * for hardware, which leaves no block (the Astra) or one with the codec's settings alone (the Legion Tab). Null when
 * the dump can't tell: it timed out, or ended without the adapter's A2DP status line, which the S25 and the Astra both
 * print ("A2dpOffloadEnabled: true"). Any "a2dp" won't do: the feature flags at the top of every dump have it. Read to
 * the end, and the last block counts: a device's name, which the adapter's part prints before it, may hold one.
 */
fun parseSoftware(r: BufferedReader): Boolean? {
    var a2dp = false
    var ldac = false // Inside an LDAC block
    var quality = false // The last LDAC block tells the quality mode
    while (true) {
        val l = r.readLine() ?: break
        if (l == "A2DP LDAC State:") {
            ldac = true
            quality = false
            continue
        }
        ldac = ldac && l.startsWith(" ")
        if (ldac && l.startsWith("  LDAC quality mode")) quality = true
        // dumpsys's own line when the service didn't finish: "*** SERVICE '…' DUMP TIMEOUT (2000ms) EXPIRED ***".
        if (l.startsWith("*** ") && "DUMP TIMEOUT" in l) return null
        if (!a2dp && l.trim() == "A2dpOffloadEnabled: true") a2dp = true // "false": no offload, so no evidence of it.
    }
    return if (quality) true else if (a2dp) false else null
}

/** The sample rate of the mixer thread feeding A2DP, from the audio_flinger dump (~10–16 ms). */
private fun a2dpMixerHz() = dumpsys("media.audio_flinger") { parseMixerHz(it) }

/** The A2DP mixer thread's rate in an audio_flinger dump; null without one, or with a rate it doesn't give. */
fun parseMixerHz(r: BufferedReader): Int? {
    var mixer = false
    var hz = 0
    while (true) {
        val l = r.readLine() ?: break
        when {
            l.startsWith("Output thread ") -> {
                mixer = l.endsWith("(MIXER):")
                hz = 0
            }
            l.startsWith("  Sample rate: ") -> hz = l.substring(15).substringBefore(' ').toIntOrNull() ?: 0
            mixer && l.startsWith("  Output devices:") && "BLUETOOTH_A2DP" in l -> return hz.takeIf { it > 0 }
        }
    }
    return null
}

/**
 * The media volume on Bluetooth headphones, in percent of its range, from the audio dump; without DUMP not even
 * tried. Stops reading after the media block, which comes early in the dump.
 */
fun Context.a2dpVolume() = if (dumpable()) dumpsys("audio") { parseA2dpVolume(it) } else null

/**
 * The media volume of A2DP in the audio dump's STREAM_MUSIC block, in percent of its range; 0 while muted; null
 * without the block or an A2DP entry. Samsung writes a step and its fine level, of ten times as many ("80 (bt_a2dp):
 * 4\36" of 15 and 150), which is the volume itself; stock Android the step alone ("80 (bt_a2dp): 4").
 */
fun parseA2dpVolume(r: BufferedReader): Int? {
    if (!skipTo(r, "- STREAM_MUSIC:")) return null
    var max = 0
    var muted = false
    while (true) {
        val l = r.readLine() ?: return null
        if (l.startsWith("- ")) return null // The next stream's block: none for A2DP in this one
        val t = l.trim()
        when {
            t == "Muted: true" -> muted = true
            t.startsWith("Max: ") -> max = t.substring(5).trim().toIntOrNull() ?: 0
            t.startsWith("Current: ") -> {
                val v = t.substringAfter("(bt_a2dp): ", "").substringBefore(',').trim()
                val step = v.substringBefore('\\').toIntOrNull()
                if (max <= 0 || step == null) return null
                if (muted) return 0
                val fine = v.substringAfter('\\', "").toIntOrNull()
                return (if (fine != null) fine * 100f / (max * 10) else step * 100f / max).roundToInt().coerceIn(0, 100)
            }
        }
    }
}

/**
 * Audio that plays to the headphones now: the rate its app hands it over at, and the rate of the mixer it goes
 * through, as read; no mixer for a stream on a direct output, which goes past it.
 */
class Music(val hz: Int, val mixerHz: Int? = null) {
    val direct get() = mixerHz == null
}

/**
 * The audio that plays to the headphones now, or null when none does, or none that can be told for sure. From one
 * audio_flinger dump, read as it comes, which playing music doesn't mind; without DUMP not even tried.
 */
fun Context.music(hardware: Boolean, codecHz: Int): Music? =
    if (dumpable()) dumpsys("media.audio_flinger") { parseMusic(it, hardware, codecHz) } else null

/** The output names in the audio_flinger dump that music reads for: the headphones', and a USB DAC's of either kind. */
const val A2DP_OUT = "BLUETOOTH_A2DP"
const val USB_OUT = "AUDIO_DEVICE_OUT_USB_"

/**
 * The audio that plays to a USB DAC now, as [music] reads it for the headphones: past the mixer on a direct output, or
 * through a mixer of its own rate, as on a hardware path. Without DUMP not even tried.
 */
fun Context.usbMusic(): Music? = if (!dumpable()) null else dumpsys("media.audio_flinger") {
    parseMusic(it, hardware = true, codecHz = 0, device = USB_OUT)
}

/**
 * What plays to A2DP ([device]; a USB DAC with [USB_OUT]) in an audio_flinger dump. On a [hardware] path a stream on a
 * direct output comes first: the one direct thread that is awake with a track that plays (a direct thread stays in the
 * dump while its app is paused). One that can't be told for sure, as two that play, or one without a rate, gives
 * nothing at all, rather than the mixer's audio in its place: Sample rate follows what this gives. Without a direct
 * stream, the audio on the one mixer thread that plays to A2DP: at whatever rate that mixer runs on a hardware path,
 * which is read with it, and only at [codecHz], LDAC's rate, on a software path, where the mixer follows the codec. Its
 * tracks that play count by what they are, as Android sorts sound: media first, then a game, then an app that names no
 * usage; not a notification, a ringtone or a call, nor a sound loaded whole, which isn't music, nor a track that is
 * paused, which Android may list as playing for a moment more. Nothing with two such threads, with tracks of one kind
 * at different rates, with a table that doesn't hold as many playing tracks as the thread tells, or from a dump its
 * timeout cut short before the input threads. A thread's part runs to the next thread's first line, not to the next
 * line from the first column: the phone's own audio layer writes such lines inside it. Each fact counts as first told,
 * as what follows the last thread isn't its own.
 */
fun parseMusic(r: BufferedReader, hardware: Boolean, codecHz: Int, device: String = A2DP_OUT): Music? {
    var direct = false
    var mixer = false // Inside a mixer thread's part
    var awake: Boolean? = null
    var ours: Boolean? = null // The thread plays to [device]
    var hz: Int? = null
    var told: Int? = null // The tracks that play, as the thread tells above its table; -1 where it lists some apart
    var seen = 0 // Those found in the table
    var rows: Boolean? = null // In the tracks' table; false once it ended, or with no track to find in it
    var live = true // Not for a thread that may be deadlocked: what it tells may be old
    var media = 0 // The rate of the media tracks that play: 0 for none, -1 for more than one rate
    var game = 0
    var plain = 0
    var directHz: Int? = null
    var mixed: Music? = null
    var mixedUnclear = false
    while (true) {
        val l = r.readLine()
        if (l == null || l.isNotEmpty() && !l[0].isWhitespace() && " thread 0x" in l) {
            val music = if (media != 0) media else if (game != 0) game else plain
            if (ours == true && direct && awake != false && told != 0) {
                if (!live || awake != true || seen != told || music < 0) return null
                if (music > 0) {
                    if (directHz != null || hz == null || hz <= 0) return null
                    directHz = hz
                }
            }
            if (ours == true && live && mixer && awake == true && (hardware || hz == codecHz)) {
                if (seen != told || music < 0) mixedUnclear = true
                else if (music > 0) {
                    if (mixed != null || hz == null || hz <= 0) mixedUnclear = true
                    else mixed = Music(music, hz)
                }
            }
            // Output threads come first: from the first input thread on, nothing in the dump is theirs.
            if (l == null || l.startsWith("Input thread ")) break
            val output = l.startsWith("Output thread ")
            // A USB DAC's bit-perfect output (Android 14 on) hands one stream on as it is, as a direct output does.
            direct = hardware && output &&
                (l.endsWith("(DIRECT):") || device == USB_OUT && l.endsWith("(BIT_PERFECT):"))
            mixer = output && l.endsWith("(MIXER):")
            live = true
            awake = null
            ours = null
            hz = null
            told = null
            seen = 0
            rows = null
            media = 0
            game = 0
            plain = 0
            continue
        }
        if (l.startsWith("*** ") && "DUMP TIMEOUT" in l) return null
        if (!direct && !mixer || ours == false) continue // Nor the rest of a thread that doesn't play to [device]
        when {
            l == "  Thread may be deadlocked" -> live = false
            awake == null && l.startsWith("  Standby: ") -> awake = l == "  Standby: no"
            hz == null && l.startsWith("  Sample rate: ") -> hz = l.substring(15).substringBefore(' ').toIntOrNull() ?: 0
            ours == null && l.startsWith("  Output devices:") -> ours = device in l
            l == "  The following tracks are in the active list but not in the track list" -> told = -1
            told == null -> told = activeTracks(l)
            rows == null -> rows = told > 0 && l.trimStart().startsWith("Type ") // The table's header, right below.
            rows == true -> {
                val t = l.trim().split(' ').filter { it.isNotEmpty() }
                // "[type] id yes|no pid/ uid session port state 0xflags format mask rate stream usage ...": a type
                // is one mark or two, as "F3 S" for a fast track of one sound; the state is the one before the flags,
                // the rate the third after them, the usage (hexadecimal) the fifth.
                val active = t.indexOfFirst { it == "yes" || it == "no" }
                val flags = t.indexOfFirst { it.startsWith("0x") }
                val rate = t.getOrNull(flags + 3)?.toIntOrNull()
                val usage = t.getOrNull(flags + 5)?.toIntOrNull(16)
                if (active !in 1..3 || t[active - 1].toIntOrNull() == null || flags <= active || rate == null || usage == null) {
                    rows = false // The table's end: what follows, as the thread's log of earlier tracks, isn't its rows.
                } else if (t[active] == "yes") {
                    seen++
                    val paused = t[flags - 1] == "P" || t[flags - 1] == "p" // Paused, or about to be: not music now.
                    val clip = "S" in t.subList(0, active - 1) // A static track: a sound loaded whole, as a click.
                    if (!paused && !clip) when (usage) {
                        1 -> media = if (rate > 0 && (media == 0 || media == rate)) rate else -1
                        14 -> game = if (rate > 0 && (game == 0 || game == rate)) rate else -1
                        0 -> plain = if (rate > 0 && (plain == 0 || plain == rate)) rate else -1
                    }
                }
            }
        }
    }
    return directHz?.let { Music(it) } ?: mixed.takeUnless { mixedUnclear }
}

/** The tracks that play, from a thread's "  1 Tracks of which 1 are active" or "  0 Tracks"; null for another line. */
private fun activeTracks(l: String): Int? {
    if (l.length < 3 || !l.startsWith("  ") || l[2] !in '0'..'9') return null // Most lines, without a copy of each
    if (l.substring(2).substringBefore(' ').toIntOrNull() == null) return null
    val rest = l.substring(2).substringAfter(' ', "")
    if (rest == "Tracks") return 0
    if (!rest.startsWith("Tracks of which ") || !rest.endsWith(" are active")) return null
    return rest.removePrefix("Tracks of which ").removeSuffix(" are active").toIntOrNull()
}

/** Reads up to and including [line]; false if the output ends first. */
private fun skipTo(r: BufferedReader, line: String): Boolean {
    while (true) if ((r.readLine() ?: return false) == line) return true
}

/** The steps and the LDAC rate they end on. */
class Plan(val steps: List<BluetoothCodecConfig>, val hz: Int)

private fun rateBit(hz: Int) = when (hz) {
    48000 -> SAMPLE_RATE_48000
    88200 -> SAMPLE_RATE_88200
    96000 -> SAMPLE_RATE_96000
    else -> SAMPLE_RATE_44100
}

/**
 * The rate Sample rate follows music to that plays at [music] Hz, on a direct output or through a mixer that follows
 * the codec: the music's own, where it is one of Sample rate's and one the headphones take for LDAC ([mask], the rates
 * they offer, as the codec's bits), so that a lock aiming there ends there. Also where LDAC is at that rate already:
 * Sample rate may stand elsewhere, as after music at another rate, and the next lock would then bring a resample.
 * Music above 96 kHz has no LDAC rate of its own: for it, the highest rate of its family the headphones take, which
 * goes into the music's a whole number of times (176.4 → 88.2 or 44.1, 192 → 96 or 48). Null for none.
 */
fun matchRate(music: Int, mask: Int): Int? {
    val rates = when (music) {
        176400, 352800 -> intArrayOf(88200, 44100)
        192000, 384000 -> intArrayOf(96000, 48000)
        else -> intArrayOf(music)
    }
    return rates.firstOrNull { it in Rate.HZ && (mask and rateBit(it)) != 0 }
}

/**
 * Whether LDAC at [codecHz] is the best there is for music at [music] Hz, above its rates: at the one [matchRate]
 * gives for it, the music is still resampled, and no Sample rate avoids that.
 */
fun atTopRate(music: Int, codecHz: Int, mask: Int) = music > 96000 && matchRate(music, mask) == codecHz

/**
 * The rate a lock aims at: [want], else the first of its fallbacks that [offered] says the headphones take — within
 * the family first (88.2 → 44.1, 96 → 48), then the other — else [want] after all.
 */
fun pickRate(want: Int, offered: (Int) -> Boolean): Int {
    val order = when (want) {
        96000 -> intArrayOf(96000, 48000, 44100)
        88200 -> intArrayOf(88200, 44100, 48000)
        48000 -> intArrayOf(48000, 44100)
        else -> intArrayOf(44100, 48000)
    }
    return order.firstOrNull(offered) ?: want
}

/** The detour's rate: the lowest its codec offers on these headphones, 44.1 kHz where offered; 0 for none. */
fun detourRate(mask: Int) = Integer.lowestOneBit(mask)

/** The bit depths [s] offers for LDAC, as the codec's bits; 0 where unread. */
fun ldacBits(s: BluetoothCodecStatus?) = s?.codecsSelectableCapabilities?.firstOrNull { it.isLdac }?.bitsPerSample ?: 0

/** The bit depth a lock ends on, from those [offered]: 24, or 32 where 32 is offered and 24 isn't (the Legion Tab). */
fun lockDepth(offered: Int) =
    if (offered and BITS_PER_SAMPLE_24 == 0 && offered and BITS_PER_SAMPLE_32 != 0) 32 else 24

/**
 * Builds the steps to LDAC at [want] Hz and quality [q] from the phone's path and what the headphones can select.
 * Software or unknown: AAC → 32-bit → 24-bit, or AAC → 32-bit where that's the depth ([lockDepth]). Hardware: one LDAC
 * change. Null for headphones that don't offer LDAC, or whose codecs can't be read: a detour via AAC or SBC would then
 * leave them there, worse off than before.
 */
fun plan(s: BluetoothCodecStatus?, path: Path?, want: Int, q: Long): Plan? {
    val caps = s?.codecsSelectableCapabilities ?: return null
    val ldac = caps.firstOrNull { it.isLdac } ?: return null
    val hz = pickRate(want) { (ldac.sampleRate and rateBit(it)) != 0 }
    val rate = rateBit(hz)
    val depth = if (lockDepth(ldac.bitsPerSample) == 32) BITS_PER_SAMPLE_32 else BITS_PER_SAMPLE_24
    if (path?.hardware == true) return Plan(listOf(config(SOURCE_CODEC_TYPE_LDAC, rate, depth, q)), hz)
    // A different codec forces a fresh stream; SBC is the fallback all headphones have. At a rate the headphones offer
    // for it: at another, the step waits for a rate that never comes, and the lock ends on that codec. Neither offered:
    // no detour, rather than one that can't finish.
    val via = caps.firstOrNull { it.codecType == SOURCE_CODEC_TYPE_AAC }
        ?: caps.firstOrNull { it.codecType == SOURCE_CODEC_TYPE_SBC } ?: return null
    val viaRate = detourRate(via.sampleRate).takeIf { it != 0 } ?: return null
    val steps = ArrayList<BluetoothCodecConfig>(3)
    steps += config(via.codecType, viaRate, BITS_PER_SAMPLE_16, 0)
    // The 32 → 24-bit change makes the S25's stack pass the quality on; skipped where 32-bit isn't offered.
    if (depth != BITS_PER_SAMPLE_32 && (ldac.bitsPerSample and BITS_PER_SAMPLE_32) != 0) {
        steps += config(SOURCE_CODEC_TYPE_LDAC, rate, BITS_PER_SAMPLE_32, q)
    }
    steps += config(SOURCE_CODEC_TYPE_LDAC, rate, depth, q)
    return Plan(steps, hz)
}

/** Reflection wraps the real exception (a SecurityException when not paired); unwrap it. */
private fun call(m: Method, a2dp: BluetoothA2dp, vararg args: Any): Any? =
    try {
        m.invoke(a2dp, *args)
    } catch (e: InvocationTargetException) {
        throw e.cause ?: e
    }

/** The headphones' battery in percent, as they report it to the phone; null when they don't, or it can't be read. */
fun BluetoothDevice.battery(): Int? = try {
    Hidden.getBatteryLevel?.invoke(this) as Int?
} catch (e: Exception) {
    null
}?.takeIf { it in 0..100 }

/** The codec status, or null where it can't be read, as on a firmware without the hidden call. */
fun BluetoothA2dp.codecStatus(d: BluetoothDevice) =
    Hidden.getCodecStatus?.let { call(it, this, d) as BluetoothCodecStatus? }

/**
 * Whether the phone and the headphones have agreed on their codecs: until SBC, which every pair has, is among them,
 * Android drops a codec change without a word ("must have mandatory codec before changing"), as right after a
 * connection, where LDAC can be listed before it.
 */
val BluetoothCodecStatus.agreed get() = codecsSelectableCapabilities.any { it.codecType == SOURCE_CODEC_TYPE_SBC }

/** The codec status once [agreed], read again until it is, for STEP_TIMEOUT_MS at most; null if it never was. */
fun BluetoothA2dp.agreedStatus(d: BluetoothDevice): BluetoothCodecStatus? =
    untilAgreed({ codecStatus(d) }, { it.agreed }, { SystemClock.elapsedRealtime() }, { Thread.sleep(it) })

/**
 * The first [read] that is [agreed], read again every AGREE_POLL_MS for [limitMs] at most; null if none was. [now] and
 * [sleep] are the clock and the wait.
 */
internal fun <T : Any> untilAgreed(
    read: () -> T?,
    agreed: (T) -> Boolean,
    now: () -> Long,
    sleep: (Long) -> Unit,
    limitMs: Long = STEP_TIMEOUT_MS,
): T? {
    val end = now() + limitMs
    while (true) {
        val s = read()
        if (s != null && agreed(s)) return s
        if (now() >= end) return null
        sleep(AGREE_POLL_MS)
    }
}

private fun BluetoothCodecConfig?.matches(t: BluetoothCodecConfig?) = this != null && t != null &&
    codecType == t.codecType && sampleRate == t.sampleRate && bitsPerSample == t.bitsPerSample

/**
 * The headphones Android plays media to. Its answer stands, none included: with two pairs connected, the first isn't
 * necessarily the one. Only when it can't be asked is a pair taken, and then only the one and only.
 */
fun Context.activeHeadphones(a2dp: BluetoothA2dp): BluetoothDevice? {
    if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
    val m = Hidden.getActiveDevice ?: return a2dp.connectedDevices.singleOrNull()
    return try {
        m.invoke(a2dp) as BluetoothDevice?
    } catch (e: Exception) {
        a2dp.connectedDevices.singleOrNull()
    }
}

/** This app is paired with [d] as a companion device. */
fun Context.isPaired(d: BluetoothDevice) = getSystemService(CompanionDeviceManager::class.java).myAssociations
    .any { it.deviceMacAddress?.toString().equals(d.address, ignoreCase = true) }

/** A sample rate as every screen shows it: "44.1 kHz", "96 kHz", "22.05 kHz", exact and without trailing zeros. */
fun khz(hz: Int) = if (hz % 1000 == 0) "${hz / 1000} kHz" else "${hz / 1000.0} kHz"

/** "44.1 kHz 24-bit · Stereo · 909 kb/s": the format as one unit, then the rest; kbps only when known. */
fun specText(hz: Int, bits: Int, mode: String, kbps: Int = 0) =
    if (kbps > 0) "${khz(hz)} $bits-bit · $mode · $kbps kb/s" else "${khz(hz)} $bits-bit · $mode"

val BluetoothCodecConfig.isLdac get() = codecType == SOURCE_CODEC_TYPE_LDAC

val BluetoothCodecConfig.codecLabel
    get() = when (codecType) {
        SOURCE_CODEC_TYPE_SBC -> "SBC"
        SOURCE_CODEC_TYPE_AAC -> "AAC"
        SOURCE_CODEC_TYPE_APTX -> "aptX"
        SOURCE_CODEC_TYPE_APTX_HD -> "aptX HD"
        SOURCE_CODEC_TYPE_LDAC -> "LDAC"
        // A maker's own number, as 7 for aptX Adaptive on the Legion Tab: Android's name for it, from Android 15.
        else -> (if (Build.VERSION.SDK_INT >= 35) extendedCodecType?.codecName?.takeIf { it.isNotBlank() } else null)
            ?: "Codec $codecType"
    }

val BluetoothCodecConfig.hz
    get() = when (sampleRate) {
        SAMPLE_RATE_44100 -> 44100
        SAMPLE_RATE_48000 -> 48000
        SAMPLE_RATE_88200 -> 88200
        SAMPLE_RATE_96000 -> 96000
        SAMPLE_RATE_176400 -> 176400
        SAMPLE_RATE_192000 -> 192000
        else -> 0
    }

val BluetoothCodecConfig.bits
    get() = when (bitsPerSample) {
        BITS_PER_SAMPLE_16 -> 16
        BITS_PER_SAMPLE_24 -> 24
        BITS_PER_SAMPLE_32 -> 32
        else -> 0
    }

val BluetoothCodecConfig.mode get() = if (channelMode == BluetoothCodecConfig.CHANNEL_MODE_MONO) "Mono" else "Stereo"

fun BluetoothCodecConfig.label() = "$codecLabel · ${specText(hz, bits, mode)}"

/**
 * What the stack reports of the codec, for [verdict]: plain values, so it's tested off the phone. [depth]: the bit
 * depth a lock ends on here ([lockDepth]).
 */
class Reported(val ldac: Boolean, val hz: Int, val bits: Int, val quality: Long, val depth: Int = 24)

/** [offered]: the bit depths offered for LDAC, as [ldacBits] reads them. */
fun BluetoothCodecConfig?.reported(offered: Int) =
    this?.let { Reported(isLdac, hz, bits, codecSpecific1, lockDepth(offered)) }

/**
 * A lock's state as the service and the screen both tell it: [verdict]'s answer. Plain numbers, as Quality's:
 * an enum's `when` costs a class in every file that asks.
 */
object Verdict {
    const val LOCKED = 0 // The encoder itself runs at the rate and quality.
    const val REPORTED = 1 // The hardware path's report matches, quality included: faithful there, unconfirmed by the chip.
    const val NOT_LOCKED = 2
    const val UNVERIFIED = 3 // A software encoder, or one not known yet, that the dump should have shown and didn't.
    const val NO_DUMP = 4 // Rate and bits match, but without DUMP nothing reads the encoder or tells which one it is.
}

/**
 * Whether a lock at [hz] and quality [q] holds: from the encoder [e] where the dump has it, from the report [r] on a
 * known [hardware] path, where it's faithful. Elsewhere the report's quality says nothing: on the S25 it can read 1000
 * while the encoder runs adaptive, so a match of rate and bits alone is never a lock. [dump]: DUMP is granted.
 */
fun verdict(e: Encoder?, r: Reported?, hz: Int, q: Long, hardware: Boolean, dump: Boolean): Int = when {
    r == null || !r.ldac -> Verdict.NOT_LOCKED
    hardware -> if (r.hz == hz && r.bits == r.depth && r.quality == q) Verdict.REPORTED else Verdict.NOT_LOCKED
    e != null -> if (e.lockedAt(hz, q, r.depth)) Verdict.LOCKED else Verdict.NOT_LOCKED
    r.hz != hz || r.bits != r.depth -> Verdict.NOT_LOCKED // No encoder to ask, but the format alone says no.
    dump -> Verdict.UNVERIFIED
    else -> Verdict.NO_DUMP
}

/**
 * Clears the rates [tried] as music plays at [to]. Those at other rates: a lock that failed there may have met a sound
 * of the app before, and one goes again once that music is back. The music's own only where LDAC stands at it, as after
 * a lock that held: one that failed for the music that still plays would pause it again and again.
 */
fun forget(tried: MutableSet<Int>, to: Int?, r: Reported?) {
    if (to != null) tried.retainAll { it == to && !(r?.ldac == true && r.hz == to) }
}

/**
 * The rate Auto lock locks at now, or null for no lock. At the [first] look since the headphones connected: [want],
 * Sample rate's, unless the report [r] says LDAC holds there already, as far as a report alone can tell ([verdict]
 * without the encoder): the rate and depth, and on a [hardware] path the quality too. A connection sets LDAC up anew,
 * so it doesn't then, but a look again on the same connection, as after Android started the app again, may find it.
 * Later: [to], the rate Sample rate followed the music to, where LDAC is on at another rate. Don't retry a rate in
 * [tried] while that music plays: a lock may pause it. What music at another rate clears: [forget].
 */
fun autoLock(first: Boolean, r: Reported?, want: Int, q: Long, hardware: Boolean, to: Int?, tried: Set<Int> = emptySet()): Int? = when {
    first -> want.takeIf { it !in tried && verdict(null, r, want, q, hardware, false) == Verdict.NOT_LOCKED }
    to == null || r == null || !r.ldac || r.hz == to || to in tried -> null
    else -> to
}

/** Sends [key] as a headset's button does: Android hands it to the app that plays, or that played last. */
fun AudioManager.press(key: Int) {
    dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
    dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
}

/** Playback started between the check before a lock and its first change: nothing was changed. */
class PlaybackStarted : Exception()

/** Runs the hop on the calling thread, which it blocks; throws if a step isn't confirmed in time. */
class Hop(
    private val ctx: Context,
    private val a2dp: BluetoothA2dp,
    private val device: BluetoothDevice,
    private val steps: List<BluetoothCodecConfig>,
    private val resend: Boolean, // Also send a step that already matches (its quality may not have landed).
    private val readable: Boolean, // The stack reports the quality faithfully (hardware): a step waits for it too.
    private val pauseRequired: Boolean, // No first change during playback: hardware silences, and unknown may be hardware.
) : BroadcastReceiver() {
    // A step's target and its latch, published as one: a late broadcast for the step before can't end this wait.
    private class Waiting(val target: BluetoothCodecConfig) {
        val done = CountDownLatch(1)
    }

    @Volatile private var waiting: Waiting? = null

    override fun onReceive(c: Context, i: Intent) {
        val w = waiting ?: return
        if (i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) == device &&
            i.getParcelableExtra(BluetoothCodecStatus.EXTRA_CODEC_STATUS, BluetoothCodecStatus::class.java)
                ?.codecConfig.matches(w.target)
        ) w.done.countDown()
    }

    /** Reads the reported quality until it's [t]'s, within QUALITY_WAIT_MS; false if it never got there. */
    private fun settled(t: BluetoothCodecConfig): Boolean {
        val end = SystemClock.elapsedRealtime() + QUALITY_WAIT_MS
        while (a2dp.codecStatus(device)?.codecConfig?.codecSpecific1 != t.codecSpecific1) {
            if (SystemClock.elapsedRealtime() >= end) return false
            Thread.sleep(QUALITY_POLL_MS)
        }
        return true
    }

    /** Returns one line for the log: each step's time in µs and what ended its wait. */
    @SuppressLint("MissingPermission") // Only run by LockService, after its BLUETOOTH_CONNECT check.
    fun run(): String {
        val set = Hidden.setCodecConfigPreference
            ?: throw IllegalStateException(ctx.getString(R.string.no_codec_changes))
        // Only a sender holding BLUETOOTH_PRIVILEGED (the Bluetooth stack) can end a wait.
        ctx.registerReceiver(
            this, IntentFilter(ACTION_CODEC_CONFIG_CHANGED), Manifest.permission.BLUETOOTH_PRIVILEGED, null,
            Context.RECEIVER_EXPORTED,
        )
        val s = StringBuilder()
        var changed = false // A change was sent: from then on the hop goes on, as one stopped halfway leaves AAC on.
        try {
            for ((n, t) in steps.withIndex()) {
                val t0 = SystemClock.elapsedRealtimeNanos()
                val w = Waiting(t)
                waiting = w
                val cur = a2dp.codecStatus(device)?.codecConfig
                val already = cur.matches(t) // Codec, rate and bits: no broadcast will come, so don't wait for one.
                val same = already && cur?.codecSpecific1 == t.codecSpecific1
                if (!same || resend) {
                    // Not to a pair that stopped being the one playing: the rest of the hop changes nothing heard.
                    check(ctx.activeHeadphones(a2dp) == device) { ctx.getString(R.string.switched_text) }
                    // Asked again right before the first change sent, which needn't be the first step's (it may match
                    // already): music may have started since the check before the hop.
                    if (pauseRequired && !changed && a2dp.isA2dpPlaying(device)) throw PlaybackStarted()
                    call(set, a2dp, device, t)
                    changed = true
                }
                var how = when {
                    same && !resend -> "already, not sent"
                    // Only the quality changes, as HIGH → MID: no broadcast either; the report follows a moment later.
                    already && readable -> if (settled(t)) "quality" else "quality not seen"
                    already -> "already"
                    w.done.await(STEP_TIMEOUT_MS, TimeUnit.MILLISECONDS) -> "broadcast"
                    a2dp.codecStatus(device)?.codecConfig.matches(t) -> "status"
                    else -> throw IllegalStateException(ctx.getString(R.string.step_unconfirmed, n + 1))
                }
                // On the hardware path a new rate or bit depth lands first, its quality can follow: wait for that too.
                // At once when it's there already.
                if (readable && !already && !settled(t)) how += ", quality not seen"
                if (n > 0) s.append(", ")
                s.append(n + 1).append(": ").append((SystemClock.elapsedRealtimeNanos() - t0) / 1000).append(" µs ").append(how)
            }
        } catch (e: Exception) {
            // A detour stopped halfway leaves its codec on: the last step once more, unconfirmed. A hop of one step
            // (hardware) has none to undo, and its step again would be a second change, maybe during playback. Not
            // to a pair that stopped being the one playing, as above, nor with Bluetooth gone, where none is.
            if (changed && steps.size > 1) {
                try {
                    if (ctx.activeHeadphones(a2dp) == device) call(set, a2dp, device, steps.last())
                } catch (again: Exception) {
                    Log.w(TAG, "Last step again", again)
                }
            }
            throw e
        } finally {
            waiting = null
            ctx.unregisterReceiver(this)
        }
        return s.toString()
    }
}

class Encoder(val hz: Int, val bits: Int, val mode: String, val quality: String, val kbps: Int) {
    // The mode, not the kbps: HIGH runs at 909 kb/s at 44.1 kHz, MID at 606.
    fun lockedAt(hz: Int, q: Long, depth: Int = 24) = this.hz == hz && bits == depth && quality == Quality.name(q)

    override fun toString() = "LDAC · ${specText(hz, bits, mode, kbps)} · $quality"
}

/** Runs dumpsys for one service and hands its output to [read], which may stop early; null on any failure. */
internal fun <T> dumpsys(service: String, timeoutMs: Long = DUMP_TIMEOUT_MS, read: (BufferedReader) -> T?): T? {
    require(timeoutMs > 0) { "Dump timeout must be positive" }
    val p = try {
        // stderr joins stdout, which is read: a full, unread stderr pipe could otherwise stall the dump.
        // -T: at most 2 s, or a caller's remaining budget, not dumpsys's default 10.
        ProcessBuilder("dumpsys", "-T", minOf(timeoutMs, DUMP_TIMEOUT_MS).toString(), service).redirectErrorStream(true).start()
    } catch (e: Exception) {
        Log.w(TAG, "dumpsys $service: no start", e)
        return null
    }
    return try {
        read(p.inputStream.bufferedReader(StandardCharsets.UTF_8)) // destroy() below closes the stream
    } catch (e: Exception) { // Whatever a reader of a phone maker's text may throw: nothing is shown then.
        Log.w(TAG, "dumpsys $service", e)
        null
    } finally {
        p.destroy() // Stops the dump once [read] has what it needs.
    }
}

/**
 * The LDAC encoder's real state from dumpsys, or null: without DUMP (granted over adb) not even tried.
 * Stops reading after the LDAC block: a full dump costs ~260 ms on the S25.
 * Null for offloaded LDAC too: no block in the dump (the Astra), or one without the encoder's lines (the Legion Tab).
 */
fun Context.ldacEncoder() = if (dumpable()) dumpsys("bluetooth_manager") { parseLdac(it) } else null

/** The encoder block of a Bluetooth dump, or null without one. */
fun parseLdac(r: BufferedReader): Encoder? {
    if (!skipTo(r, "A2DP LDAC State:")) return null
    var hz = 0
    var bits = 0
    var mode = "Stereo"
    var quality = "?"
    while (true) {
        val l = r.readLine() ?: break
        when {
            l.startsWith("  Config: ") -> { // "  Config: Rate=44100 Bits=24 Mode=STEREO"
                hz = l.substringAfter("Rate=").substringBefore(' ').toIntOrNull() ?: 0
                bits = l.substringAfter("Bits=").substringBefore(' ').toIntOrNull() ?: 0
                if (l.endsWith("MONO")) mode = "Mono"
            }
            l.startsWith("  LDAC quality mode") -> quality = l.substringAfter(": ").trim()
            l.startsWith("  LDAC transmission bitrate") ->
                return Encoder(hz, bits, mode, quality, l.substringAfter(": ").trim().toIntOrNull() ?: 0)
            !l.startsWith(" ") -> break
        }
    }
    return null
}

/**
 * Whether the app that gets the play and pause keys plays (true) or waits (false), as a paused one does; [idle]
 * without such an app, as right after a restart; null without DUMP or when the read failed. The media session
 * service's dump, not Bluetooth's: 4–20 KB, ~20 ms, and it stops at that app's state.
 */
fun Context.mediaPlaying(timeoutMs: Long = DUMP_TIMEOUT_MS, idle: Boolean? = null) =
    if (dumpable()) dumpsys("media_session", timeoutMs) { parsePlaying(it, idle) } else null

const val SLEEP_WAIT_MS = 5000L // How long a lock waits for the stream to sleep after a pause: its standby delay is about 3 s
// Auto lock's: a sound that starts as one app goes to the next keeps the stream awake longer, about 7 s on a Legion Tab
const val AUTO_SLEEP_WAIT_MS = 10_000L
const val SLEEP_POLL_MS = 25L // How often the wait asks whether the stream sleeps
const val PLAYING_CHECK_MS = 500L // How often the wait asks again whether the music plays

/**
 * After a pause the Bluetooth stream is still awake for its standby delay (about 3 s on a RedMagic, measured), and a
 * hardware encoder takes no change until it sleeps. True once it does, within [limitMs], so a lock tapped right after
 * a pause waits for that and goes on; false where it must refuse: the music plays (or plays again meanwhile), it
 * can't be told from a pause ([playing] null: no DUMP, or the read failed), or the stream stays awake. The
 * suppliers are asked as the wait goes on; [playing] gets the remaining budget for its read, and a late answer
 * cannot allow a lock. [now] and [sleep] are the clock and the wait.
 */
fun waitForSleep(
    awake: () -> Boolean,
    playing: (Long) -> Boolean?,
    now: () -> Long,
    sleep: (Long) -> Unit,
    limitMs: Long = SLEEP_WAIT_MS,
): Boolean {
    val end = now() + limitMs
    val first = end - now()
    if (first <= 0 || playing(first) != false || now() >= end) return false
    var asked = now()
    while (now() < end) {
        if (!awake()) return now() < end
        val left = end - now()
        if (left <= 0) break
        sleep(minOf(SLEEP_POLL_MS, left))
        val at = now()
        if (at < end && at - asked >= PLAYING_CHECK_MS) {
            if (playing(end - at) != false) return false
            asked = now()
        }
    }
    return false
}

/**
 * From a media session dump: the session named in "Media button session is <package>/<tag>/<n> (userId=0)", then its
 * own block's "state=PlaybackState {state=PLAYING(3), …". Buffering, seeking or skipping counts as playing; stopped
 * as waiting, as Play starts it again; none, an error or no state at all as nothing to control: [idle], as with no such
 * session.
 */
fun parsePlaying(r: BufferedReader, idle: Boolean? = null): Boolean? {
    var id = ""
    var mine = false
    while (true) {
        // The end gives null, also of a dump its timeout cut short: dumpsys's own line is the last, so not looked for.
        val l = r.readLine() ?: return null
        if (id.isEmpty()) {
            if (l.startsWith("  Media button session is ")) {
                id = l.removePrefix("  Media button session is ").substringBefore(" (userId")
                if ('/' !in id) return idle // "null": no app takes the keys.
            }
            continue
        }
        val t = l.trim()
        if (t.endsWith(")") && " $id (userId" in t) mine = true // The block's first line: "<tag> <id> (userId=0)".
        else if (mine && t.startsWith("state=")) {
            return when (t.substringAfter("state=PlaybackState {state=", "").substringAfter('(').substringBefore(')').toIntOrNull()) {
                3, 4, 5, 6, 8, 9, 10, 11 -> true
                1, 2 -> false
                else -> idle
            }
        }
    }
}
