package nl.stouthart.intact

import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_192000
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_44100
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_48000
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_88200
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_96000
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

/** The dump parsers, the rate fallback and the quality names, as the devices print and use them. */
class ParseTest {
    private fun dump(vararg lines: String) = BufferedReader(StringReader(lines.joinToString("\n")))

    private fun parseDirectHz(r: BufferedReader) = parseMusic(r, hardware = true, codecHz = 0)?.takeIf { it.direct }?.hz

    private fun parseMixedHz(r: BufferedReader, codecHz: Int) = parseMusic(r, hardware = false, codecHz = codecHz)?.hz

    // The S25's block, as `dumpsys bluetooth_manager` prints it while LDAC plays.
    private val ldacHigh = arrayOf(
        "A2DP State:",
        "A2DP LDAC State:",
        "  Config: Rate=44100 Bits=24 Mode=STEREO",
        "  LDAC quality mode                                       : HIGH",
        "  LDAC transmission bitrate (Kbps)                        : 909",
        "AVRCP State:",
    )

    @Test
    fun encoderAtHigh() {
        val e = parseLdac(dump(*ldacHigh))!!
        assertEquals(44100, e.hz)
        assertEquals(24, e.bits)
        assertEquals("Stereo", e.mode)
        assertEquals("HIGH", e.quality)
        assertEquals(909, e.kbps)
        assertTrue(e.lockedAt(44100, Quality.HIGH))
        assertFalse(e.lockedAt(44100, Quality.MID))
        assertFalse(e.lockedAt(48000, Quality.HIGH))
    }

    @Test
    fun encoderAtMidAndAdaptive() {
        val mid = parseLdac(
            dump("A2DP LDAC State:", "  Config: Rate=48000 Bits=24 Mode=STEREO", "  LDAC quality mode : MID",
                "  LDAC transmission bitrate (Kbps) : 660"),
        )!!
        assertTrue(mid.lockedAt(48000, Quality.MID))
        val abr = parseLdac(
            dump("A2DP LDAC State:", "  Config: Rate=44100 Bits=24 Mode=STEREO", "  LDAC quality mode : ABR",
                "  LDAC transmission bitrate (Kbps) : 330"),
        )!!
        assertFalse(abr.lockedAt(44100, Quality.HIGH))
        assertFalse(abr.lockedAt(44100, Quality.MID))
    }

    @Test
    fun encoderMissingOrCut() {
        assertNull(parseLdac(dump("A2DP State:", "AVRCP State:")))
        assertNull(parseLdac(dump())) // Hardware LDAC, or no DUMP: nothing to read.
        // The block ends before its bitrate line: no encoder rather than one with zeros.
        assertNull(parseLdac(dump("A2DP LDAC State:", "  Config: Rate=44100 Bits=24 Mode=STEREO", "AVRCP State:")))
        // A garbled number reads as 0, never a crash.
        assertEquals(0, parseLdac(dump("A2DP LDAC State:", "  LDAC transmission bitrate (Kbps) : x"))!!.kbps)
    }

    @Test
    fun specLine() {
        // The format as one unit, its bit depth with a hyphen, then the rest; as the other app writes a format.
        assertEquals("44.1 kHz 24-bit · Stereo · 909 kb/s", specText(44100, 24, "Stereo", 909))
        assertEquals("96 kHz 24-bit · Stereo", specText(96000, 24, "Stereo"))
        assertEquals("88.2 kHz 32-bit · Mono · 909 kb/s", specText(88200, 32, "Mono", 909))
    }

    @Test
    fun mediaSession() {
        // The Astra's dump, cut short: a music app gets the keys; the phone's own call session comes first, the
        // Bluetooth stack's after it.
        val astra = arrayOf(
            "Global priority session is com.android.server.telecom/HeadsetMediaButton/1 (userId=0)",
            "  HeadsetMediaButton com.android.server.telecom/HeadsetMediaButton/1 (userId=0)",
            "    state=null",
            "  Media button session is com.example.music/media-session/12 (userId=0)",
            "  Sessions Stack - have 2 sessions:",
            "    media-session com.example.music/media-session/12 (userId=0)",
            "      package=com.example.music",
            "      state=PlaybackState {state=PLAYING(3), position=289183, buffered position=0, speed=1.0}",
            "    BluetoothMediaBrowserService com.android.bluetooth/BluetoothMediaBrowserService/8 (userId=0)",
            "      state=PlaybackState {state=ERROR(7), position=0, buffered position=0, speed=0.0}",
        )
        assertEquals(true, parsePlaying(dump(*astra)))
        val paused = astra.copyOf().also { it[7] = "      state=PlaybackState {state=PAUSED(2), position=289183}" }
        assertEquals(false, parsePlaying(dump(*paused)))
        val stopped = astra.copyOf().also { it[7] = "      state=PlaybackState {state=STOPPED(1), position=0}" }
        assertEquals(false, parsePlaying(dump(*stopped)))
        val buffering = astra.copyOf().also { it[7] = "      state=PlaybackState {state=BUFFERING(6), position=0}" }
        assertEquals(true, parsePlaying(dump(*buffering)))
        // Nothing to control: no app takes the keys, its state is none or an error, or there's no state at all.
        assertNull(parsePlaying(dump("  Media button session is null", "  Sessions Stack - have 0 sessions:")))
        assertNull(parsePlaying(dump(*astra.copyOf().also { it[7] = "      state=PlaybackState {state=NONE(0)}" })))
        assertNull(parsePlaying(dump(*astra.copyOf().also { it[7] = "      state=null" })))
        assertNull(parsePlaying(dump(*astra.copyOfRange(0, 6))))
        assertNull(parsePlaying(dump("*** SERVICE 'media_session' DUMP TIMEOUT (2000ms) EXPIRED ***")))
    }

    @Test
    fun withNoMusicAppToAskTheCallerSaysWhetherItPlays() {
        // Right after a restart no app takes the keys.
        val none = arrayOf("  Media button session is null", "  Sessions Stack - have 0 sessions:")
        assertEquals(false, parsePlaying(dump(*none), idle = false))
        assertEquals(true, parsePlaying(dump(*none), idle = true))
        // A read that failed stays unknown.
        assertNull(parsePlaying(dump("*** SERVICE 'media_session' DUMP TIMEOUT (2000ms) EXPIRED ***"), idle = false))
        assertNull(parsePlaying(dump("Global priority session is null"), idle = false))
    }

    @Test
    fun softwareOrHardware() {
        assertEquals(true, parseSoftware(dump(*ldacHigh)))
        // The Astra's dump: feature flags, the adapter's A2DP status, and no LDAC block.
        val astra = arrayOf("\t[■]: a2dp_cleanup_on_remove_device", "\t[ ]: a2dp_version14", "  A2dpOffloadEnabled: true", "  A2DP")
        assertEquals(false, parseSoftware(dump(*astra)))
        // The Legion Tab's: offloaded too, with an LDAC block that has the codec's settings and no encoder lines.
        val legion = arrayOf(
            "  A2dpOffloadEnabled: true",
            "A2DP LDAC State:",
            "  Priority: 1000000",
            "  Config: Rate=44100 Bits=32 Mode=STEREO",
            "  Selectable: Rate=44100|48000|88200|96000 Bits=32 Mode=STEREO",
            "  Local capability: Rate=44100|48000|88200|96000 Bits=32 Mode=STEREO",
            "",
            "A2DP APTX-ADAPTIVE State:",
        )
        assertEquals(false, parseSoftware(dump(*legion)))
        assertNull(parseLdac(dump(*legion)))
        // Another codec's quality line after that block isn't LDAC's.
        assertEquals(false, parseSoftware(dump(*legion, "  LDAC quality mode : HIGH")))
        // A device's name with line breaks in it, in the adapter's part before the real block, can't pass for it.
        val named = arrayOf("  Bonded devices:", "    XX:XX:XX:A1:B2:C3 [BR/EDR] Buds", "A2DP LDAC State:", "  LDAC quality mode : HIGH")
        assertEquals(false, parseSoftware(dump(*named, *legion)))
        assertEquals(true, parseSoftware(dump(*named, *ldacHigh)))
        // No offload, and no LDAC block yet: software that hasn't started its encoder, not hardware.
        assertNull(parseSoftware(dump("\t[■]: a2dp_cleanup_on_remove_device", "  A2dpOffloadEnabled: false", "  A2DP")))
        // A field that only ends in the name isn't the adapter's status line.
        assertNull(parseSoftware(dump("    mA2dpOffloadEnabled: true")))
        // Neither: a dump that ran out of time, or one cut off after the flags, isn't evidence of hardware.
        assertNull(parseSoftware(dump(*astra.copyOfRange(0, 2))))
        assertNull(parseSoftware(dump("  A2dpOffloadEnabled: true", "*** SERVICE 'bluetooth_manager' DUMP TIMEOUT (2000ms) EXPIRED ***")))
        assertNull(parseSoftware(dump("Bluetooth Status", "  enabled: true")))
        assertNull(parseSoftware(dump()))
    }

    @Test
    fun mixerRate() {
        // The S25's format: other mixers first, the A2DP one later.
        val flinger = dump(
            "Output thread 0xb40000763219a4e0, name AudioOut_D, tid 3016, type 0 (MIXER):",
            "  Sample rate: 48000 Hz",
            "  Output devices:  (Empty device types)",
            "Output thread 0xb4000076317684e0, name AudioOut_15, tid 3067, type 1 (DIRECT):",
            "  Sample rate: 96000 Hz",
            "  Output devices: 0x80000080 (BLUETOOTH_A2DP)",
            "Output thread 0xb40000762a60e4e0, name AudioOut_1D, tid 3097, type 0 (MIXER):",
            "  Sample rate: 44100 Hz",
            "  Output devices: 0x80000080 (BLUETOOTH_A2DP)",
        )
        assertEquals(44100, parseMixerHz(flinger)) // The mixer's, not the direct thread's.
        assertNull(parseMixerHz(dump("Output thread 0x1, name AudioOut_D, tid 1, type 0 (MIXER):", "  Sample rate: 48000 Hz")))
        assertNull(
            parseMixerHz(
                dump("Output thread 0x1, name A, tid 1, type 0 (MIXER):", "  Output devices: 0x80 (BLUETOOTH_A2DP)"),
            ),
        ) // No rate given: unknown, not 0.
    }

    @Test
    fun theHeadphonesMediaVolumeIsReadAsAPercent() {
        fun music(current: String, muted: Boolean = false, max: Int = 15) = dump(
            "- STREAM_VOICE_CALL:",
            "   Max: 5",
            "   Current: 80 (bt_a2dp): 2",
            "- STREAM_MUSIC:",
            "   Muted: $muted",
            "   Muted Internally: false",
            "   Min: 0",
            "   Max: $max",
            "   streamVolume:4",
            "   Current: $current",
            "   Devices: speaker(2)",
            "",
            "- STREAM_ALARM:",
        )
        // The S25's own line: Samsung's fine level, 36 of 150, not its step, 4 of 15 (27%).
        assertEquals(24, parseA2dpVolume(music("1 (earpiece): 4\\40, 2 (speaker): 4\\40, 80 (bt_a2dp): 4\\36, 4000 (usb_device): 9\\90")))
        assertEquals(100, parseA2dpVolume(music("80 (bt_a2dp): 15\\150")))
        assertEquals(53, parseA2dpVolume(music("2 (speaker): 5, 80 (bt_a2dp): 8"))) // Stock Android: the step, 8 of 15.
        assertEquals(0, parseA2dpVolume(music("80 (bt_a2dp): 4\\36", muted = true)))
        assertNull(parseA2dpVolume(music("2 (speaker): 4\\40, 4 (headset): 8\\80"))) // No A2DP: unknown, not 0.
        assertNull(parseA2dpVolume(music("80 (bt_a2dp): 4", max = 0)))
        assertNull(parseA2dpVolume(dump("- STREAM_MUSIC:", "   Max: 15", "- STREAM_ALARM:", "   Current: 80 (bt_a2dp): 4")))
        assertNull(parseA2dpVolume(dump("- STREAM_RING:", "   Current: 80 (bt_a2dp): 4")))
    }

    private fun output(
        hz: Int,
        type: String = "DIRECT",
        standby: String = "no",
        device: String = "0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)",
        active: Int = 1,
    ) = arrayOf(
        "Output thread 0x$hz, name AudioOut_F5, tid 5594, type ${if (type == "DIRECT") 1 else 0} ($type):",
        "  Standby: $standby",
        "  Sample rate: $hz Hz",
        "  HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)",
        "  Output devices: $device",
        "  1 Tracks of which $active are active",
        "    Type Id Active Client(pid/uid) Session Port Id S Flags Format Chn mask SRate ST Usg CT",
        row(hz, active = if (active > 0) "yes" else "no"),
    )

    // The Astra's own lines, while an app plays 96 kHz past the 48 kHz mixer: the mixer's thread with a track that
    // waits, lines of the phone's audio layer from the first column inside a thread's part, and what follows the last.
    @Test
    fun directRateFromTheAstra() {
        fun flinger(standby: String, tracks: String) = dump(
            "Output thread 0xb400007e8819d650, name AudioOut_1D, tid 2765, type 0 (MIXER):",
            "  Standby: yes",
            "  Sample rate: 48000 Hz",
            "  Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)",
            "Bluetooth latency modes are enabled:",
            "HAL does support Bluetooth latency modes:",
            "Supported latency modes: { FREE }",
            "  1 Tracks of which 0 are active",
            "Output thread 0xb400007c1c3e3840, name AudioOut_415, tid 1546, type 1 (DIRECT):",
            "  I/O handle: 1045",
            "  Standby: $standby",
            "  Sample rate: 96000 Hz",
            "  HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)",
            "  Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)",
            "Bluetooth latency modes are enabled:",
            "  $tracks",
            "    Type Id Active Client(pid/uid) Session Port Id S Flags Format Chn mask SRate ST Usg CT",
            row(96000, active = if (tracks.endsWith("1 are active")) "yes" else "no"),
            "Patches:",
            "  Standby: no",
            "  3 Tracks of which 2 are active",
        )
        assertEquals(96000, parseDirectHz(flinger("no", "1 Tracks of which 1 are active"))) // The direct one's, not the mixer's.
        assertNull(parseDirectHz(flinger("yes", "1 Tracks of which 0 are active"))) // Its app is paused.
        assertNull(parseDirectHz(flinger("no", "0 Tracks"))) // What follows the last thread isn't its own.
    }

    @Test
    fun directRateRequiresAnActiveA2dpThread() {
        val inactive = output(48000, type = "MIXER") +
            output(44100, device = "0x2 (AUDIO_DEVICE_OUT_SPEAKER)") +
            output(96000, standby = "yes") + output(88200, active = 0)
        assertEquals(44100, parseDirectHz(dump(*inactive, *output(44100))))
        assertNull(parseDirectHz(dump(*inactive)))
    }

    @Test
    fun directRateRejectsAmbiguousOrIncompleteDumps() {
        assertNull(parseDirectHz(dump(*output(44100), *output(96000))))
        assertNull(parseDirectHz(dump(*output(44100).dropLast(1).toTypedArray())))
        assertNull(parseDirectHz(dump(*output(44100).dropLast(1).toTypedArray(), *output(48000, type = "MIXER"))))
        assertNull(parseDirectHz(dump(*output(0))))
        assertNull(parseDirectHz(dump(*output(44100), "*** SERVICE 'media.audio_flinger' DUMP TIMEOUT (2000ms) EXPIRED ***")))
    }

    // The S25's own lines, while an app plays 48 kHz with LDAC at 96 kHz: the mixer's thread to the headphones, with the
    // track that plays and one that waits, and after the table what else the thread tells.
    private fun mixer(hz: Int, vararg rows: String, standby: String = "no", device: String = "0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)") = arrayOf(
        "Output thread 0xb400007c5200d4e0, name AudioOut_5A5, tid 6375, type 0 (MIXER):",
        "  I/O handle: 1445",
        "  Standby: $standby",
        "  Sample rate: $hz Hz",
        "  Output devices: $device",
        "  ${rows.size} Tracks of which ${rows.count { " yes " in it }} are active",
        "    Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB  R dB",
        *rows,
        "  0 Effect Chains",
        "  Local log:",
        "                                                         Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT",
        "   11-29 09:35:02.118                                          990    yes   22283/  10375    8521    1470 A  0x000 00000006 00000003  44100  3   1  0",
    )

    private fun row(hz: Int, active: String = "yes", usage: String = "1", type: String = " ", state: String = "A") =
        "       $type    995    $active   22283/  10375    8529    1475 $state  0x000 00000006 00000003  $hz  3   $usage  0     0     0     0"

    @Test
    fun musicRateThroughTheMixer() {
        val waits = "            993     no    2002/   1041       0       0 I  0x000 00000005 00000003  96000 13   f  0  -inf     0     0"
        assertEquals(48000, parseMixedHz(dump(*mixer(96000, row(48000), waits)), 96000))
        assertEquals(44100, parseMixedHz(dump(*output(48000, type = "MIXER"), *mixer(44100, waits, row(44100))), 44100))
        // A notification beside the music passes, also as a fast track of one sound, whose type is two marks; a game
        // counts where no media plays; a track that is paused, or about to be, doesn't count as music.
        assertEquals(48000, parseMixedHz(dump(*mixer(96000, row(44100, usage = "5"), row(48000))), 96000))
        assertEquals(48000, parseMixedHz(dump(*mixer(96000, row(44100, usage = "5", type = "F3 S"), row(48000))), 96000))
        assertEquals(48000, parseMixedHz(dump(*mixer(96000, row(44100, state = "P"), row(48000))), 96000))
        assertNull(parseMixedHz(dump(*mixer(96000, row(44100, state = "p"), row(48000, usage = "5"))), 96000))
        assertEquals(48000, parseMixedHz(dump(*mixer(96000, row(48000, usage = "e", type = "F"))), 96000))
        assertEquals(44100, parseMixedHz(dump(*mixer(96000, row(48000, usage = "e"), row(44100))), 96000))
    }

    // A second mixer to the headphones, still awake a moment after its last track ended: "  0 Tracks", and no table.
    // Its count is a count, so the music on the other one stands.
    @Test
    fun anAwakeMixerWithoutTracksLeavesTheMusicOnTheOther() {
        val idle = mixer(96000).filterNot { it.trimStart().startsWith("Type ") }
            .map { if (it.startsWith("  0 Tracks")) "  0 Tracks" else it }.toTypedArray()
        assertEquals(48000, parseMixedHz(dump(*idle, *mixer(96000, row(48000))), 96000))
        assertEquals(48000, parseMixedHz(dump(*mixer(96000, row(48000)), *idle), 96000))
    }

    @Test
    fun aSoundLoadedWholeIsNotMusic() {
        for (type in listOf("S", "F3 S")) {
            val clip = row(48000, type = type)
            for (tracks in listOf(arrayOf(clip, row(192000)), arrayOf(row(192000), clip))) {
                val music = parseMusic(dump(*mixer(96000, *tracks)), hardware = false, codecHz = 96000)
                assertEquals(192000, music?.hz)
                assertEquals(96000, music?.mixerHz)
            }
            assertNull(parseMixedHz(dump(*mixer(96000, clip)), 96000)) // Alone it names no rate
            assertEquals(44100, parseMixedHz(dump(*mixer(96000, row(44100)), *mixer(96000, clip)), 96000)) // A second mixer
            assertNull(parseMixedHz(dump(*mixer(96000, clip, row(192000), row(176400))), 96000)) // Two streams still
        }
    }

    @Test
    fun hardwareMusicUsesTheMeasuredMixerRateOnlyWithoutDirectPlayback() {
        val playing = mixer(96000, row(44100))
        val mixed = parseMusic(dump(*playing, *output(88200, active = 0)), hardware = true, codecHz = 48000)
        assertEquals(44100, mixed?.hz)
        assertEquals(96000, mixed?.mixerHz)
        val direct = parseMusic(dump(*playing, *output(88200)), hardware = true, codecHz = 48000)
        assertEquals(88200, direct?.hz)
        assertTrue(direct?.direct == true)
        assertNull(parseMusic(dump(*playing, *output(88200), *output(44100)), hardware = true, codecHz = 48000))
        assertNull(parseMusic(dump(*playing, *output(0)), hardware = true, codecHz = 48000))
        assertNull(parseMusic(dump(*playing, *output(44100).dropLast(1).toTypedArray()), hardware = true, codecHz = 48000))
        assertNull(parseMusic(dump(*playing, *mixer(48000, row(48000))), hardware = true, codecHz = 48000))
        assertNull(parseMusic(dump(*playing, "*** SERVICE 'media.audio_flinger' DUMP TIMEOUT (2000ms) EXPIRED ***"), hardware = true, codecHz = 48000))
    }

    // A USB DAC's outputs, of either kind (the Cayin RU7 is a USB headset to Android): read for USB alone, as the
    // headphones' are for A2DP alone.
    @Test
    fun musicToAUsbDacIsReadApartFromTheHeadphones() {
        val headset = "0x4000000 (AUDIO_DEVICE_OUT_USB_HEADSET)"
        fun usb(r: BufferedReader) = parseMusic(r, hardware = true, codecHz = 0, device = USB_OUT)
        val direct = usb(dump(*mixer(48000, row(48000)), *output(44100, device = headset)))
        assertEquals(44100, direct?.hz)
        assertTrue(direct?.direct == true)
        val mixed = usb(dump(*mixer(48000, row(44100), device = "0x4000 (AUDIO_DEVICE_OUT_USB_DEVICE)")))
        assertEquals(44100, mixed?.hz)
        assertEquals(48000, mixed?.mixerHz)
        val dacMixer = mixer(48000, row(48000), device = headset)
        assertNull(usb(dump(*output(96000)))) // The headphones' music isn't the DAC's, nor the other way
        assertNull(parseMusic(dump(*output(44100, device = headset)), hardware = true, codecHz = 0))
        // Android 14's bit-perfect output, for a USB DAC alone, hands the stream on as it is: as a direct one.
        val exact = usb(dump(*dacMixer, *output(96000, "BIT_PERFECT", device = headset)))
        assertEquals(96000, exact?.hz)
        assertTrue(exact?.direct == true)
        assertNull(parseMusic(dump(*output(96000, "BIT_PERFECT")), hardware = true, codecHz = 0))
        // A direct stream to the DAC comes first, as to the headphones, also beside its mixer that plays.
        assertEquals(96000, usb(dump(*dacMixer, *output(96000, device = headset)))?.hz)
    }

    @Test
    fun aDirectTrackMustBeMusicThatIsntPaused() {
        val mixed = mixer(48000, row(48000))
        for (track in listOf(row(96000, state = "P"), row(96000, state = "p"), row(96000, usage = "5"))) {
            val direct = output(96000).dropLast(1) + track
            assertNull(parseMusic(dump(*direct.toTypedArray()), hardware = true, codecHz = 48000))
            val music = parseMusic(dump(*mixed, *direct.toTypedArray()), hardware = true, codecHz = 48000)
            assertEquals(48000, music?.hz)
            assertEquals(48000, music?.mixerHz)
        }
        // A direct line names the output's rate, not its track's input rate.
        val direct = output(96000).dropLast(1) + row(48000)
        assertEquals(96000, parseDirectHz(dump(*direct.toTypedArray())))
    }

    @Test
    fun anIncompleteDirectTableDoesntFallBackToTheMixer() {
        val mixed = mixer(48000, row(48000))
        for (direct in listOf(
            output(96000).dropLast(1),
            output(96000).map { if (it.contains("Tracks of which")) "  2 Tracks of which 2 are active" else it },
        )) {
            assertNull(parseMusic(dump(*mixed, *direct.toTypedArray()), hardware = true, codecHz = 48000))
        }
    }

    @Test
    fun musicRateRequiresOneRateOnTheCodecsOwnMixer() {
        assertNull(parseMixedHz(dump(*mixer(96000, row(48000, active = "no"))), 96000)) // Nothing plays
        assertNull(parseMixedHz(dump(*mixer(96000, row(44100, usage = "5"))), 96000)) // A notification alone
        assertNull(parseMixedHz(dump(*mixer(96000, row(48000), row(44100))), 96000)) // Two rates
        assertNull(parseMixedHz(dump(*mixer(48000, row(44100))), 96000)) // A mixer that doesn't follow the codec
        assertNull(parseMixedHz(dump(*mixer(96000, row(48000), standby = "yes")), 96000))
        assertNull(parseMixedHz(dump(*mixer(96000, row(48000), device = "0x2 (AUDIO_DEVICE_OUT_SPEAKER)")), 96000))
        assertNull(parseMixedHz(dump(*mixer(96000, row(48000)), *mixer(96000, row(48000))), 96000)) // Two such threads
        assertNull(parseMixedHz(dump(*output(48000)), 48000)) // A direct output isn't a mixer
        assertNull(parseMixedHz(dump(*mixer(96000, row(48000)), "*** SERVICE 'media.audio_flinger' DUMP TIMEOUT (2000ms) EXPIRED ***"), 96000))
        // A table that holds fewer playing tracks than the thread tells: cut short, or with a row that can't be read.
        val full = mixer(96000, row(48000), row(44100, usage = "5"))
        assertEquals(48000, parseMixedHz(dump(*full), 96000))
        assertNull(parseMixedHz(dump(*full.filterNot { " 44100 " in it && " yes " in it && "09:35" !in it }.toTypedArray()), 96000))
        assertNull(parseMixedHz(dump(*full.map { if (" 44100 " in it && "09:35" !in it) it.replace("44100", "?") else it }.toTypedArray()), 96000))
        assertNull(parseMixedHz(dump(*mixer(96000, row(0), row(48000))), 96000)) // A playing track without a rate
    }

    @Test
    fun sampleRateFollowsOnlyToARateTheHeadphonesTake() {
        assertEquals(96000, matchRate(96000, SAMPLE_RATE_44100 or SAMPLE_RATE_96000))
        assertEquals(44100, matchRate(44100, SAMPLE_RATE_44100)) // Also at LDAC's own rate: Sample rate may stand elsewhere
        assertNull(matchRate(96000, SAMPLE_RATE_44100)) // Not offered: a lock would fall back
        assertNull(matchRate(44100, 0)) // Nothing known of the headphones
        assertNull(matchRate(192000, SAMPLE_RATE_192000)) // Not one of Sample rate's
    }

    @Test
    fun sampleRateFollowsMusicAbove96WithinItsFamily() {
        val all = SAMPLE_RATE_44100 or SAMPLE_RATE_48000 or SAMPLE_RATE_88200 or SAMPLE_RATE_96000
        assertEquals(88200, matchRate(176400, all))
        assertEquals(96000, matchRate(192000, all))
        assertEquals(88200, matchRate(352800, all))
        assertEquals(96000, matchRate(384000, all))
        val cd = SAMPLE_RATE_44100 or SAMPLE_RATE_48000 // Headphones without the high rates
        assertEquals(44100, matchRate(176400, cd))
        assertEquals(48000, matchRate(192000, cd))
        assertNull(matchRate(176400, SAMPLE_RATE_48000 or SAMPLE_RATE_96000)) // Never the other family
        assertNull(matchRate(192000, SAMPLE_RATE_44100 or SAMPLE_RATE_88200))
    }

    @Test
    fun above96IsAtTheTopOnlyAtTheRateFollowed() {
        val all = SAMPLE_RATE_44100 or SAMPLE_RATE_48000 or SAMPLE_RATE_88200 or SAMPLE_RATE_96000
        assertTrue(atTopRate(176400, 88200, all))
        assertTrue(atTopRate(192000, 96000, all))
        assertTrue(atTopRate(192000, 48000, SAMPLE_RATE_44100 or SAMPLE_RATE_48000)) // The best these take
        assertFalse(atTopRate(176400, 44100, all)) // 88.2 would do better
        assertFalse(atTopRate(176400, 96000, all)) // The other family
        assertFalse(atTopRate(96000, 96000, all)) // LDAC's own: no resample
        assertFalse(atTopRate(192000, 96000, 0)) // Nothing known of the headphones
    }

    @Test
    fun rateFallsBackWithinItsFamily() {
        val all = setOf(44100, 48000, 88200, 96000)
        for (hz in all) assertEquals(hz, pickRate(hz) { it in all })
        val cd = setOf(44100, 48000) // Headphones without the high rates.
        assertEquals(44100, pickRate(88200) { it in cd })
        assertEquals(48000, pickRate(96000) { it in cd })
        assertEquals(48000, pickRate(88200) { it == 48000 }) // The other family as the last resort.
        assertEquals(44100, pickRate(96000) { it == 44100 })
        assertEquals(96000, pickRate(96000) { false }) // Nothing offered: the wanted rate after all.
    }

    @Test
    fun qualityNamesAndBitrates() {
        assertEquals("HIGH", Quality.name(Quality.HIGH))
        assertEquals("MID", Quality.name(Quality.MID))
        assertEquals(909, Quality.kbps(Quality.HIGH, 44100))
        assertEquals(909, Quality.kbps(Quality.HIGH, 88200))
        assertEquals(990, Quality.kbps(Quality.HIGH, 96000))
        assertEquals(606, Quality.kbps(Quality.MID, 44100))
        assertEquals(660, Quality.kbps(Quality.MID, 48000))
    }
}
