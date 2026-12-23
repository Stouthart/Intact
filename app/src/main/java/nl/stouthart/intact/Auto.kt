package nl.stouthart.intact

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_PRIVILEGED
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothProfile.A2DP
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

/** After the last Bluetooth or playback notice, one look: a connection and a new track both come as a burst. */
private const val SETTLE_MS = 2000L

/**
 * The Auto lock setting, off until turned on. On, Android tells the app when the headphones it is paired with
 * connect and disconnect, by starting AutoService, and locks follow by themselves.
 */
object AutoMode {
    private fun prefs(c: Context) = c.getSharedPreferences("auto", Context.MODE_PRIVATE)

    fun on(c: Context) = prefs(c).getBoolean("on", false)

    /** Run on the main thread as Auto lock is turned on or off: a running AutoService starts or stops listening. */
    val listeners = CopyOnWriteArraySet<Runnable>()

    /** The headphones a lock from Auto lock was refused for, its stream awake with no music paused for it. */
    @Volatile var refused: String? = null

    /**
     * Saves [on], has Android tell of each pair the app is paired with, or of none, and tells a running AutoService:
     * Android neither stops it as it's turned off nor tells it of headphones already connected as it's turned on.
     */
    fun set(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("on", on).apply()
        for (a in c.getSystemService(CompanionDeviceManager::class.java).myAssociations) watch(c, a, on)
        listeners.forEach(Runnable::run)
    }

    /** Has Android tell, or stop telling, when the headphones of pairing [a] connect and disconnect. */
    fun watch(c: Context, a: AssociationInfo, on: Boolean) {
        val cdm = c.getSystemService(CompanionDeviceManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 36) {
                val r = ObservingDevicePresenceRequest.Builder().setAssociationId(a.id).build()
                if (on) cdm.startObservingDevicePresence(r) else cdm.stopObservingDevicePresence(r)
            } else {
                watchByAddress(cdm, a.deviceMacAddress?.toString() ?: return, on)
            }
        } catch (e: Exception) { // As for a pairing removed meanwhile.
            Log.w(TAG, "presence", e)
        }
    }

    /** Android 14 and 15: by the headphones' address. */
    @Suppress("DEPRECATION")
    private fun watchByAddress(cdm: CompanionDeviceManager, address: String, on: Boolean) {
        if (on) cdm.startObservingDevicePresence(address) else cdm.stopObservingDevicePresence(address)
    }
}

/**
 * Started by Android while headphones the app is paired with are connected, with Auto lock on; stopped once they are
 * gone. It locks them once as they connect, unless their report says they hold already, and again where the music
 * that plays needs LDAC at another rate: Sample rate follows that music, as on the screen, and the lock aims there.
 * It looks a moment after each notice of Bluetooth or of playback, and reads the music only while some plays.
 */
class AutoService : CompanionDeviceService(), BluetoothProfile.ServiceListener {
    private val main = Handler(Looper.getMainLooper())
    private val adapter get() = getSystemService(BluetoothManager::class.java).adapter
    private val audio get() = getSystemService(AudioManager::class.java)
    private val present = HashSet<Int>() // The pairings Android told of as connected, by its id for them
    private val looked = HashSet<String>() // Headphones looked at since they connected, by address
    private val tried = HashMap<String, MutableSet<Int>>() // The rates tried on each connection
    private var pending: Pair<String, Int>? = null // The last lock, which may have been refused before trying
    private val retried = HashSet<String>() // Headphones whose refused lock went again since they connected: once
    private val toggled = Runnable { if (AutoMode.on(this)) start() else stop() }
    private var a2dp: BluetoothA2dp? = null
    private var watching = false
    private var gen = 0 // Counts the notices: a music read begun before the last one counts for nothing
    private val look = Runnable { look() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = soon()
    }

    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = soon()
    }

    // Android 14 and 15 tell by these; 16 and later by onDevicePresenceEvent. Either way once per connection here.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceAppeared(a: AssociationInfo) = appeared(a.id)

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceDisappeared(a: AssociationInfo) = gone(a.id)

    override fun onDevicePresenceEvent(e: DevicePresenceEvent) {
        if (Build.VERSION.SDK_INT < 36) return
        when (e.event) {
            DevicePresenceEvent.EVENT_BT_CONNECTED -> appeared(e.associationId)
            DevicePresenceEvent.EVENT_BT_DISCONNECTED -> gone(e.associationId)
        }
    }

    // Android binds this only while headphones the app is paired with are connected, and binds it again after the app
    // restarted, as after an update, without telling of them again: it listens from here, not only as they appear.
    override fun onCreate() {
        super.onCreate()
        AutoMode.listeners += toggled
        if (AutoMode.on(this)) start()
    }

    override fun onDestroy() {
        AutoMode.listeners -= toggled
        stop()
        super.onDestroy()
    }

    private fun appeared(id: Int) {
        present += id
        if (AutoMode.on(this)) start()
    }

    private fun start() {
        if (!watching) {
            watching = true
            val filter = IntentFilter().apply {
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED) // The stream asleep: a lock that waits may go.
                addAction(ACTION_ACTIVE_DEVICE_CHANGED)
                addAction(ACTION_CODEC_CONFIG_CHANGED)
            }
            // Only a sender holding BLUETOOTH_PRIVILEGED (the Bluetooth stack) can ask for a look.
            registerReceiver(receiver, filter, BLUETOOTH_PRIVILEGED, null, RECEIVER_EXPORTED)
            audio.registerAudioPlaybackCallback(playback, main)
            if (adapter.isEnabled) adapter.getProfileProxy(this, this, A2DP)
        }
        soon()
    }

    private fun gone(id: Int) {
        present -= id
        // Their next connection sets LDAC up anew: they get a first look, and a lock, again.
        val address = getSystemService(CompanionDeviceManager::class.java).myAssociations
            .firstOrNull { it.id == id }?.deviceMacAddress?.toString()
        if (address != null) {
            looked.removeAll { it.equals(address, ignoreCase = true) }
            retried.removeAll { it.equals(address, ignoreCase = true) }
            tried.keys.removeAll { it.equals(address, ignoreCase = true) }
            if (pending?.first.equals(address, ignoreCase = true)) pending = null
        }
        // On, as long as a paired pair is connected, also one Android didn't tell of (connected before the app
        // restarted); Android unbinds this once none is.
        if (present.isEmpty() && !pairedConnected()) stop()
    }

    private fun pairedConnected() = checkSelfPermission(BLUETOOTH_CONNECT) == PERMISSION_GRANTED && try {
        a2dp?.connectedDevices?.any { isPaired(it) } == true
    } catch (e: Exception) { // As with Bluetooth going off meanwhile: as if none
        false
    }

    private fun stop() {
        if (!watching) return
        watching = false
        gen++
        main.removeCallbacks(look)
        unregisterReceiver(receiver)
        audio.unregisterAudioPlaybackCallback(playback)
        a2dp?.let { adapter.closeProfileProxy(A2DP, it) }
        a2dp = null
        looked.clear()
        retried.clear()
        tried.clear()
        pending = null
    }

    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
        // Asked for before a stop, answered after it; or a second answer: closed, so none is left open.
        if (!watching || a2dp != null && a2dp !== proxy) return adapter.closeProfileProxy(A2DP, proxy)
        a2dp = proxy as BluetoothA2dp
        soon()
    }

    override fun onServiceDisconnected(profile: Int) {
        a2dp = null
    }

    private fun soon() {
        gen++
        main.removeCallbacks(look)
        main.postDelayed(look, SETTLE_MS)
    }

    private fun look() {
        // Turning it off stops this at once (AutoMode.listeners); a look after it, as one queued, stops it too.
        if (!AutoMode.on(this)) return stop()
        val a = a2dp ?: return
        if (Last.isLocking) return soon() // A lock runs, from here or a tap: a look once it's done.
        if (checkSelfPermission(BLUETOOTH_CONNECT) != PERMISSION_GRANTED) return
        try {
            val d = activeHeadphones(a) ?: return
            if (!isPaired(d)) return
            val status = a.codecStatus(d) ?: return
            if (!status.agreed) return soon() // Codecs still being agreed on: a lock now would be dropped
            val c = status.codecConfig ?: return
            // Headphones without LDAC are left alone, with no lock to say so each time they connect.
            val mask = status.codecsSelectableCapabilities.firstOrNull { it.isLdac }?.sampleRate ?: return
            val r = c.reported(ldacBits(status))
            val path = Phone.path(this)
            // A lock refused as the stream woke, with no music paused for it: once more per connection, as if they
            // had just connected.
            AutoMode.refused?.let { who ->
                AutoMode.refused = null
                if (retried.none { it.equals(who, ignoreCase = true) }) {
                    retried += who
                    looked.removeAll { it.equals(who, ignoreCase = true) }
                    pending?.takeIf { it.first.equals(who, ignoreCase = true) }?.let { (device, hz) ->
                        tried[device]?.remove(hz)
                    }
                }
            }
            val first = d.address !in looked
            val playing = audio.isMusicActive // Asked once: each ask goes on to the audio server.
            if (!first && !playing) return
            // On a hardware path LDAC changes only with the stream asleep: awake with no music, as with the system's
            // sounds right after a connection, the lock waits. Its sleep is a notice (playing state), so a look.
            if (!playing && path?.hardware != false && a.isA2dpPlaying(d)) return
            val g = gen
            if (playing && path != null && dumpable()) {
                Thread {
                    val m = music(path.hardware, c.hz)
                    main.post { if (g == gen && watching) decide(d.address, r, mask, path, m, first) }
                }.start()
            } else {
                decide(d.address, r, mask, path, null, first)
            }
        } catch (e: Exception) { // As with Bluetooth going off meanwhile: the next notice brings a look again.
            Log.w(TAG, "Auto lock", e)
        }
    }

    private fun decide(address: String, r: Reported?, mask: Int, path: Path?, m: Music?, first: Boolean) {
        if (!AutoMode.on(this) || Last.isLocking) return
        // What the screen's Sample rate follows: the music's rate, or through a hardware path's mixer that mixer's.
        val heard = m?.let { if (path?.hardware == true) it.mixerHz ?: it.hz else it.hz }
        val to = heard?.let { matchRate(it, mask) }
        if (to != null && to != Rate.target(this, path)) {
            Rate.set(this, to)
            Last.changed(this) // An open screen's Sample rate slides there.
        }
        // LDAC stands at the music's rate, as after a lock that held: one there may go again later. Not one that failed
        // at another rate.
        val rates = tried.getOrPut(address) { HashSet() }
        if (to != null && r?.ldac == true && r.hz == to) rates.remove(to)
        looked += address
        val hz = autoLock(first, r, Rate.target(this, path), Quality.target(this), path?.hardware == true, to, rates)
            ?: return
        rates += hz
        pending = address to hz
        Last.locking()
        Last.changed(this)
        try {
            startForegroundService(Intent(this, LockService::class.java).putExtra(EXTRA_AUTO, true))
        } catch (e: Exception) { // Android may refuse a service started from the background.
            Log.w(TAG, "Auto lock", e)
            Last.save(this, false, getString(R.string.auto_refused))
        }
    }
}
