package nl.stouthart.intact

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import nl.stouthart.soplay.Output
import nl.stouthart.soplay.silenceBytes
import nl.stouthart.soplay.usbOutput

/**
 * Audio relay: the music app's sound by way of the relay (Relay.kt), to the direct output at the app's own rate, past
 * Android's mixer. Its Direct output setting, and how it stands, for the screen; DetourService does the work.
 */
object Detour {
    /**
     * How it stands: off, connecting, no relay, another install's relay, refused by Android, ready, and with an app
     * relayed whose output Intact can't confirm is direct, as one Android put on its mixer after all (UNCONFIRMED).
     */
    enum class State { OFF, CONNECTING, ABSENT, OLD, REFUSED, READY, UNCONFIRMED }

    @Volatile
    var state = State.OFF
        private set

    /** The app whose sound plays through Intact now: its route started, and Intact's output opened. Null for none. */
    @Volatile
    var app: Int? = null
        private set

    /** Told of each change, on the connection's thread: the screen, while it shows. */
    val listeners = CopyOnWriteArraySet<() -> Unit>()

    internal fun set(s: State = state, uid: Int? = app) {
        if (s == state && uid == app) return
        state = s
        app = uid
        for (l in listeners) l()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("detour", Context.MODE_PRIVATE)

    /** Direct output, Audio relay's setting: off until chosen. */
    fun wanted(c: Context) = prefs(c).getBoolean("on", false)

    fun want(c: Context, on: Boolean) = prefs(c).edit().putBoolean("on", on).apply()

    /**
     * Intact swiped away from the recent apps while Audio relay's service ran: closed, as SoPlay is. The service ends,
     * so the relay gives the music app back to Android's mixer and waits; Direct output stays as it was. Until the
     * screen next shows, also past a restart, a relay that starts doesn't start the service.
     */
    fun closed(c: Context) = prefs(c).getBoolean("closed", false)

    // Saved before this returns: Android may end the process right after a swipe.
    @SuppressLint("ApplySharedPref")
    internal fun close(c: Context) = prefs(c).edit().putBoolean("closed", true).commit()

    /** The screen shows: open again. */
    fun open(c: Context) {
        if (closed(c)) prefs(c).edit().putBoolean("closed", false).apply()
    }

    /**
     * The relay has run on this device: the Audio relay card shows from then on. Told by the relay itself, as it
     * starts the service with Direct output off, or answers with Direct output on.
     */
    fun seen(c: Context) = prefs(c).getBoolean("seen", false)

    internal fun see(c: Context) {
        if (seen(c)) return
        prefs(c).edit().putBoolean("seen", true).apply()
        for (l in listeners) l()
    }

    /**
     * What the Audio relay card's line says of [s]: with the app relayed, by its name. A relay from another
     * install isn't this one's: none runs for it.
     */
    fun says(c: Context, s: State = state): String {
        val uid = app
        if (s == State.READY && uid != null) return c.getString(R.string.detour_playing, name(c, uid))
        if (s == State.UNCONFIRMED && uid != null) return c.getString(R.string.detour_unconfirmed, name(c, uid))
        return c.getString(
            when (s) {
                State.OFF -> R.string.off
                State.CONNECTING -> R.string.detour_connecting
                State.ABSENT, State.OLD -> R.string.detour_absent
                State.REFUSED -> R.string.detour_refused
                State.READY, State.UNCONFIRMED -> R.string.detour_ready
            },
        )
    }

    private var named: Pair<Int, String>? = null // The app relayed last, by uid, and its name: asked of Android once

    private fun name(c: Context, uid: Int): String {
        named?.let { (u, n) -> if (u == uid) return n }
        val pm = c.packageManager
        val pkg = pm.getPackagesForUid(uid)?.firstOrNull() ?: return c.getString(R.string.the_music_app)
        val label = try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
        return label.also { named = uid to it }
    }
}

private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

/**
 * The resync delay: the digital silence the output plays ahead of the sound each time it opens, in ms. Headphones and
 * DACs need a moment to lock onto a new stream, and what comes in that moment can crackle or be lost; with the silence
 * in front, they lock unheard. A USB DAC gets 500 ms.
 */
private const val RESYNC_MS = 250
private const val USB_RESYNC_MS = 500

/**
 * A route's stream that Android lets go of is opened anew this often as such (revive), as SoPlay does a track's. Past
 * that it counts as a failed write: no output for 2 s, as after a failed open, where SoPlay gives the track up.
 */
private const val REVIVES = 3

/**
 * The connection to the relay, and the music app's sound from it played as it comes: on the direct output where the
 * device has one, at the app's own rate. Looked for every 2 s while there is no relay, and at once as one starts
 * ([poke]). The output opens with the first sound, and closes as the relay says it ends; the device is kept awake only
 * while it is open.
 */
class DetourClient(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val awake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "intact:detour").apply { setReferenceCounted(false) }
    private var out: Output? = null // The connection's thread's alone
    private var revived = 0 // The times this route's stream was opened anew (revive)
    private var failedAt = 0L // The uptime an output last failed to open or write: not tried again for 2 s
    private var rate = 0 // The relayed app's, as the relay told it; the output's
    private var relayed: Int? = null // The relayed app, as the relay told it: shown once its output opens
    private val zeros = ByteBuffer.allocateDirect(MOST) // The resync delay's silence: direct buffers start as zeros

    @Volatile
    private var on = false

    @Volatile
    private var socket: Socket? = null
    private var thread: Thread? = null

    /** Connected from now on, until [stop]. */
    fun start() {
        if (on) return
        on = true
        Detour.set(Detour.State.CONNECTING)
        thread = thread(name = "detour", isDaemon = true) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) // Ahead of the screen's drawing
            } catch (e: Exception) { // Android may not let an app have it: it plays all the same
                Log.w(TAG, "detour: priority", e)
            }
            while (on) {
                val wait = session()
                if (on) LockSupport.parkNanos(this, wait * 1_000_000L)
            }
        }
    }

    /** Connects at once where it waits for the relay: one that starts starts the service, which pokes this. */
    fun poke() {
        thread?.let(LockSupport::unpark)
    }

    /** Let go of at once: the app's sound goes back to Android's mixer as the relay sees the end. */
    fun stop() {
        on = false
        try {
            socket?.close() // Its read ends, and with it the connection
        } catch (e: IOException) {
            // Closed all the same
        }
        thread?.let { LockSupport.unpark(it) }
        thread = null
        Detour.set(Detour.State.OFF, null)
    }

    /** How it stands now, unless Direct output was turned off meanwhile: that stands. */
    private fun set(s: Detour.State, uid: Int? = null) {
        if (on) Detour.set(s, uid)
    }

    /** One connection to the relay, to its end or the setting's: the ms to wait before the next. */
    private fun session(): Long {
        val s = Socket()
        socket = s
        try {
            if (!on) return 0
            s.connect(InetSocketAddress(LOOPBACK, RELAY_PORT), 1000)
            s.soTimeout = 5000 // The relay asks Android for its names first
            s.tcpNoDelay = true
            val output = s.getOutputStream()
            output.write("${BuildConfig.VERSION_CODE}\n".toByteArray())
            val input = s.getInputStream()
            val state = when (line(input)) {
                "ready" -> Detour.State.READY
                "old" -> Detour.State.OLD
                "refused" -> Detour.State.REFUSED
                else -> Detour.State.ABSENT
            }
            set(state)
            if (state != Detour.State.ABSENT) Detour.see(context)
            if (state != Detour.State.READY) return if (state == Detour.State.OLD) 2000 else 10_000
            s.soTimeout = 0 // The relay is quiet while no app plays
            play(DataInputStream(input))
            set(Detour.State.ABSENT) // The relay ended
            return 2000
        } catch (e: IOException) {
            set(Detour.State.ABSENT)
            return 2000
        } finally {
            socket = null
            s.close()
            letGo()
        }
    }

    /**
     * The relay's messages, until it ends or Direct output is turned off: an app's rate as its sound starts, the sound
     * to the output, its pause or end to let go of it. Sound that waits here plays that much later, and the output
     * takes it at the rate it comes: what piles up while the output starts, a second or more over Bluetooth, would
     * stay behind for good. Past 200 ms, what waits is passed over, down to its last 20 ms.
     */
    private fun play(input: DataInputStream) {
        val message = ByteArray(HEADER + MOST)
        val buffer = ByteBuffer.allocateDirect(MOST)
        var behind = false
        while (on) {
            input.readFully(message, 0, HEADER)
            val size = size(message)
            if (size > MOST) throw IOException("message of $size")
            input.readFully(message, HEADER, size)
            when (message[0].toInt()) {
                ROUTE -> {
                    // Only a rate the relay tells of: one Android's output takes. Another could be no relay's.
                    val (r, u) = ByteBuffer.wrap(message, HEADER, 8).let { it.int to it.int }
                    if (size != 8 || !fits(r)) throw IOException("route of $size bytes, at $r Hz")
                    if (r != rate) letGo() // Opened for another rate
                    rate = r
                    relayed = u
                    revived = 0
                }
                IDLE -> {
                    letGo()
                    relayed = null
                    set(Detour.State.READY, null)
                }
                PAUSE -> letGo() // As the app's own output would go to sleep; its next sound opens one again
                SOUND -> {
                    val chunk = rate / 50 * FRAME
                    val waiting = input.available()
                    if (waiting > 10 * chunk) behind = true
                    if (behind && waiting >= HEADER + chunk) continue
                    behind = false
                    write(message, size, buffer)
                }
            }
        }
    }

    /** [size] bytes of sound, in whole frames: Android's capture reads those. */
    private fun write(message: ByteArray, size: Int, buffer: ByteBuffer) {
        val whole = size - size % FRAME
        if (whole == 0) return
        if (rate <= 0) return // No route told yet
        val o = out ?: open() ?: return
        buffer.clear()
        buffer.put(message, HEADER, whole)
        put(o, buffer, whole)
    }

    /** [size] bytes of [buffer] to [o]; where that fails, the output is let go of, and the next sound opens one. */
    private fun put(o: Output, buffer: ByteBuffer, size: Int): Boolean {
        var at = 0
        while (at < size) {
            val n = o.write(buffer, at, size - at)
            if (n == Output.DEAD && revive()) return false
            if (n <= 0) {
                Log.w(TAG, "detour: write $n")
                failed() // Not opened anew at each message, where writes keep failing
                letGo()
                return false
            }
            at += n
        }
        return true
    }

    /**
     * Android let go of the stream, as when it moves the music to a direct output another app has just let go of:
     * the next sound opens another, which waits for that output (Output.open), as SoPlay does. False after [REVIVES]:
     * then a failed write.
     */
    private fun revive(): Boolean {
        if (++revived > REVIVES) return false
        Log.w(TAG, "stream let go of: opened anew")
        letGo()
        return true
    }

    /**
     * An output for the app's sound, at its rate, started, with the resync delay's silence first; the device kept
     * awake until it is let go of, as the relay ends the route. SoPlay's output: the direct one where the device has
     * one, tried again as Android lets go of it, else the mixer, played on as SoPlay plays on it.
     */
    @SuppressLint("WakelockTimeout")
    private fun open(): Output? {
        if (SystemClock.uptimeMillis() < failedAt + 2000) return null
        val o = Output.open(audio, rate, 16, 2) { !on }
        if (o == null) {
            failed()
            return null
        }
        awake.acquire()
        out = o
        o.start()
        var left = silenceBytes(rate, 2, 16, if (audio.usbOutput() != null) USB_RESYNC_MS else RESYNC_MS)
        while (left > 0 && on) { // As SoPlay's silence, which ends as the player quits
            val n = minOf(left, MOST)
            if (!put(o, zeros, n)) return null
            left -= n
        }
        // Relaying once the output is direct. Android may put it on its mixer after all, as while another app takes
        // the direct output meanwhile: the card says so, rather than Relaying in green.
        set(if (o.direct) Detour.State.READY else Detour.State.UNCONFIRMED, relayed)
        return o
    }

    /**
     * An output failed to open or write: not tried again for 2 s, and the card says Relaying no more, as nothing plays,
     * till one opens. A pause lets go of the output too, but keeps it.
     */
    private fun failed() {
        failedAt = SystemClock.uptimeMillis()
        set(Detour.State.READY, null)
    }

    /**
     * Lets go of the output, and of the device: as the route ends, or Audio relay does. The next sound opens one
     * again.
     */
    private fun letGo() {
        val o = out ?: return
        out = null
        o.close()
        awake.release()
    }
}
