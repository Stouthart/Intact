package nl.stouthart.intact

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import nl.stouthart.soplay.directHere
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Where the relay listens: on this device alone. */
const val RELAY_PORT = 4410

internal const val FRAME = 4 // 16-bit stereo, as Android's capture gives it

/** The most sound a message holds: 20 ms at 192 kHz, the highest rate Android's capture takes. */
internal const val MOST = 192_000 / 50 * FRAME

// How soon the relay looks again which app plays: where Android tells it of no change, and for the rate of an app
// routed at once
private const val LOOK_NS = 50_000_000L

// A change of media output need not change any player or send a playback callback.
private const val DEVICE_NS = 1_000_000_000L

// How soon the relay reads the mixer's dump again where a read failed: one that took too long, or found no mixer
private const val RETRY_NS = 500_000_000L

// How long the relay looks again, every 500 ms, where another app holds the direct output an app would go to: one that
// lost the music to it lets go in a moment. Past that, only as Android tells of a player that changed. The same where
// the mixer's dump keeps failing, though past that every 10 s (UNREAD_NS).
private const val HELD_NS = 5_000_000_000L

// How often the relay reads the mixer's dump again, past those 5 s, where it keeps failing: the same players may play
// on for an album, and the mixer may answer again meanwhile.
private const val UNREAD_NS = 10_000_000_000L

// The relayed app paused a moment ago: Intact lets go of its output, as the app's own output would go to sleep, so
// Bluetooth may change its codec meanwhile. Its stream drains first, and Android lets go of it half a second later.
// Not at once: a skip to another track may pause the app for a moment.
private const val REST_NS = 250_000_000L

// Not playing for 30 s: paused for a while. Till then the capture goes on, silent: a stopped capture has Android take
// the app back to its mixer, and to start there, as it plays again, for a moment.
private const val QUIET_NS = 30_000_000_000L

/** A message from the relay: a header of its kind and its length, then that many bytes. */
internal const val HEADER = 3
internal const val ROUTE = 'R'.code // An app's sound comes from now on: its rate, then its uid, 4 bytes each
internal const val SOUND = 'S'.code // 20 ms of it, at most MOST bytes
internal const val IDLE = 'I'.code // No app's sound comes now: the output is let go of
internal const val PAUSE = 'P'.code // The app paused: the output is let go of, till its sound comes again

private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
private val SPACES = Regex("""\s+""")

/** An app's sound, relayed: its uid, and the rate of its track, which the capture runs at. */
internal data class Route(val uid: Int, val rate: Int)

/** A rate Android's capture takes: the only rates the relay tells of. */
internal fun fits(rate: Int) = rate in 8000..192_000

/**
 * Whether Android's capture on this device takes [rate], by the rates its remote submix lists, [listed] (empty: any
 * rate). A rate not on the list Android doesn't refuse: it captures at another, the list's first, as 8 kHz on the
 * Legion for 88.2 kHz, and the music plays on at that. Null where Android lists no capture: then any rate is taken,
 * unchecked.
 */
internal fun captureTakes(rate: Int, listed: List<IntArray>?) =
    listed.isNullOrEmpty() || listed.all { it.isEmpty() || rate in it }

/**
 * The devices the relay helps with, as AudioDeviceInfo types: headphones, a speaker or a DAC by Bluetooth (A2DP, LE
 * Audio or a hearing aid), USB or a wire. Not the built-in speaker, nor HDMI or the earpiece: a direct output there
 * gains nothing, where Android has one at all (on the Legion, Dolby puts every direct stream to the speaker on its mixer).
 */
internal val LISTENING = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
)

/** Whether music goes where the relay helps, by the device [types] Android plays media to now; null: not known. */
internal fun listening(types: List<Int>?) = types == null || types.any { it in LISTENING }

/** Where Android plays media now: its devices, by their ids, and whether the relay helps there ([listening]). */
internal data class Destination(val ids: List<Int>, val listens: Boolean)

/**
 * Whether [apk], the APK a relay was started from, is gone: Intact was installed anew since, as Android puts each
 * install in a folder of its own and removes the one before.
 */
internal fun replaced(apk: String) = !File(apk).exists()

/**
 * The sound of the music app that plays, for Audio relay: run as the adb shell, by the README's line, as Android
 * lets the shell route another app's sound, and no app. While Intact is connected and a music app plays through one
 * of Android's mixers, the app's music goes to Android's capture at its own rate instead, and on to Intact as it
 * comes; its other sounds stay on the mixer. When Intact lets go, or this ends, it goes back to the mixer. An app
 * Android plays direct is left as it is, as is one that asks not to be captured. It captures while the app plays, and
 * for 30 s after it pauses: once it has waited longer, or another app plays, nothing keeps the device awake for it. The
 * app relayed last is routed again the moment it plays. For Intact alone: a connection from any other app is closed
 * unanswered. Until the device restarts, or the relay started next asks it to end: one from the shell itself, not
 * killed, as Android tells the music apps to pause where a process that captures one's sound dies as it plays.
 */
// Android's audio policy isn't open to apps: called by name, as the shell, which may.
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
object Relay {
    // An audio manager without an app's context: one that only passes Android's news on, and calls its audio
    // service, needs none. Null where this Android has none such.
    private val manager by lazy {
        try {
            AudioManager::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "relay: manager", e)
            null
        }
    }

    // The rates Android's capture takes, by each remote submix it lists: null where it lists none, or has no manager.
    private val captureRates by lazy {
        try {
            manager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.filter { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }?.map { it.sampleRates }?.ifEmpty { null }
        } catch (e: RuntimeException) {
            Log.w(TAG, "relay: capture rates", e)
            null
        }
    }

    private val media by lazy { AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build() }
    // Where Android plays media now, as it tells the shell; null where it tells none.
    private fun mediaOutput(): Destination? {
        val m = manager ?: return null
        return try {
            m.getAudioDevicesForAttributes(media).takeIf { it.isNotEmpty() }?.let { all ->
                Destination(all.map { it.id }.sorted(), listening(all.map { it.type }))
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "relay: media devices", e)
            null
        }
    }

    // Android's news of the players, and of each route's audio policy, on a thread of its own: the main thread waits
    // for connections, and would never take it.
    private val events by lazy { HandlerThread("relay-events").apply { start() }.looper }

    @JvmStatic
    fun main(args: Array<String>) {
        // Intact's uid: a connection from it alone is served. Uninstalled and installed again, it has another, and
        // the relay is started again, as for another install.
        val intact = uidOf(BuildConfig.APPLICATION_ID) ?: error("${BuildConfig.APPLICATION_ID} isn't installed")
        endBefore()
        val server = listen()
        // Audio relay's service, where Direct output is on: it connects from there. A start from the shell Android
        // allows.
        try {
            val p = ProcessBuilder("am", "start-foreground-service", "-n", "${BuildConfig.APPLICATION_ID}/.DetourService")
                .redirectErrorStream(true).start()
            p.inputStream.use { it.readBytes() }
            p.waitFor()
        } catch (e: IOException) {
            Log.w(TAG, "relay: service", e)
        }
        var served: Triple<Thread, AtomicBoolean, Socket>? = null // Intact's connection: its thread, end and socket
        while (true) {
            val client = server.accept()
            val from = client.inetAddress
            val peer = File("/proc/net/tcp6").let { if (it.exists()) uidIn(it.readText(), from, client.port) else null }
                ?: uidIn(File("/proc/net/tcp").readText(), from, client.port)
            val next = peer == Process.myUid() // A relay started next, as the shell
            if (!next && peer != intact) {
                Log.w(TAG, "relay: refused uid $peer")
                client.close()
                continue
            }
            // Intact's connection before ends first, its route with it: Intact connected anew, or this ends. Its
            // socket closed at once: a write that waits for Intact to read, as while it opens its output, ends.
            served?.let { (t, gone, c) ->
                gone.set(true)
                c.close()
                t.join(2000)
            }
            served = null
            if (next) {
                client.close() // Told: the route has ended
                server.close()
                exitProcess(0)
            }
            val gone = AtomicBoolean()
            val t = thread(name = "relay-serve") {
                try {
                    serve(client, intact, gone)
                } catch (e: Exception) {
                    if (!gone.get()) Log.w(TAG, "relay", e) // Not where it was ended, its socket closed
                } finally {
                    client.close()
                }
            }
            served = Triple(t, gone, client)
        }
    }

    /**
     * The relay that ran asked to end, as the shell may: it ends its route first, so Android takes the app back to
     * its mixer as it plays on, and then lets go of the port.
     */
    private fun endBefore() {
        try {
            Socket().use {
                it.connect(InetSocketAddress(LOOPBACK, RELAY_PORT), 1000)
                it.soTimeout = 3000
                it.getInputStream().read() // Closed once it has ended its route
            }
        } catch (e: IOException) {
            // None ran, or it didn't hear: listen() sees to that
        }
    }

    /**
     * The port, once the relay before lets go of it. One that doesn't, as one of a version before it was asked to
     * end, is ended after 2 s.
     */
    private fun listen(): ServerSocket {
        var tries = 30
        while (true) {
            try {
                return ServerSocket(RELAY_PORT, 1, LOOPBACK)
            } catch (e: BindException) {
                when (--tries) {
                    10 -> endOthers()
                    0 -> throw e
                }
                Thread.sleep(100)
            }
        }
    }

    /** The relays that run besides this one, killed: found by their command line, which starts with the name. */
    private fun endOthers() {
        val me = Process.myPid()
        File("/proc").listFiles()?.forEach {
            val pid = it.name.toIntOrNull() ?: return@forEach
            val line = try {
                File(it, "cmdline").readText()
            } catch (e: IOException) {
                return@forEach
            }
            if (pid != me && line.startsWith("intact-relay")) Process.killProcess(pid)
        }
    }

    /**
     * Intact's version first: of another, or where Intact was installed anew since the relay started, the relay
     * is another install's, and says so ("old"). Then "refused" where this Android lacks what the relay calls by name,
     * or "ready" and the sound from then on, till [gone].
     */
    private fun serve(client: Socket, own: Int, gone: AtomicBoolean) {
        client.soTimeout = 2000
        client.tcpNoDelay = true
        val input = client.getInputStream()
        val output = client.getOutputStream()
        fun answer(s: String) = output.write("$s\n".toByteArray())
        if (line(input) != BuildConfig.VERSION_CODE.toString() || replaced(System.getProperty("java.class.path"))) {
            return answer("old")
        }
        // Android's own names, which another Android may not have: asked for once here, as a route would.
        val players = try {
            Policy(own, 44_100)
            Players()
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "relay: names", e)
            return answer("refused")
        }
        answer("ready")
        relay(players, own, client, input, output, gone)
    }

    /**
     * The sound of the app the watch names to Intact, 20 ms at a time, until Intact goes: its rate first, as the
     * route starts; that it paused, a moment into a pause; that its sound ends, as the route ends.
     */
    private fun relay(players: Players, own: Int, client: Socket, input: InputStream, output: OutputStream, gone: AtomicBoolean) {
        val me = Thread.currentThread()
        try {
            // Ahead of the shell's other work: a late read loses sound
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (e: Exception) {
            Log.w(TAG, "relay: priority", e)
        }
        val watch = Watch(own, { players.playing() }, { players.capturable(it) })
        watch.relaying = me
        // Intact sends nothing after its version: the end of its connection is its end, heard here also while nothing
        // is sent, and so is anything else from it.
        client.soTimeout = 0
        thread(name = "relay-end", isDaemon = true) {
            try {
                input.read()
            } catch (e: IOException) {
                // Its end too
            }
            gone.set(true)
            LockSupport.unpark(me) // Both wait for news: they end now
            watch.looking?.let(LockSupport::unpark)
        }
        val news = players.listen { watch.told(players.started(it)) }
        // Apart, so a read of the mixer's dump holds up no capture. It looks as Android tells of a change, and as its
        // own wait is up; every 50 ms where this Android tells none, but after a failed read only once it is due.
        watch.looking = thread(name = "relay-watch", isDaemon = true) {
            while (!gone.get()) {
                val wait = try {
                    watch.look()
                } catch (e: Exception) {
                    Log.w(TAG, "relay: watch", e)
                    LOOK_NS
                }
                val next = if (news == null && wait != RETRY_NS) minOf(wait, LOOK_NS) else wait
                LockSupport.parkNanos(watch.deviceWait(next))
            }
        }
        val message = ByteArray(HEADER + MOST)
        var now: Route? = null
        var resting = false // Intact was told the app paused: its silence isn't sent
        var policy: Policy? = null
        var record: AudioRecord? = null
        fun end() {
            record?.release() // Which stops it first, and throws nothing
            record = null
            policy?.unregister()
            policy = null
        }
        try {
            while (!gone.get()) {
                val want = watch.route
                if (want != now) {
                    if (now != null) {
                        end()
                        header(message, IDLE, 0)
                        output.write(message, 0, HEADER)
                        now = null
                    }
                    resting = false
                    if (want != null) {
                        // A route that won't start, as where a later Android moved a name, is refused for this app
                        // till its players change: the connection stays, rather than Intact coming back every 2 s.
                        val failure = try {
                            val r = Policy(want.uid, want.rate).also { policy = it }.register()
                            record = r
                            check(r != null && r.state == AudioRecord.STATE_INITIALIZED) { "capture not initialized" }
                            r.startRecording()
                            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "capture did not start" }
                            null
                        } catch (e: ReflectiveOperationException) {
                            e
                        } catch (e: RuntimeException) {
                            e
                        }
                        if (failure != null) {
                            Log.w(TAG, "relay: route", failure)
                            end()
                            watch.failed(want)
                            continue
                        }
                        now = want
                        header(message, ROUTE, 8)
                        ByteBuffer.wrap(message, HEADER, 8).putInt(want.rate).putInt(want.uid)
                        output.write(message, 0, HEADER + 8)
                    }
                }
                val r = record
                val at = now
                if (r == null || at == null) {
                    LockSupport.park() // Till a route starts, or Intact goes: each wakes it
                    continue
                }
                val n = r.read(message, HEADER, at.rate / 50 * FRAME, AudioRecord.READ_BLOCKING)
                if (n < 0) { // The same for a capture that fails: the route ends above, as the watch names none
                    Log.w(TAG, "relay: capture $n")
                    watch.failed(at)
                    continue
                }
                // The app paused a moment ago: its silence isn't sent, and Intact lets go of its output. The app's
                // first sound opens one again, also before Android tells that it plays.
                val q = watch.quiet
                if (q != 0L && System.nanoTime() - q >= REST_NS && silent(message, HEADER, n)) {
                    if (!resting) {
                        header(message, PAUSE, 0)
                        output.write(message, 0, HEADER)
                        resting = true
                    }
                    continue
                }
                resting = false
                header(message, SOUND, n)
                output.write(message, 0, HEADER + n)
            }
        } finally {
            try {
                end() // First: the app's sound back to its mixer, whatever closing the listener does
            } finally {
                news?.close() // Also where that throws: a relay that runs on keeps no listener of a connection gone
            }
        }
    }

    /** A package's uid, as the package manager tells it; null where it isn't installed. */
    private fun uidOf(name: String): Int? = try {
        val p = ProcessBuilder("cmd", "package", "list", "packages", "-U", name).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        Regex("""^package:${Regex.escape(name)} uid:(\d+)""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.toInt()
    } catch (e: IOException) {
        null
    }

    /**
     * Which app's sound to relay, looked at as Android tells of a player that changed: the apps' players that play
     * media now, as Android's audio service lists them ([playing]), and where the mixer's dump has their tracks. The
     * dump is read only as those players change. Android's own calls passed in, so a test runs it without them.
     */
    internal class Watch(
        private val own: Int,
        private val playing: () -> List<Player>,
        private val allowed: (Int) -> Boolean, // Whether an app's manifest lets Android capture it, by its uid
        // Whether a direct output takes a rate, in bits
        private val direct: (Int, Int) -> Boolean = { r, b -> directHere(r, b, 2) },
        private val flinger: () -> Flinger? = { dumpsys("media.audio_flinger") { parseFlinger(it) } },
        private val clock: () -> Long = { System.nanoTime() },
        // Whether Android's capture takes a rate, as it lists them
        private val captures: (Int) -> Boolean = { captureTakes(it, captureRates) },
        // Where music goes now
        private val output: () -> Destination? = { mediaOutput() },
    ) {
        /** The app whose sound goes to the capture now, and at what rate; null for none. */
        @Volatile
        var route: Route? = null
            private set

        @Volatile
        var relaying: Thread? = null // The relay's own, woken as the route changes

        @Volatile
        var looking: Thread? = null // This one's, woken as Android tells of a change

        @Volatile
        private var last: Route? = null // The app relayed last: routed at once as it plays again, at the rate it had

        private val news = AtomicReference<List<Player>?>() // Android's players that play, as it last told of them
        private var judged = emptySet<Int>() // The players last judged, by their ids
        private var seen = emptySet<Int>() // The relayed app's own, last read for their rate
        private var allows = emptyMap<Int, Boolean>() // Whether each player's app may be captured, by its id
        /** Since when the relayed app is found not playing, as [clock] has it; 0 while it plays. */
        @Volatile
        var quiet = 0L
            private set

        // The players last judged, where another app held the direct output, or an app's track wasn't there yet
        private var heldFor = emptySet<Int>()
        private var heldSince = 0L // Since when, as [clock] has it
        private var unreadFor = emptySet<Int>() // The players whose read of the mixer's dump failed last
        private var unreadSince = 0L // Since when, as [clock] has it
        private var unreadTill = 0L // Not read again for them before then, past the first 5 s; 0 within those
        private var watchingDevice = false
        private var listened = false
        private var wentTo: Destination? = null // Where music went at the last look that asked

        fun deviceWait(wait: Long): Long = if (watchingDevice) minOf(wait, DEVICE_NS) else wait

        /** Android's news: the players that play [now]. */
        fun told(now: List<Player>) {
            news.set(now)
            looking?.let(LockSupport::unpark)
        }

        /**
         * Which app to relay now, as its players stand. The ns till it looks again without news of them: the rest of a
         * pause's 30 s, 50 ms for the rate of an app routed at once, 500 ms where the mixer's dump failed or another
         * app holds the direct output, 10 s where the dump keeps failing, else none (Long.MAX_VALUE).
         */
        fun look(): Long {
            // A player that started a moment ago may have stopped again since: as Android told it, where it did.
            val told = news.getAndSet(null)
            val now = told ?: playing()
            val media = now.filter {
                it.usage == AudioAttributes.USAGE_MEDIA && it.uid >= Process.FIRST_APPLICATION_UID && it.uid != own
            }
            // An app that asks not to be captured, by its manifest or by one of its players that play, is left
            // alone. Its manifest is asked of Android as each player starts.
            val manifest = media.associate { it.id to (allows[it.id] ?: allowed(it.uid)) }
            allows = manifest
            val shy = media.filter { !it.capturable || !manifest.getValue(it.id) }.mapTo(HashSet()) { it.uid }
            val music = media.filter { it.uid !in shy }
            if (music.isEmpty()) unreadFor = emptySet() // Players that play again are read again at once
            watchingDevice = route != null || music.isNotEmpty()
            val to = if (watchingDevice) output() else null
            // Another device, the relay helping at both, as from a DAC to headphones: the players judged anew there, as
            // for a move from the speaker, also the same player playing on. The device may have a direct output for
            // the app's rate where the one before had none, or none where it had.
            val moved = to != null && wentTo != null && to.ids != wentTo?.ids
            if (to != null) wentTo = to
            val listens = watchingDevice && to?.listens != false
            if (listens != listened || moved) {
                listened = listens
                judged = emptySet()
                heldFor = emptySet()
                unreadFor = emptySet()
            }
            // Only judge a new route after music moves back to where the relay helps, even for the same player.
            if (!listens && watchingDevice) {
                if (route != null) set(null)
                last = null
                return Long.MAX_VALUE
            }
            var r = route
            if (moved && r != null) {
                seen = emptySet() // Its rate read anew, as the new device plays it
                if (!supports(r.rate)) { // No direct output there for it: back to its mixer, the others judged
                    set(null)
                    last = null
                    r = null
                }
            }
            if (r != null) {
                val mine = music.filter { it.uid == r.uid }
                if (mine.isNotEmpty()) {
                    // After a pause its rate is read again: one player may play the next track, at another rate, or
                    // to another device.
                    if (quiet != 0L) {
                        seen = emptySet()
                        heldFor = emptySet()
                    }
                    quiet = 0L
                    // A new player of its own may play at another rate: the route starts anew at that one, where the
                    // device has a direct output for it; else the app goes back to its mixer.
                    val ids = mine.mapTo(HashSet()) { it.id }
                    if (ids != seen) {
                        unreadWait(ids)?.let { return it }
                        val f = read() ?: return unread(ids)
                        judged = music.mapTo(HashSet()) { it.id } // If the capture fails, these players wait.
                        val rate = rateOf(f, mine.map { p -> p.pid })
                        if (rate == null && again(ids)) return RETRY_NS // Its track isn't there yet
                        seen = ids
                        heldFor = emptySet()
                        if (rate != null && !supports(rate)) {
                            set(null)
                            last = null // Nor routed again at the rate it had, as it plays on
                        } else if (rate != null && rate != r.rate) set(Route(r.uid, rate))
                    }
                    return Long.MAX_VALUE
                }
                // Another app plays, also one that asks not to be captured, or this one asks it now: the output is let
                // go of at once. Else after a while.
                if (media.isEmpty()) {
                    val t = clock()
                    if (quiet == 0L) quiet = t
                    if (t - quiet < QUIET_NS) return quiet + QUIET_NS - t
                }
                set(null)
                judged = emptySet()
            }
            // The app relayed last plays again, after a pause: routed now, before it opens the track it plays on, as
            // one does once Android moved it back to its mixer. Without the mixer's dump, which takes a while: at the
            // rate it had, and its own read at the next look, once its track plays on the capture. Not once another
            // app played since, which may hold the direct output: that only the dump tells.
            val l = last
            if (l != null) {
                if (media.any { it.uid != l.uid }) last = null
                else if (music.any { it.uid == l.uid } && supports(l.rate)) {
                    judged = music.mapTo(HashSet()) { it.id }
                    heldFor = emptySet()
                    seen = emptySet()
                    quiet = 0L
                    set(l)
                    return LOOK_NS
                }
            }
            val ids = music.mapTo(HashSet()) { it.id }
            // Where another app held the direct output, judged again as Android tells of any player: the one that
            // held it may have let go.
            if (ids == judged && (ids != heldFor || told == null)) return Long.MAX_VALUE
            if (music.isEmpty()) {
                judged = ids
                return Long.MAX_VALUE
            }
            unreadWait(ids)?.let { return it }
            val f = read() ?: return unread(ids) // Judged once it reads
            judged = ids
            var later = false
            for (p in music) {
                val rate = routable(f, p.pid)
                if (rate == null) {
                    // Android tells that an app plays before its track is there, long before for its MediaPlayer.
                    if (rateOf(f, listOf(p.pid)) == null) later = true
                    continue
                }
                if (!supports(rate)) continue
                // Android has one direct output: a stream opened for it meanwhile lands on a mixer, of no use.
                if (held(f, p.pid, own)) {
                    later = true
                    continue
                }
                seen = music.filter { it.uid == p.uid }.mapTo(HashSet()) { it.id }
                quiet = 0L
                heldFor = emptySet()
                set(Route(p.uid, rate))
                return Long.MAX_VALUE
            }
            if (!later) {
                heldFor = emptySet()
                return Long.MAX_VALUE
            }
            if (!again(ids)) return Long.MAX_VALUE
            judged = emptySet() // Judged again at the next look
            return RETRY_NS
        }

        /** Whether to look again shortly at the players [ids], held up or without a track yet: for 5 s. */
        private fun again(ids: Set<Int>): Boolean {
            val t = clock()
            if (heldFor != ids) {
                heldFor = ids
                heldSince = t
            }
            return t - heldSince < HELD_NS
        }

        /** The mixer's dump; null where it failed, or has no output, as while Android starts its mixer anew. */
        private fun read() = flinger()?.takeIf { it.outputs.isNotEmpty() }?.also { unreadFor = emptySet() }

        /**
         * The wait after a failed read for the players [ids]: 500 ms, for 5 s of failed reads; past that, 10 s, also
         * as Android tells of other players meanwhile ([unreadWait]).
         */
        private fun unread(ids: Set<Int>): Long {
            val t = clock()
            if (unreadFor != ids) {
                unreadFor = ids
                unreadSince = t
                unreadTill = 0L
            }
            if (t - unreadSince < HELD_NS) return RETRY_NS
            unreadTill = t + UNREAD_NS
            return UNREAD_NS
        }

        /** The rest of the 10 s before the players [ids] are read again, where the dump keeps failing; else null. */
        private fun unreadWait(ids: Set<Int>): Long? {
            if (ids != unreadFor || unreadTill == 0L) return null
            return (unreadTill - clock()).takeIf { it > 0 }
        }

        /** A rate the capture takes, and the current device plays direct. */
        private fun supports(rate: Int) =
            fits(rate) && captures(rate) && (direct(rate, 16) || direct(rate, 24))

        /** Android refused [r]: not tried again until the players change, nor at once as its app plays again. */
        fun failed(r: Route) {
            if (route == r) route = null
            if (last == r) last = null
        }

        private fun set(r: Route?) {
            route = r
            if (r != null) last = r
            relaying?.let(LockSupport::unpark)
        }
    }

    /**
     * A player that plays now: its app's uid and process, its id, the usage it named, and whether it lets its sound be
     * captured.
     */
    internal class Player(val uid: Int, val pid: Int, val id: Int, val usage: Int, val capturable: Boolean = true)

    /**
     * The players that play now, as Android's audio service tells the shell: by uid and process, unhidden. And whether
     * an app's manifest lets Android capture it.
     */
    private class Players {
        private val service = AudioManager::class.java.getDeclaredMethod("getService").apply { isAccessible = true }
            .invoke(null)!!
        private val configs = service.javaClass.getMethod("getActivePlaybackConfigurations")
        private val config = AudioPlaybackConfiguration::class.java
        private val uid = config.getMethod("getClientUid")
        private val pid = config.getMethod("getClientPid")
        private val id = config.getMethod("getPlayerInterfaceId")
        private val state = config.getMethod("getPlayerState")
        private val started = config.getField("PLAYER_STATE_STARTED").getInt(null)

        // The package manager, and its side for Android's own services, which Android's mixer asks whether an app's
        // manifest lets it be captured.
        private val packages = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null)!!
        private val names = packages.javaClass.getMethod("getPackagesForUid", Int::class.java)
        private val native = Class.forName("android.content.pm.IPackageManagerNative\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "package_native"))!!
        private val allows = native.javaClass.getMethod("isAudioPlaybackCaptureAllowed", Array<String>::class.java)

        fun playing() = started(configs.invoke(service) as List<*>)

        /**
         * Whether the app [uid] lets Android capture it, as Android's mixer asks: each of its packages must, by its
         * manifest. Not where Android can't tell, as for the mixer.
         */
        fun capturable(uid: Int) = try {
            val n = names.invoke(packages, uid) as Array<*>?
            !n.isNullOrEmpty() && (allows.invoke(native, n) as BooleanArray?)?.all { it } == true
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "relay: capture of $uid", e)
            false
        }

        /** Those of Android's players [all] that play. */
        fun started(all: List<*>) = all.mapNotNull {
            val c = it as AudioPlaybackConfiguration
            val a = c.audioAttributes
            if (state.invoke(c) != started) null
            else Player(
                uid.invoke(c) as Int, pid.invoke(c) as Int, id.invoke(c) as Int, a.usage,
                a.allowedCapturePolicy == AudioAttributes.ALLOW_CAPTURE_BY_ALL,
            )
        }

        /**
         * All of Android's players to [heard], each time one changes, as Android tells it: on the relay's thread for
         * its news, till closed. Null where this Android won't: then they are looked at every 50 ms alone.
         */
        fun listen(heard: (List<*>) -> Unit): AutoCloseable? {
            val callback = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) = heard(configs)
            }
            val manager = manager
            return try {
                if (manager == null) throw IllegalStateException("no manager")
                manager.registerAudioPlaybackCallback(callback, Handler(events))
                AutoCloseable { manager.unregisterAudioPlaybackCallback(callback) }
            } catch (e: Exception) {
                Log.w(TAG, "relay: news", e)
                null
            }
        }
    }

    /** An app's sound, by its uid, to a capture of its own, at [rate]: Android's mixer for it is passed by. */
    private class Policy(uid: Int, rate: Int) {
        private val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        private val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        private val mix: Any
        private val policy: Any
        private var registered = false

        init {
            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val rules = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val rule = rules.getConstructor().newInstance()
            rules.getMethod("addMixRule", Int::class.java, Any::class.java)
                .invoke(rule, ruleClass.getField("RULE_MATCH_UID").getInt(null), uid)
            // Its music alone: its other sounds, as a notification's, stay on its mixer. By leaving those out, not by
            // naming media: while a policy names it, Android tells no app that its headphones went away
            // (ACTION_AUDIO_BECOMING_NOISY), and the music would play on over the speaker.
            val without = rules.getMethod("excludeMixRule", Int::class.java, Any::class.java)
            val usage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            for (u in AudioAttributes::class.java.getMethod("getSdkUsages").invoke(null) as IntArray) {
                if (u != AudioAttributes.USAGE_MEDIA) without.invoke(rule, usage, AudioAttributes.Builder().setUsage(u).build())
            }
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val mixes = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val m = mixes.getConstructor(ruleClass).newInstance(rules.getMethod("build").invoke(rule))
            mixes.getMethod("setFormat", AudioFormat::class.java).invoke(m, format)
            val loopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
            mixes.getMethod("setRouteFlags", Int::class.java).invoke(m, loopBack)
            mix = mixes.getMethod("build").invoke(m)!!
            val policies = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val p = policies.getConstructor(Context::class.java).newInstance(*arrayOf<Any?>(null))
            // Its news, as it registers and ends, to a thread that takes it: else each would wait for good, and keep
            // its policy.
            policies.getMethod("setLooper", Looper::class.java).invoke(p, events)
            policies.getMethod("addMix", mixClass).invoke(p, mix)
            policy = policies.getMethod("build").invoke(p)!!
        }

        /** The app's sound goes to the capture from here: null where Android refused. */
        fun register(): AudioRecord? {
            val result = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", policyClass)
                .apply { isAccessible = true }.invoke(null, policy) as Int
            if (result != 0) {
                Log.w(TAG, "relay: policy refused, $result")
                return null
            }
            registered = true
            return policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix) as AudioRecord?
        }

        /**
         * Back to Android's mixer, once Android has it so: a relay that ends next leaves no route for Android to drop,
         * which it would tell the music apps of, to pause.
         */
        fun unregister() {
            if (!registered) return
            registered = false
            val m = manager
            if (m != null) AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass).invoke(m, policy)
            else AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass)
                .apply { isAccessible = true }.invoke(null, policy)
        }
    }
}

/**
 * The rate of process [pid]'s music where one of Android's mixers plays it, and not to a capture: where the relay
 * helps. Null where it plays elsewhere, as on a direct output, or not at all.
 */
internal fun routable(f: Flinger, pid: Int): Int? {
    for (o in f.outputs) for (t in o.tracks) {
        if (t.pid != pid || !t.active || !t.media) continue
        return if (o.mixed && o.devices.none { "REMOTE_SUBMIX" in it }) t.hz else null
    }
    return null
}

/**
 * The direct output process [pid]'s music would go to is held: a direct output to the same device has a track, playing
 * or paused, of any app but [own], [pid]'s own too. Android has one; Android 14's table, without the uids, tells none.
 */
internal fun held(f: Flinger, pid: Int, own: Int): Boolean {
    val plays = f.outputs.firstOrNull { o -> o.tracks.any { it.pid == pid && it.active && it.media } } ?: return false
    val to = plays.devices
    return f.outputs.any { o ->
        o.type == "DIRECT" && o.devices.any { it in to } && o.tracks.any { it.uid != null && it.uid != own }
    }
}

/** The rate of the music the processes [pids] play now, wherever it plays; null where they play none. */
internal fun rateOf(f: Flinger, pids: List<Int>) =
    f.outputs.firstNotNullOfOrNull { o -> o.tracks.firstOrNull { it.pid in pids && it.active && it.media }?.hz }

/** A track of music, as the relay routes it: media alone, not a game's or one of no usage. */
private val Track.media get() = !clip && usage == AudioAttributes.USAGE_MEDIA

/** A message's header at the start of [to]: its [kind], then its [size] in two bytes, the high one first. */
internal fun header(to: ByteArray, kind: Int, size: Int) {
    to[0] = kind.toByte()
    to[1] = (size shr 8).toByte()
    to[2] = size.toByte()
}

/** Whether [size] bytes of [from], from [at] on, are all silence: zeros. */
internal fun silent(from: ByteArray, at: Int, size: Int): Boolean {
    for (i in at until at + size) if (from[i].toInt() != 0) return false
    return true
}

/** The size a header at the start of [from] gives. */
internal fun size(from: ByteArray) = (from[1].toInt() and 0xFF shl 8) or (from[2].toInt() and 0xFF)

/**
 * The uid of the connection to the relay from [from]'s [port] on this device, as Android's table of TCP connections
 * has it (/proc/net/tcp, or tcp6, where an IPv4 address is one mapped); null where it has none. By the address too:
 * all of 127.x.x.x is this device, so an app could connect from 127.0.0.2 by the port Intact has on 127.0.0.1. Both
 * ends whole: an IPv6 address that ends as 127.0.0.1 does isn't it. Only a connection that stands (01): one that ended
 * a moment ago stays in the table a while, as root's (uid 0).
 */
internal fun uidIn(table: String, from: InetAddress, port: Int): Int? {
    if (from !is Inet4Address) return null // The relay listens on 127.0.0.1 alone
    // As the table writes an IPv4 address, its bytes the other way round: 127.0.0.1 is 0100007F.
    val local = from.address.reversed().joinToString("") { "%02X".format(it) } + ":" + hex4(port)
    val remote = "0100007F:" + hex4(RELAY_PORT)
    for (row in table.lineSequence()) {
        val f = row.trim().split(SPACES)
        if (f.size > 7 && f[3] == "01" && ipv4(f[1]) == local && ipv4(f[2]) == remote) return f[7].toIntOrNull()
    }
    return null
}

// tcp6 writes an IPv4 address mapped, ::ffff:127.0.0.1 as 0000000000000000FFFF00000100007F: read as tcp has it
private const val MAPPED = "0000000000000000FFFF0000"

private fun ipv4(end: String) = end.removePrefix(MAPPED)

private fun hex4(n: Int) = Integer.toHexString(n).uppercase().padStart(4, '0')

/** A line of at most 64 bytes, without its end; null where the stream ended first. */
internal fun line(input: InputStream): String? {
    val b = StringBuilder()
    while (b.length < 64) {
        val c = input.read()
        if (c < 0) return null
        if (c == '\n'.code) return b.toString()
        b.append(c.toChar())
    }
    return b.toString()
}
