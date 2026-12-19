package nl.stouthart.intact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mixer's dump as the S25 Edge (Android 17) and the RedMagic Astra (Android 16) print it, as Relay reads it: which
 * app plays where, at what rate (routable, rateOf).
 */
class FlingerTest {
    private fun reader(s: String) = s.trimIndent().reader().buffered()

    // An output thread with a track, as the S25 printed it; the pid and uid stand apart, as Android pads them.
    private val flinger = """
        Output thread 0xb400007faea114e0, name AudioOut_D, tid 3066, type 0 (MIXER):
          I/O handle: 13
          Standby: no
          Sample rate: 48000 Hz
          HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
          Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)
          AudioStreamOut: 0xb400007da887a0e0 flags 0x8 (AUDIO_OUTPUT_FLAG_DEEP_BUFFER)
          2 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    120     no    5190/  10255     889     121 F  0x401 00000001 00000001  44100  2   6  4  -inf     0
                    131    yes    6420/  10301     905     133 A  0x400 00000005 00000003  44100  3   1  2     0     0
          0 Effect Chains
          Local log:
        Output thread 0xb400007faad604e0, name AudioOut_15, tid 3132, type 1 (DIRECT):
          Sample rate: 96000 Hz
          HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)
          Output devices: 0x4000 (AUDIO_DEVICE_OUT_USB_DEVICE)
          AudioStreamOut: 0xb400007da887a3f0 flags 0x1 (AUDIO_OUTPUT_FLAG_DIRECT)
          0 Tracks
          0 Effect Chains
          Orphan Effect Chains
            1 effects for session -22
        	Effect ID 419:
        		Session State Registered Internal Enabled Suspended:
        		-0022   000   y          n        n       n
        		Descriptor:
        		- name: DTS Audio
        		- implementor: Xperi Corp
    """

    // The Astra's full table: Android 16 prints many more columns, and the unit after each gain.
    private val astra = """
        Output thread 0xb400007a160c3860, name AudioOut_2DD, tid 11364, type 1 (DIRECT):
          Sample rate: 176400 Hz
          HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)
          Output devices: 0x4000 (AUDIO_DEVICE_OUT_USB_DEVICE)
          AudioStreamOut: 0xb4000078960c8110 flags 0x1 (AUDIO_OUTPUT_FLAG_DIRECT)
          1 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB  R dB  VS dB  PortVol dB  PortMuted   Server FrmCnt  FrmRdy F Underruns  Flushed BitPerfect InternalMute   Latency MuteCheck MutedPlaying
                    236    yes 10989/ 10292    1425     377 A  0x000 00000006 00000003 176400  3   1  0 0     0     0      0           0      false 0095F820   7108    3556 A 0        0      false        false    355.17 t
          0 Effect Chains
    """

    @Test
    fun aFlingerDumpCutShortByDumpsysIsNoReading() {
        assertNotNull(parseFlinger(reader(flinger)))
        // dumpsys's own line, on a line of its own, as the Legion printed it with a timeout of 1 ms.
        val cut = flinger.trimIndent() + "\n\n*** SERVICE 'media.audio_flinger' DUMP TIMEOUT (1ms) EXPIRED ***\n"
        assertNull(parseFlinger(cut.reader().buffered()))
    }

    @Test
    fun outputsAndTracks() {
        val f = parseFlinger(reader(flinger))!!
        assertEquals(2, f.outputs.size)
        val o = f.outputs[0]
        assertEquals("MIXER", o.type)
        assertEquals(listOf("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP"), o.devices)
        assertTrue(o.mixed)
        assertEquals(2, o.tracks.size)
        val t = o.tracks[1]
        assertEquals(10301, t.uid)
        assertEquals(6420, t.pid)
        assertTrue(t.active)
        assertEquals(44100, t.hz)
        assertEquals(1, t.usage)
        assertFalse(o.tracks[0].active)
        assertEquals(44100, routable(f, 6420))
        assertFalse(f.outputs[1].mixed)
        assertEquals(listOf("AUDIO_DEVICE_OUT_USB_DEVICE"), f.outputs[1].devices)
    }

    @Test
    fun android14TracksDontNeedAUid() {
        val dump = flinger.replace("Client(pid/uid)", "Client")
            .replace("5190/  10255", "5190").replace("6420/  10301", "6420")
        val f = parseFlinger(reader(dump))!!
        assertEquals(2, f.outputs[0].tracks.size)
        val track = f.outputs[0].tracks[1]
        assertNull(track.uid)
        assertEquals(6420, track.pid)
        assertEquals(44100, routable(f, 6420))
    }

    @Test
    fun anActiveClipIsNoMusic() {
        val clip = flinger.replace("131    yes", "F2 S 131    yes")
        val f = parseFlinger(reader(clip + astra))!!
        assertTrue(f.outputs[0].tracks[1].clip)
        assertNull(routable(f, 6420))
        assertEquals(176400, rateOf(f, listOf(6420, 10989))) // The Astra's long table, its music direct
        assertNull(routable(f, 10989))
    }

    // Android prints the usage in hex: the S25 printed a music app's track with usage e (14, a game).
    @Test
    fun usageInHex() {
        val f = parseFlinger(reader(flinger.replace("44100  3   1  2", "44100  3   e  2")))!!
        assertEquals(14, f.outputs[0].tracks[1].usage)
        assertNull(routable(f, 6420)) // Not media
    }

    @Test
    fun aFastTracksRowDoesntEndTheTable() {
        // A fast track, and one of a single sound, before the music: their types are a mark with a number, and two.
        val fast = "                    F3     118    yes    5190/  10255     889     119 A  0x401 00000001 00000001  48000  2   d  4     0     0\n" +
            "                  F2 S     119     no    5190/  10255     889     120 I  0x401 00000001 00000001  48000  2   5  4     0     0\n"
        val f = parseFlinger(reader(flinger.replace("2 Tracks of which 1", "4 Tracks of which 2")
            .replace("                    120     no", fast + "                    120     no")))!!
        assertEquals(4, f.outputs[0].tracks.size)
        assertTrue(f.outputs[0].tracks[1].clip)
        assertEquals(44100, routable(f, 6420))
    }

    @Test
    fun anUnreadableTrackDoesntHideTheNextOne() {
        for (dump in listOf(
            flinger.replace("00000001 00000001", "unknown 00000001"),
            flinger.replace("5190/  10255", "5190/  9999999999"),
        )) {
            val f = parseFlinger(reader(dump))!!
            assertEquals(10301, f.outputs[0].tracks.single().uid)
            assertEquals(44100, routable(f, 6420))
        }
    }

    @Test
    fun theTrackCountKeepsRowsOutsideTheTableOut() {
        val row = flinger.lineSequence().first { "131    yes" in it }
        val dump = flinger.replace(row, "${row.replace("yes", " no")}\n$row")
        val f = parseFlinger(reader(dump))!!
        assertEquals(2, f.outputs[0].tracks.size)
        assertNull(routable(f, 6420))
    }

    @Test
    fun aPausedTrackDoesntPlay() {
        // Android lists a track as playing for a moment after its app paused it: its state says paused.
        for (state in listOf("P", "p")) {
            val f = parseFlinger(reader(flinger.replace("905     133 A ", "905     133 $state ")))!!
            assertFalse(f.outputs[0].tracks[1].active)
            assertNull(routable(f, 6420))
        }
    }

    @Test
    fun aNotificationIsntMusic() {
        // The media track paused, a notification sounding (usage 5): nothing to relay.
        val f = parseFlinger(reader(flinger.replace("   yes  ", "    no  ").replace("     no    5190/", "    yes    5190/").replace("44100  2   6  4", "44100  5   5  4")))!!
        assertTrue(f.outputs[0].tracks.any { it.active && it.usage == 5 })
        assertNull(routable(f, 5190))
        assertNull(routable(f, 6420))
    }

    @Test
    fun anInputThreadsTracksDontCount() {
        val recording = """
            Input thread 0xb400007d6d4a8660, name AudioIn_1E, tid 3150, type 3 (RECORD):
              1 Tracks of which 1 are active
                Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                        140    yes    7000/  10400     901     141 A  0x400 00000005 00000003  44100  3   1  2     0     0
        """
        val f = parseFlinger(reader(flinger.trimIndent() + "\n" + recording.trimIndent()))!!
        assertEquals(2, f.outputs.size)
        assertTrue(f.outputs.none { o -> o.tracks.any { it.pid == 7000 } })
    }
}
