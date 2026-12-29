package nl.stouthart.intact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress

/** The relay's side of the Relay setting: who connects, what it says, and which app it relays. */
class RelayTest {
    private val here = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val alsoHere = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2)) // This device too, as all of 127/8 is

    // /proc/net/tcp6 as Android writes it, an IPv4 address mapped: the relay listening (2000, the shell), Intact's
    // connection from port 40000 (0x9C40), the relay's end of it, one from another device to the same ports, and
    // another app's from 127.0.0.2 by Intact's port.
    private val tcp6 = """
          sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
           0: 0000000000000000FFFF00000100007F:113A 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 1 1 0 100 0 0 10 0
           1: 0000000000000000FFFF00000100007F:9C40 0000000000000000FFFF00000100007F:113A 01 00000000:00000000 00:00000000 00000000 10318        0 2 1 0 20 4 30 10 -1
           2: 0000000000000000FFFF00000100007F:113A 0000000000000000FFFF00000100007F:9C40 01 00000000:00000000 00:00000000 00000000  2000        0 3 1 0 20 4 30 10 -1
           3: 0000000000000000FFFF00000A01A8C0:9C41 0000000000000000FFFF00000100007F:113A 01 00000000:00000000 00:00000000 00000000 10400        0 4 1 0 20 4 30 10 -1
           4: 0000000000000000FFFF00000200007F:9C40 0000000000000000FFFF00000100007F:113A 01 00000000:00000000 00:00000000 00000000 10500        0 5 1 0 20 4 30 10 -1
    """.trimIndent()

    @Test
    fun theUidIsTheConnectingSidesOwn() {
        assertEquals(4410, 0x113A) // The relay's port, as the table writes it
        assertEquals(10318, uidIn(tcp6, here, 40000))
    }

    @Test
    fun anotherAppByIntactsPortFromAnotherLoopbackAddressIsItself() {
        assertEquals(10500, uidIn(tcp6, alsoHere, 40000)) // Not Intact's 10318: its own row, by its address too
        assertNull(uidIn(tcp6, alsoHere, 40001))
    }

    @Test
    fun noUidForAPortWithoutAConnectionToTheRelay() {
        assertNull(uidIn(tcp6, here, 40001))
        assertNull(uidIn(tcp6, here, 0x9C41)) // From another address than this device's own
        assertNull(uidIn(tcp6, here, RELAY_PORT)) // The relay's own side
        assertNull(uidIn("", here, 40000))
    }

    @Test
    fun anIpv6AddressThatEndsAs127001IsNotIt() {
        // Another app's, ahead of Intact's: from 2001:db8::7f00:1 by Intact's port, to the relay's port at an address
        // that ends the same
        val v6 = "B80D012000000000000000000100007F"
        val other = "           9: $v6:9C40 $v6:113A 01 00000000:00000000 00:00000000 00000000 10600        0 6 1 0 20 4 30 10 -1"
        val rows = tcp6.lines()
        val table = (rows.take(1) + other + rows.drop(1)).joinToString("\n")
        assertEquals(10318, uidIn(table, here, 40000))
    }

    @Test
    fun aConnectionThatEndedIsNoOnes() {
        // Closed at once: the kernel keeps its row a while (TIME_WAIT, 06), as root's
        val ended = tcp6.replace(" 01 00000000:00000000 00:00000000 00000000 10318", " 06 00000000:00000000 00:00000000 00000000     0")
        assertNull(uidIn(ended, here, 40000))
    }

    @Test
    fun anIpv4TableReadsTheSame() {
        val tcp = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 0100007F:9C40 0100007F:113A 01 00000000:00000000 00:00000000 00000000 10318        0 2 1 0 20 4 30 10 -1
        """.trimIndent()
        assertEquals(10318, uidIn(tcp, here, 40000))
    }

    @Test
    fun aRelayFromBeforeIntactWasInstalledAnewIsAnotherInstalls() {
        val apk = File.createTempFile("base", ".apk")
        assertFalse(replaced(apk.path))
        apk.delete() // As Android removes the folder of the install before
        assertTrue(replaced(apk.path))
    }

    @Test
    fun onlyARateAndroidsCaptureTakesIsTold() {
        for (r in intArrayOf(8000, 44100, 48000, 96000, 192_000)) assertTrue(fits(r))
        for (r in intArrayOf(0, 1, -44100, 7999, 192_001, Int.MAX_VALUE, Int.MIN_VALUE)) assertFalse(fits(r))
    }

    @Test
    fun onlyARateTheCaptureListsIsTaken() {
        val legion = intArrayOf(8000, 11025, 16000, 32000, 44100, 48000, 192_000) // Its remote submix
        for (r in intArrayOf(44100, 48000, 192_000)) assertTrue(captureTakes(r, listOf(legion)))
        for (r in intArrayOf(88200, 96000, 176_400, 22050)) assertFalse(captureTakes(r, listOf(legion)))
        assertFalse(captureTakes(48000, listOf(legion, intArrayOf(44100)))) // Each capture Android lists must take it
        assertTrue(captureTakes(88200, listOf(intArrayOf()))) // Any rate
        assertTrue(captureTakes(88200, null)) // No list: any rate, unchecked
        assertTrue(captureTakes(88200, emptyList()))
    }

    @Test
    fun aLineEndsAtItsNewlineOrTheStream() {
        val input = ByteArrayInputStream("5\nready\nrest".toByteArray())
        assertEquals("5", line(input))
        assertEquals("ready", line(input))
        assertNull(line(input)) // No newline before the end
        assertEquals("x".repeat(64), line(ByteArrayInputStream("x".repeat(100).toByteArray()))) // At most 64
    }

    @Test
    fun aHeaderGivesItsKindAndSize() {
        val m = ByteArray(HEADER)
        header(m, SOUND, MOST)
        assertEquals(SOUND, m[0].toInt())
        assertEquals(15360, size(m)) // 20 ms at 192 kHz: more than one byte holds
        header(m, IDLE, 0)
        assertEquals(IDLE, m[0].toInt())
        assertEquals(0, size(m))
        header(m, SOUND, 0xFFFF)
        assertEquals(0xFFFF, size(m)) // The largest: no sign
    }

    @Test
    fun silenceIsZerosAlone() {
        val b = ByteArray(HEADER + 8)
        assertTrue(silent(b, HEADER, 8))
        b[HEADER + 7] = 1
        assertFalse(silent(b, HEADER, 8))
        assertTrue(silent(b, HEADER, 7))
        b[0] = 'S'.code.toByte() // A header isn't sound
        assertTrue(silent(b, HEADER, 7))
    }

    // The Legion with the relay on: a music app (pid 8513) on Android's mixer for Bluetooth, another (8600) on a direct
    // output, and one (8700) already on the relay's capture.
    private val legion = """
        Output thread 0xb4000071818ee770, name AudioOut_D, tid 3068, type 0 (MIXER):
          Sample rate: 48000 Hz
          HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
          Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)
          AudioStreamOut: 0xb400007da887a0e0 flags 0x8 (AUDIO_OUTPUT_FLAG_DEEP_BUFFER)
          2 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    348     no    3489/  10231      41     500 S  0x604 00000001 00000003  48000  1   d  4  -inf     0
                    352    yes    8513/  10288     265     510 A  0x000 00000005 00000003  44100  3   1  2     0     0
        Output thread 0xb400006fa5617030, name AudioOut_225, tid 15649, type 1 (DIRECT):
          Sample rate: 96000 Hz
          HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)
          Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)
          1 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    351    yes    8600/  10317     793     509 A  0x000 00000006 00000003  96000  3   1  0     0     0
        Output thread 0xb4000071818ee771, name AudioOut_21D, tid 15646, type 0 (MIXER):
          Sample rate: 48000 Hz
          HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
          Output devices: 0x8000 (AUDIO_DEVICE_OUT_REMOTE_SUBMIX)
          1 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    353    yes    8700/  10300     266     511 A  0x000 00000005 00000003  48000  3   1  2     0     0
    """

    @Test
    fun onlyMusicOnAMixerIsRelayed() {
        val f = parseFlinger(legion.trimIndent().reader().buffered())!!
        assertEquals(44100, routable(f, 8513)) // Resampled to 48 kHz: relayed at its own rate
        assertNull(routable(f, 8600)) // On the direct output already
        assertNull(routable(f, 8700)) // On a capture already
        assertNull(routable(f, 3489)) // A sound of a moment, paused
        assertNull(routable(f, 9999)) // Not playing
    }

    @Test
    fun aDirectOutputToTheSameDeviceWithAnotherAppsTrackIsHeld() {
        val f = parseFlinger(legion.trimIndent().reader().buffered())!!
        assertTrue(held(f, 8513, 10318)) // 8600's app holds Bluetooth's direct output
        assertFalse(held(f, 8513, 10317)) // Intact's own track: let go as its route ends
        assertFalse(held(f, 8700, 10318)) // The capture has no direct output
        assertFalse(held(f, 9999, 10318)) // Not playing
    }

    @Test
    fun theRateIsTheTracksWhereverItPlays() {
        val f = parseFlinger(legion.trimIndent().reader().buffered())!!
        assertEquals(48000, rateOf(f, listOf(8700))) // On the capture: its own rate, to start the route anew at
        assertEquals(96000, rateOf(f, listOf(1, 8600)))
        assertNull(rateOf(f, listOf(3489)))
    }

    // The watch, as it chooses which app to relay: Android's players, its direct outputs and the mixer's dump handed in.
    private var players = emptyList<Relay.Player>()
    private var flinger: Flinger? = null
    private var noDirect = emptySet<Int>() // Rates the device has no direct output for
    private var noCapture = emptySet<Int>() // Rates Android's capture doesn't list
    private var listens = true // Music goes where the relay helps
    private var device = 1 // The id of the device music goes to
    private var shut = emptySet<Int>() // Apps whose manifest asks not to be captured, by uid
    private var asked = 0 // How often Android was asked of an app's manifest
    private var skipped = 0L // ns the watch's clock is ahead of the real one
    private val watch = Relay.Watch(
        10318, { players }, { uid -> asked++; uid !in shut }, { hz, _ -> hz !in noDirect }, { flinger },
        { System.nanoTime() + skipped }, { hz -> hz !in noCapture }, { Destination(listOf(device), listens) },
    )

    private fun plays(uid: Int, pid: Int, id: Int) {
        players = listOf(Relay.Player(uid, pid, id, 1)) // Media
    }

    /** The mixer's dump: one output of [type] to [device], with [pid]'s track at [hz], of [usage] (media), in hex. */
    private fun dump(device: String, type: String, pid: Int, uid: Int, hz: Int, usage: Int = 1) = parseFlinger("""
        Output thread 0xb4000071818ee771, name AudioOut_D, tid 1, type 0 ($type):
          Sample rate: 48000 Hz
          HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
          Output devices: 0x80 ($device)
          1 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    353    yes    $pid/  $uid     266     511 A  0x000 00000005 00000003  $hz  3   ${usage.toString(16)}  2     0     0
    """.trimIndent().reader().buffered())

    /** App 10300 on the Bluetooth mixer at 44.1 kHz; a direct output to Bluetooth where [uid] holds a paused track. */
    private fun heldBy(uid: Int) = parseFlinger("""
        Output thread 0xb4000071818ee771, name AudioOut_D, tid 1, type 0 (MIXER):
          Sample rate: 48000 Hz
          HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
          Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)
          1 Tracks of which 1 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    353    yes    8700/  10300     266     511 A  0x000 00000005 00000003  44100  3   1  2     0     0
        Output thread 0xb400006fa5617030, name AudioOut_225, tid 2, type 1 (DIRECT):
          Sample rate: 44100 Hz
          HAL format: 0x6 (AUDIO_FORMAT_PCM_24_BIT_PACKED)
          Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)
          1 Tracks of which 0 are active
            Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate ST Usg CT  G db  L dB
                    351     no    9100/  $uid     793     509 P  0x000 00000006 00000003  44100  3   1  0     0     0
    """.trimIndent().reader().buffered())

    @Test
    fun anAppWhoseDirectOutputAnotherHoldsIsRoutedOnceItLetsGo() {
        plays(10300, 8700, 1)
        flinger = heldBy(10500) // As a paused player that keeps it
        assertEquals(500_000_000L, watch.look()) // Looked at again shortly: one that lost the music lets go
        assertNull(watch.route)
        assertEquals(500_000_000L, watch.look())
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun intactsOwnDirectOutputIsNoHold() {
        plays(10300, 8700, 1)
        flinger = heldBy(10318) // Its output for the app relayed before, let go as that route ends
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 44100), watch.route)
    }

    /** The mixer, with no track on it. */
    private val noTrack = parseFlinger("""
        Output thread 0xb4000071818ee771, name AudioOut_D, tid 1, type 0 (MIXER):
          Sample rate: 48000 Hz
          Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)
          0 Tracks
    """.trimIndent().reader().buffered())

    /** The watch as its thread runs it, for [s] seconds: it looks again only once its wait is up. */
    private fun runs(s: Int): Int {
        var left = s * 1_000_000_000L
        var looks = 0
        while (true) {
            val wait = watch.look()
            looks++
            if (wait > left) return looks
            skipped += wait
            left -= wait
        }
    }

    /** Android tells that an app plays before its track is there, as with its MediaPlayer. */
    @Test
    fun anAppWhoseTrackComesAMomentAfterItStartsIsRouted() {
        plays(10300, 8700, 1)
        flinger = noTrack
        assertEquals(500_000_000L, watch.look()) // Looked at again shortly
        assertNull(watch.route)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        runs(1)
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun anAppThatNeverOpensATrackIsLookedAtFor5s() {
        plays(10300, 8700, 1)
        flinger = noTrack
        val looks = runs(3600)
        assertTrue("$looks looks", looks <= 11)
        assertNull(watch.route)
    }

    /** One player for track after track, as MediaPlayer's reset() and start(): Android tells of the same one. */
    @Test
    fun aPlayerThatPlaysOnAtAnotherRateMovesTheRoute() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        players = emptyList() // Its track ended
        watch.look()
        plays(10300, 8700, 1)
        flinger = noTrack
        watch.look()
        assertEquals(Route(10300, 44100), watch.route) // The next isn't there yet
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        runs(1)
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun anAppThatPlaysOnToADeviceWithoutADirectOutputIsLetGo() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        players = emptyList() // Paused, and its headphones off
        watch.look()
        noDirect = setOf(44100)
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 44100)
        runs(1)
        assertNull(watch.route)
    }

    @Test
    fun aNewPlayerOfTheRelayedAppMovesTheRouteToItsRate() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        assertEquals(Long.MAX_VALUE, watch.look()) // Routed: nothing to look at till Android tells of a change
        assertEquals(Route(10300, 44100), watch.route)
        plays(10300, 8700, 3)
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        watch.look()
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun aRefusedNewRateWaitsForAnotherPlayer() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        plays(10300, 8700, 2)
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        watch.look()
        val refused = Route(10300, 96000)
        assertEquals(refused, watch.route)
        watch.failed(refused)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 96000)
        watch.look()
        assertNull(watch.route)
        plays(10300, 8700, 3)
        watch.look()
        assertEquals(refused, watch.route)
    }

    @Test
    fun aRefusedResumeDoesNotRouteTheSamePlayerAgain() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        players = listOf(Relay.Player(10300, 8700, 2, 1, capturable = false))
        watch.look()
        plays(10300, 8700, 3)
        watch.look()
        val refused = Route(10300, 44100)
        assertEquals(refused, watch.route)
        watch.failed(refused)
        watch.look()
        assertNull(watch.route)
    }

    @Test
    fun theAppRelayedLastPlayingAgainAtAnotherRateIsMovedToIt() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        players = listOf(Relay.Player(10300, 8700, 2, 1, capturable = false)) // Let go of at once, as it asks
        watch.look()
        assertNull(watch.route)
        plays(10300, 8700, 3) // It plays again, from a new player at 96 kHz
        assertEquals(50_000_000L, watch.look()) // Routed at once, at the rate it had: its own read 50 ms later
        assertEquals(Route(10300, 44100), watch.route)
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun theAppRelayedLastIsJudgedAnewOnceAnotherAppPlayed() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        plays(10400, 9000, 5) // Another app plays, on a direct output: the route ends at once
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "DIRECT", 9000, 10400, 96000)
        watch.look()
        assertNull(watch.route)
        plays(10300, 8700, 2) // The app relayed last plays again, while the other, paused, keeps the direct output
        flinger = heldBy(10400)
        assertEquals(500_000_000L, watch.look()) // Not routed at once: its stream would land on a mixer
        assertNull(watch.route)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 96000) // Let go of
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun aPausedAppKeepsItsRouteFor30sAndAnotherAppEndsItAtOnce() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(0L, watch.quiet)
        watch.told(emptyList()) // Android tells it paused, before the list read now would
        val wait = watch.look()
        assertTrue(watch.quiet != 0L) // Its silence isn't sent a moment on
        assertTrue(wait in 29_000_000_000L..30_000_000_000L) // Looked at again as the 30 s are up, unless told sooner
        assertEquals(Route(10300, 44100), watch.route)
        players = emptyList()
        Thread.sleep(2)
        assertTrue(watch.look() < wait) // Counted from the look that first found it paused, not from each
        plays(10400, 9000, 5)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "DIRECT", 9000, 10400, 96000)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertNull(watch.route)
    }

    @Test
    fun anAppThatAsksNotToBeCapturedEndsAPausedOnesRouteToo() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        players = emptyList()
        watch.look()
        assertEquals(Route(10300, 44100), watch.route) // Paused: kept for a while
        players = listOf(Relay.Player(10400, 9000, 2, 1, capturable = false))
        watch.look()
        assertNull(watch.route)
        plays(10300, 8700, 1) // It plays again, while the other, paused, keeps the direct output: not routed at once
        flinger = heldBy(10400)
        assertEquals(500_000_000L, watch.look())
        assertNull(watch.route)
    }

    @Test
    fun aFailedReadOfTheMixerIsTriedAgainShortly() {
        plays(10300, 8700, 1)
        flinger = null // As a dump that took too long
        assertEquals(500_000_000L, watch.look())
        assertNull(watch.route)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        assertEquals(Long.MAX_VALUE, watch.look()) // The same players, judged now
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun aFailedReadForTheRelayedAppsNewPlayerIsTriedAgain() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        plays(10300, 8700, 2)
        flinger = null
        assertEquals(500_000_000L, watch.look())
        assertEquals(Route(10300, 44100), watch.route) // As it was, till read
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        watch.look()
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun aMixerThatStaysUnreadableIsReadEvery10sAsTheSamePlayersPlayOn() {
        plays(10300, 8700, 1)
        flinger = null
        assertEquals(500_000_000L, watch.look())
        skipped += 5_000_000_000L
        assertEquals(10_000_000_000L, watch.look()) // Past 5 s
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        skipped += 1_000_000_000L
        assertTrue(watch.look() in 1..9_000_000_000L) // Android told of a player meanwhile: not read before the 10 s
        assertNull(watch.route)
        skipped += 9_000_000_000L
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun theRelayedAppsNewPlayerIsReadEvery10sWhereTheMixerStaysUnreadable() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        plays(10300, 8700, 2)
        flinger = null
        assertEquals(500_000_000L, watch.look())
        skipped += 5_000_000_000L
        assertEquals(10_000_000_000L, watch.look())
        assertEquals(Route(10300, 44100), watch.route) // As it was, till read
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        skipped += 10_000_000_000L
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun playersThatPlayAgainAreReadAtOnce() {
        plays(10300, 8700, 1)
        flinger = null
        watch.look()
        skipped += 5_000_000_000L
        assertEquals(10_000_000_000L, watch.look())
        players = emptyList()
        watch.look()
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun aDumpWithoutTheMixerIsAFailedRead() {
        // dumpsys's answer while Android starts its mixer anew: a dump without an output
        val none = parseFlinger("Can't find service: media.audio_flinger".reader().buffered())!!
        assertTrue(none.outputs.isEmpty())
        plays(10300, 8700, 1)
        flinger = none
        assertEquals(500_000_000L, watch.look())
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
        plays(10300, 8700, 2)
        flinger = none
        assertEquals(500_000_000L, watch.look()) // The relayed app's new player too
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        watch.look()
        assertEquals(Route(10300, 96000), watch.route)
    }

    @Test
    fun onlyARateAndroidsCaptureListsIsRouted() {
        noCapture = setOf(88200)
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_SPEAKER", "MIXER", 8700, 10300, 88200)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertNull(watch.route) // Left on its mixer, as at a rate without a direct output
        plays(10300, 8700, 2)
        flinger = dump("AUDIO_DEVICE_OUT_SPEAKER", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun musicToTheSpeakerIsLeftOnItsMixer() {
        listens = false
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_SPEAKER", "MIXER", 8700, 10300, 44100)
        assertEquals(1_000_000_000L, watch.deviceWait(watch.look()))
        assertNull(watch.route)
        listens = true // Headphones connected: judged anew as it plays
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun aRelayedAppWhoseMusicGoesToTheSpeakerGoesBackToItsMixer() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        assertEquals(1_000_000_000L, watch.deviceWait(watch.look()))
        assertEquals(Route(10300, 44100), watch.route)
        listens = false // The headphones went, and it plays on
        watch.look()
        assertNull(watch.route)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertNull(watch.route) // Nor routed again as it plays on, also as the app relayed last
    }

    @Test
    fun theSamePlayerBackOnHeadphonesIsRelayedAgain() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
        listens = false // To the speaker, and it plays on
        watch.look()
        assertNull(watch.route)
        listens = true // The headphones back, the same player playing on
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun aMoveToAnOutputWithoutADirectOneGivesTheAppBackToItsMixer() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_USB_DEVICE", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
        device = 2 // To LE Audio headphones without a direct output at 44.1 kHz, the same player playing on
        noDirect = setOf(44100)
        watch.look()
        assertNull(watch.route)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertNull(watch.route) // Nor routed again as it plays on, also as the app relayed last
    }

    @Test
    fun aMoveToAnOutputWithADirectOneTakesTheSamePlayer() {
        noDirect = setOf(44100)
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLE_HEADSET", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertNull(watch.route)
        assertEquals(Long.MAX_VALUE, watch.look()) // Judged: left on its mixer
        device = 2 // To a DAC with a direct output at 44.1 kHz, the same player playing on
        noDirect = emptySet()
        flinger = dump("AUDIO_DEVICE_OUT_USB_DEVICE", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun aMoveKeepsTheRouteWhereTheNewOutputTakesItsRate() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_USB_DEVICE", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
        device = 2 // To Bluetooth headphones, also with a direct output at 44.1 kHz
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertEquals(Route(10300, 44100), watch.route)
    }

    @Test
    fun onlyHeadphonesAndDacsAreListenedTo() {
        assertTrue(listening(listOf(8))) // Bluetooth A2DP
        assertTrue(listening(listOf(23))) // Hearing aid
        assertTrue(listening(listOf(26))) // LE Audio headset
        assertTrue(listening(listOf(27))) // LE Audio speaker
        assertTrue(listening(listOf(30))) // LE Audio broadcast
        assertTrue(listening(listOf(11))) // USB device
        assertTrue(listening(listOf(3))) // Wired headset
        assertTrue(listening(listOf(4))) // Wired headphones
        assertTrue(listening(listOf(2, 22))) // Speaker and USB headset, as Android may name two
        assertFalse(listening(listOf(2))) // The built-in speaker
        assertFalse(listening(listOf(9))) // HDMI
        assertTrue(listening(null)) // Not known: as before
    }

    @Test
    fun aNewRateWithoutADirectOutputGivesTheAppBackToItsMixer() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        noDirect = setOf(96000)
        plays(10300, 8700, 2)
        flinger = dump("AUDIO_DEVICE_OUT_REMOTE_SUBMIX", "MIXER", 8700, 10300, 96000)
        watch.look()
        assertNull(watch.route)
        assertEquals(Long.MAX_VALUE, watch.look())
        assertNull(watch.route) // Nor routed again at the rate it had, as it plays on
    }

    @Test
    fun anAppThatAsksNotToBeCapturedIsLeftAlone() {
        players = listOf(Relay.Player(10300, 8700, 1, 1, capturable = false))
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertNull(watch.route)
    }

    @Test
    fun aRelayedAppThatAsksNotToBeCapturedIsLetGoAtOnce() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        players = players + Relay.Player(10300, 8701, 2, 1, capturable = false)
        watch.look()
        assertNull(watch.route) // Not kept as a paused app's would be
    }

    @Test
    fun anAppWhoseManifestAsksNotToBeCapturedIsLeftAlone() {
        shut = setOf(10300)
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        assertNull(watch.route)
    }

    @Test
    fun theManifestIsAskedAsAPlayerStarts() {
        plays(10300, 8700, 1)
        flinger = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)
        watch.look()
        watch.look()
        assertEquals(1, asked) // Not again for the same player
        players = emptyList() // Paused
        watch.look()
        plays(10300, 8700, 1)
        watch.look()
        assertEquals(2, asked) // Asked anew as it plays again
    }

    @Test
    fun onlyMusicIsRouted() {
        val game = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100, usage = 14)!!
        assertNull(routable(game, 8700))
        assertNull(rateOf(game, listOf(8700)))
        val media = dump("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP", "MIXER", 8700, 10300, 44100)!!
        assertEquals(44100, routable(media, 8700))
        assertEquals(44100, rateOf(media, listOf(8700)))
    }
}
