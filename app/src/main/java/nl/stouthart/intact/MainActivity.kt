package nl.stouthart.intact

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_PRIVILEGED
import android.Manifest.permission.POST_NOTIFICATIONS
import android.animation.LayoutTransition
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothProfile.A2DP
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableString
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import nl.stouthart.soplay.deviceName
import nl.stouthart.soplay.mediaVolume
import nl.stouthart.soplay.usbOutput

private const val LOW_BATTERY = 15 // % and below in the warning color, as Android warns about its own battery.
// Android's broadcasts of a stream's new volume and of its mute or unmute, sent apart, and the stream they name: not
// in the SDK, sent by the system alone.
private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
private const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
private const val MEDIA_QUIET_MS = 300L // Playback notices come several to a change: one read, this long after the last.
private const val ROUTE_QUIET_MS = 500L // A USB DAC plugged in or out: Android moves the music a moment later.

private const val SETTINGS_OPEN = "settings_open" // In the screen's saved state: Settings shows, in the main page
private const val LOCK_OPEN = "lock_open" // And the Lock card is open, which it is unless closed
private const val RELAY_OPEN = "relay_open" // And the Audio relay card
private const val ADVISED_DEVICE = "advised_device" // And the advice: the headphones it is for, and its rate
private const val ADVISED_RATE = "advised_rate"

private const val NOTIFY_ASKED = 1 // The request code of the question whether Intact may notify; 0 is Nearby devices'
private const val NEARBY_ASKED = 2 // Nearby devices asked again, by Allow access: refused for good, Android's page

@SuppressLint("MissingPermission") // Only called from show(), after its BLUETOOTH_CONNECT check.
private fun BluetoothDevice.kind() = when (bluetoothClass?.deviceClass) {
    BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> R.string.headset
    BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> R.string.headphones
    BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO -> R.string.speaker
    BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO -> R.string.hifi
    BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> R.string.car
    else -> R.string.audio
}

/**
 * The one screen: the device card (the headphones and their current codec, or the USB DAC the music plays to), Lock
 * and Audio relay; Settings from the head's gear in their place. Under a head of frosted glass, as SoPlay's and
 * Tweakerz's.
 */
class MainActivity : Activity(), BluetoothProfile.ServiceListener {
    private val adapter: BluetoothAdapter get() = getSystemService(BluetoothManager::class.java).adapter
    private val cdm: CompanionDeviceManager get() = getSystemService(CompanionDeviceManager::class.java)
    private val audio: AudioManager get() = getSystemService(AudioManager::class.java)
    private val refresh = Runnable { show() }
    private lateinit var name: TextView
    private lateinit var meta: TextView
    private lateinit var panel: View
    private lateinit var codecLabel: View
    private lateinit var codec: TextView
    private lateinit var hiRes: TextView
    private lateinit var play: ImageView
    private lateinit var previous: View
    private lateinit var next: View
    private lateinit var spec: TextView
    private lateinit var note: TextView
    private lateinit var state: TextView
    private lateinit var pair: TextView
    private lateinit var allow: TextView
    private lateinit var summary: TextView
    private lateinit var auto: Choices
    private lateinit var rateLabel: TextView
    private lateinit var rate: Choices
    private lateinit var rates: Array<TextView>
    private lateinit var qualities: Array<TextView>
    private lateinit var quality: Choices
    private lateinit var lock: TextView
    private lateinit var last: TextView
    private lateinit var relay: View
    private lateinit var detourSummary: TextView
    private var a2dp: BluetoothA2dp? = null
    private var pending = false // A proxy request is out; Android answers once Bluetooth is on.
    private var started = false // Between onStart and onStop: a proxy that answers later is closed, not used.
    private var gen = 0 // Invalidates dump reads when the screen or Bluetooth state changes.
    private var reading = false // An encoder read is out, one at a time; a show() meanwhile asks for another.
    private var reread = false
    private var config: BluetoothCodecConfig? = null // The reported config the next encoder read is shown with.
    private var readFor: String? = null // The headphones it's for, whose read is kept for while music plays.
    private var directReading = false // A read of the direct output is out, one at a time.
    private var nextDirectRead: (() -> Unit)? = null // The one that waits behind it: the newest alone.
    private var displayedDirectCodecHz: Int? = null // The LDAC rate the direct line on screen was told against.
    private var noteText: CharSequence = "" // That line without the volume, which follows it (noteLine).
    private var volume: Int? = null // The headphones' media volume in percent, as last read; null where unknown.
    private var volumeReading = false // A read of it is out, one at a time; a change meanwhile asks for another.
    private var volumeAgain = false
    private var ldacRates = 0 // The rates the headphones take for LDAC, as the codec's bits; read with the codec.
    private var ldacDepths = 0 // The bit depths offered for LDAC, as the codec's bits; read with them.
    private var touched = 0 // Counts the times a Sample rate was chosen by hand: see follow().
    private var headphones: String? = null // The active headphones' address, once this screen has looked; else null.
    private var usb = false // The device card shows a USB DAC, which the music plays to (showUsb), not headphones.
    private var usbShown: Int? = null // That DAC's id; null while the card shows none.
    private lateinit var lockFold: (Boolean) -> Unit // The Lock card opened or closed, as by a tap on its title.
    private var lockAside = false // The Lock card was closed for a USB DAC (usbCard): it opens again for headphones.
    // The rate the music that plays asked for, and the headphones it was read for: where Sample rate stands at it,
    // for those headphones, its label says so (showRateLabel). None once a rate is chosen by hand: see follow().
    private var advice: Pair<String, Int>? = null

    // Live while visible: Bluetooth on/off, headphones (dis)connecting, the active headset changing, the codec changing;
    // a battery change only redraws the device line, with no look at the codec.
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> connect()
                ACTION_CODEC_CONFIG_CHANGED -> {
                    stale()
                    main.removeCallbacks(look)
                    main.postDelayed(look, CODEC_QUIET_MS)
                }
                ACTION_BATTERY_LEVEL_CHANGED -> if (
                    meta.shown && !usb && checkSelfPermission(BLUETOOTH_CONNECT) == PERMISSION_GRANTED
                ) {
                    a2dp?.let { activeHeadphones(it) }?.let { line(it) }
                }
                else -> {
                    show()
                    readVolume() // Other headphones may keep another volume
                }
            }
        }
    }

    // The media volume changed or was muted or unmuted, by the keys, the headphones or an app: its percent read again.
    private val volumeChanged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1) == AudioManager.STREAM_MUSIC) readVolume()
        }
    }
    private val main = Handler(Looper.getMainLooper())

    // The codec changed by itself, as HIGH falling back to MID: one look once the notices stopped. Not during a lock,
    // whose own steps send them; its result shows when it's in.
    private val look = Runnable { if (started && !Last.isLocking) show(again = true) }

    // Any app's playback starting, pausing or stopping, while visible: the play button follows, once it settled.
    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            stale()
            main.removeCallbacks(media)
            main.postDelayed(media, MEDIA_QUIET_MS)
            main.removeCallbacks(fresh)
            main.postDelayed(fresh, FRESH_MS)
        }
    }
    private val media = Runnable { if (started) session() }

    // A USB DAC plugged in or out: the device card follows, once Android moved the music. Android also tells of every
    // device as this registers, and of the headphones gone and back at a codec change: only a DAC that came, went or is
    // another counts, and not during a lock, whose end shows the card anew. Audio relay's line follows any device: it
    // waits for headphones or a DAC.
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = moved()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = moved()
        private fun moved() {
            main.removeCallbacks(rerouted)
            main.postDelayed(rerouted, ROUTE_QUIET_MS)
        }
    }
    private val rerouted = Runnable {
        if (started) detourSetting()
        if (started && !Last.isLocking) {
            val dac = audio.usbOutput()
            if (dac?.id != usbShown) show(dac = dac)
        }
    }

    // Playback started, stopped or changed: a look again. With nothing playing it reads the encoder, as a dump then
    // can't make the audio skip; with music it asks only at what rate that plays, past the mixer or through it. Later
    // than the button: music takes a moment to go quiet.
    private val fresh = Runnable {
        if (!started || Last.isLocking) return@Runnable
        val dac = audio.usbOutput()
        if (dac?.id != usbShown) show(dac = dac)
        else if (!audio.isMusicActive || dumpable() && (dac != null || Phone.path(this) != null)) {
            show(again = true, dac = dac)
        }
    }
    private var playing: Boolean? = null // What the play button shows: playing, waiting, or no app (no button).
    private var ldac = false // The codec is LDAC: its Hi-Res badge shows, where it fits (skips).
    private var sessionReading = false // One read of the music app's state at a time; one more if asked meanwhile.
    private var sessionAgain = false
    private var tapped = 0L // The uptime of the last Play/Pause tap here; for FRESH_MS on, see heeds().
    private val settled = Runnable { if (started) session() } // The read that has the last word after a tap.
    private var routed: Int? = null // The app the relay plays for, as this screen last knew; null for none.

    private var settingsOpen = false
    private val back = OnBackInvokedCallback { settings(false) } // On Settings: back to the main page

    // The relay changed: its card follows, and once a route started or ended, what plays is read again after it
    // settled (see fresh), as moving the music app's sound changes no playback of its own.
    private val detourTold: () -> Unit = {
        main.post {
            if (started) {
                detourSetting()
                if (Detour.app != routed) {
                    routed = Detour.app
                    stale()
                    main.removeCallbacks(fresh)
                    main.postDelayed(fresh, FRESH_MS)
                }
            }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        uprightOnPhone()
        setContentView(R.layout.activity_main)
        val head = findViewById<Glass>(R.id.head)
        val behind = findViewById<Behind>(R.id.behind)
        head.behind = behind // The head is glass over the cards
        // TalkBack reads the head first, though it comes after the cards it's drawn over: not a whole page before it.
        // Both are marked, as a link between views TalkBack doesn't see is dropped.
        head.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        behind.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        head.accessibilityTraversalBefore = R.id.behind
        findViewById<View>(R.id.mark_icon).rounded(7)
        findViewById<View>(R.id.gear).setOnClickListener { settings(true) }
        for (id in listOf(R.id.close, R.id.above, R.id.mark)) {
            findViewById<View>(id).setOnClickListener { settings(false) }
        }
        trail()
        advice = b?.getString(ADVISED_DEVICE)?.let { it to b.getInt(ADVISED_RATE) }
        name = findViewById(R.id.name)
        meta = findViewById(R.id.meta)
        panel = findViewById(R.id.panel)
        codecLabel = findViewById(R.id.codec_label)
        codec = findViewById(R.id.codec)
        hiRes = findViewById(R.id.hi_res)
        play = findViewById(R.id.play)
        play.setOnClickListener {
            val p = playing ?: return@setOnClickListener
            audio.press(if (p) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
            // At once; a read once the music app followed confirms it, also when no app took the key: nothing then sends
            // a playback notice.
            playButton(!p)
            tapped = SystemClock.uptimeMillis()
            main.removeCallbacks(settled)
            main.postDelayed(settled, FRESH_MS)
        }
        previous = findViewById(R.id.previous)
        next = findViewById(R.id.next)
        previous.setOnClickListener { skip(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }
        next.setOnClickListener { skip(KeyEvent.KEYCODE_MEDIA_NEXT) }
        // The row's room is known once it is laid out; a change of it is shown in the next frame.
        (play.parent as View).addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.post(::skips) }
        spec = findViewById(R.id.spec)
        note = findViewById(R.id.note)
        state = findViewById(R.id.state)
        pair = findViewById(R.id.pair)
        allow = findViewById(R.id.allow)
        allow.setOnClickListener { requestPermissions(arrayOf(BLUETOOTH_CONNECT), NEARBY_ASKED) }
        summary = findViewById(R.id.summary)
        auto = findViewById(R.id.auto)
        rateLabel = findViewById(R.id.rate_label)
        rate = findViewById(R.id.rate)
        rates = Array(rate.childCount) { rate.getChildAt(it) as TextView }
        quality = findViewById(R.id.quality)
        qualities = arrayOf(findViewById(R.id.quality_high), findViewById(R.id.quality_mid))
        lock = findViewById(R.id.lock)
        last = findViewById(R.id.last)
        findViewById<TextView>(R.id.copyright).text = getString(R.string.copyright, BuildConfig.VERSION_NAME)
        relay = findViewById(R.id.relay)
        detourSummary = findViewById(R.id.detour_summary)
        detour()
        pair.setOnClickListener { pair() }
        lock.setOnClickListener {
            enable(lock, false)
            lock.setText(R.string.locking)
            Last.locking()
            startForegroundService(Intent(this, LockService::class.java))
        }
        // Off or On, saved at once. On, Android tells the app when paired headphones connect, and locks follow by
        // themselves (AutoService); Sample rate then follows the music alone, and takes no taps (showLast).
        val autos = Array(auto.childCount) { auto.getChildAt(it) as TextView }
        for ((i, v) in autos.withIndex()) v.setOnClickListener {
            if (i == auto.chosen) return@setOnClickListener
            AutoMode.set(this, i == 1)
            showLast()
        }
        // Saved at once; the next lock aims at it. Never a lock by itself. It follows the music that plays (follow),
        // and stays where it is put until music is read again.
        for ((i, v) in rates.withIndex()) {
            v.text = khz(Rate.HZ[i])
            v.setOnClickListener {
                touched++
                advice = null
                Rate.set(this, Rate.HZ[i])
                showLast()
            }
        }
        fit(rate)
        for ((i, v) in qualities.withIndex()) v.setOnClickListener { // The same: saved, never a lock.
            Quality.set(this, Quality.ALL[i])
            showLast()
        }
        fit(quality)
        if (checkSelfPermission(BLUETOOTH_CONNECT) != PERMISSION_GRANTED) requestPermissions(arrayOf(BLUETOOTH_CONNECT), 0)
        appearance()
        lockFold = fold(b?.getBoolean(LOCK_OPEN, true) != false, R.id.lock_header, R.id.lock_body, R.id.lock_chevron)
        fold(b?.getBoolean(RELAY_OPEN) == true, R.id.relay_header, R.id.relay_body, R.id.relay_chevron)
        if (b?.getBoolean(SETTINGS_OPEN) == true) settings(true) // As it was, where Android rebuilds the screen
    }

    /** Settings in the main page's place, or back; the head says which ([trail]). Back closes it. */
    private fun settings(open: Boolean) {
        if (open == settingsOpen) return
        settingsOpen = open
        findViewById<View>(R.id.page_settings).shown = open
        findViewById<View>(R.id.page_main).shown = !open
        trail()
        if (open) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        } else {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        }
    }

    /**
     * The head: the app's name in green, and the gear; on Settings its name, after the app's name in green and its ›
     * where they fit whole (Trail), and the ✕, and a tap on the app's name or its icon goes back.
     */
    private fun trail() {
        val toMain = if (settingsOpen) getString(R.string.back_to, getString(R.string.app_name)) else null
        findViewById<TextView>(R.id.heading).apply {
            setText(if (settingsOpen) R.string.settings else R.string.app_name)
            setTextColor(getColor(if (settingsOpen) R.color.text else R.color.success))
        }
        findViewById<View>(R.id.sep).shown = settingsOpen
        findViewById<View>(R.id.above).apply {
            shown = settingsOpen
            isClickable = settingsOpen
            // It goes where the icon goes, which TalkBack names so already: once is enough.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        findViewById<View>(R.id.mark).apply {
            if (settingsOpen) setBackgroundResource(R.drawable.flat) else background = null
            isClickable = settingsOpen
            contentDescription = toMain
            importantForAccessibility =
                if (settingsOpen) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        findViewById<View>(R.id.gear).shown = !settingsOpen
        findViewById<View>(R.id.close).shown = settingsOpen
    }

    /**
     * The Lock and Audio relay cards open and close with a tap on their title row, the whole card while closed. As
     * [saved] has it: Lock open at each start, Audio relay closed; where Android rebuilds the screen, as for a new
     * Appearance, each as it was left. What this returns opens or closes the card as a tap does, without scrolling to
     * it.
     */
    private fun fold(saved: Boolean, headerId: Int, bodyId: Int, chevronId: Int): (Boolean) -> Unit {
        val header: View = findViewById(headerId)
        val body: View = findViewById(bodyId)
        val chevron: View = findViewById(chevronId)
        fun open(o: Boolean) {
            body.shown = o
            header.stateDescription = getString(if (o) R.string.expanded else R.string.collapsed)
        }
        open(saved)
        chevron.rotation = if (body.shown) 180f else 0f
        val card = body.parent as ViewGroup
        card.layoutTransition.apply {
            setDuration(MOVE_MS)
            // The card grows while its rows fade in, and shrinks while they fade out: not one after the other.
            setStartDelay(LayoutTransition.APPEARING, 0)
            setStartDelay(LayoutTransition.CHANGE_DISAPPEARING, 0)
        }
        var scroll: LayoutTransition.TransitionListener? = null // An open still to scroll into view.
        fun turn(o: Boolean) {
            scroll?.let { card.layoutTransition.removeTransitionListener(it) }
            scroll = null
            open(o)
            chevron.animate().rotation(if (o) 180f else 0f).duration = MOVE_MS
        }
        header.setOnClickListener {
            val o = !body.shown
            turn(o)
            if (o) scroll = into(card) { scroll === it }.also { card.layoutTransition.addTransitionListener(it) }
        }
        return ::turn
    }

    /**
     * Scrolls all of [card] into view, with the margin below it and clear of the head, once it has grown: Audio relay
     * is the last on the screen, so it opens below the fold, and Lock may on a small screen. Not before: while the
     * card and the screen grow, animated, a scroll stops at their height so far. [current]: the open is still the
     * latest.
     */
    private fun into(card: ViewGroup, current: (LayoutTransition.TransitionListener) -> Boolean) =
        object : LayoutTransition.TransitionListener {
            private var done = false

            override fun startTransition(t: LayoutTransition, c: ViewGroup?, v: View?, type: Int) = Unit

            override fun endTransition(t: LayoutTransition, c: ViewGroup?, v: View?, type: Int) {
                if (done || type != LayoutTransition.CHANGE_APPEARING || t.isChangingLayout) return
                done = true
                card.post { t.removeTransitionListener(this) } // Not while it calls its listeners.
                if (!current(this)) return
                val gap = (16 * resources.displayMetrics.density).toInt()
                val head = resources.getDimensionPixelSize(R.dimen.under_head)
                card.requestRectangleOnScreen(Rect(0, -head, card.width, card.height + gap), false)
            }
        }

    /** Direct output, Off or On, from now on: Audio relay's service starts or ends with it. */
    private fun detour() {
        val row: Choices = findViewById(R.id.detour)
        row.choose(if (Detour.wanted(this)) 1 else 0)
        for (i in 0 until row.childCount) row.getChildAt(i).setOnClickListener {
            if (i == row.chosen) return@setOnClickListener
            row.choose(i, slide = true)
            Detour.want(this, i == 1)
            val service = Intent(this, DetourService::class.java)
            if (i == 1) {
                // Its notification, which Android shows only where Intact may notify: asked as Direct output is
                // turned on.
                if (checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(POST_NOTIFICATIONS), NOTIFY_ASKED)
                }
                startForegroundService(service)
            } else stopService(service)
            detourSetting()
        }
    }

    /**
     * The Audio relay card, once the relay has run on this device or while it is on; under its title, Off or how it
     * stands: in green only while it relays an app, in gray while it waits for one, and in the warning color where it
     * can't work, or relays an app whose output it can't confirm is direct. The times the output ran out of sound
     * follow in the warning color, as SoPlay's.
     */
    private fun detourSetting() {
        val on = Detour.wanted(this)
        relay.shown = on || Detour.seen(this)
        // On, with the service yet to start: looking for the relay, as it will.
        val s = when {
            !on -> Detour.State.OFF
            Detour.state == Detour.State.OFF -> Detour.State.CONNECTING
            else -> Detour.state
        }
        val status = Detour.says(this, s)
        val says = status + Detour.dryText(this, s) // The count read once: the warning color starts where it does
        if (detourSummary.text.toString() != says) {
            detourSummary.text = if (says.length == status.length) says else SpannableString(says).apply {
                setSpan(ForegroundColorSpan(getColor(R.color.warning)), status.length, length, 0)
            }
        }
        val color = when (s) {
            Detour.State.OFF, Detour.State.CONNECTING -> R.color.text2
            Detour.State.READY -> if (Detour.app != null) R.color.success else R.color.text2
            else -> R.color.warning
        }
        detourSummary.setTextColor(getColor(color))
    }

    /** System, Light, Dark: Android recreates the screen in the new mode. */
    private fun appearance() {
        val row: Choices = findViewById(R.id.appearance)
        val choices = Array(row.childCount) { row.getChildAt(it) as TextView }
        row.choose(Appearance.get(this))
        for ((i, v) in choices.withIndex()) v.setOnClickListener {
            if (i == row.chosen) return@setOnClickListener
            // The pill slides first: a new mode has Android rebuild the screen, which would cut the slide short.
            row.choose(i, slide = true) { Appearance.set(this, i) }
        }
        fit(row)
    }

    /** A row's labels at one size: the largest, from 14 sp down to 11, at which the longest fits its share of the row,
     * as a large font size would cut them short (past 11 sp, an ellipsis does). */
    private fun fit(row: Choices) {
        val choices = Array(row.childCount) { row.getChildAt(it) as TextView }
        choices[0].addOnLayoutChangeListener { v, l, _, r, _, ol, _, or, _ ->
            if (r - l == or - ol) return@addOnLayoutChangeListener // Only on a new width.
            val t = v as TextView
            val room = t.width - t.paddingLeft - t.paddingRight
            val paint = Paint(t.paint)
            var sp = 14f
            while (sp > 11f) {
                paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
                if (choices.all { paint.measureText(it.text.toString()) <= room }) break
                sp -= 0.5f
            }
            t.post { for (c in choices) c.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp) } // Not inside the layout pass.
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean(SETTINGS_OPEN, settingsOpen)
        out.putBoolean(LOCK_OPEN, findViewById<View>(R.id.lock_body).shown || lockAside)
        out.putBoolean(RELAY_OPEN, findViewById<View>(R.id.relay_body).shown)
        advice?.let { (device, hz) ->
            out.putString(ADVISED_DEVICE, device)
            out.putInt(ADVISED_RATE, hz)
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        Last.listeners += refresh
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(ACTION_ACTIVE_DEVICE_CHANGED)
            addAction(ACTION_CODEC_CONFIG_CHANGED)
            addAction(ACTION_BATTERY_LEVEL_CHANGED)
        }
        // Only a sender holding BLUETOOTH_PRIVILEGED (the Bluetooth stack) can trigger a refresh.
        registerReceiver(receiver, filter, BLUETOOTH_PRIVILEGED, null, RECEIVER_EXPORTED)
        val volumes = IntentFilter(VOLUME_CHANGED_ACTION).apply { addAction(STREAM_MUTE_CHANGED_ACTION) }
        registerReceiver(volumeChanged, volumes, RECEIVER_NOT_EXPORTED) // Android's own
        readVolume()
        audio.registerAudioPlaybackCallback(playback, main)
        audio.registerAudioDeviceCallback(devices, main)
        Detour.listeners += detourTold
        routed = Detour.app
        Detour.open(this) // Where it was swiped away: open again, so Audio relay runs again
        // Direct output on, and its service not running, as after an update or a swipe: started from here, as Android
        // allows.
        if (Detour.wanted(this) && Detour.state == Detour.State.OFF) {
            startForegroundService(Intent(this, DetourService::class.java))
        }
        detourSetting()
        showLast() // The Lock section needs no Bluetooth.
        connect()
        session()
    }

    override fun onStop() {
        started = false
        headphones = null
        gen++
        nextDirectRead = null
        unregisterReceiver(receiver)
        unregisterReceiver(volumeChanged)
        audio.unregisterAudioPlaybackCallback(playback)
        audio.unregisterAudioDeviceCallback(devices)
        Detour.listeners -= detourTold
        main.removeCallbacks(look)
        main.removeCallbacks(media)
        main.removeCallbacks(fresh)
        main.removeCallbacks(settled)
        main.removeCallbacks(refresh)
        main.removeCallbacks(rerouted)
        tapped = 0L // Back on screen, the first read shows what is.
        Last.listeners -= refresh
        Last.notice = null
        a2dp?.let { adapter.closeProfileProxy(A2DP, it) }
        a2dp = null
        pending = false
        super.onStop()
    }

    // Nearby devices: the screen anew. Allowed to notify: Audio relay's notification shows now, as its service posts it
    // anew.
    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        val given = results.firstOrNull() == PERMISSION_GRANTED
        // Refused for good, and Android no longer asks: its own page for the app has the switch, as in SoPlay.
        if (
            code == NEARBY_ASKED && results.isNotEmpty() && !given && !shouldShowRequestPermissionRationale(BLUETOOTH_CONNECT)
        ) {
            val page = Uri.fromParts("package", packageName, null)
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, page))
        }
        if (code != NOTIFY_ASKED) return show()
        if (given && Detour.wanted(this)) {
            startForegroundService(Intent(this, DetourService::class.java))
        }
    }

    /** Gets the A2DP proxy while Bluetooth is on; while it's off, says so instead. */
    private fun connect() {
        if (!adapter.isEnabled) { // Also while turning on or off.
            a2dp?.let { adapter.closeProfileProxy(A2DP, it) }
            a2dp = null
            pending = false
            val dac = audio.usbOutput()
            return if (dac != null) show(dac = dac) else empty(R.string.bluetooth_off)
        }
        if (a2dp != null) return show()
        if (!pending) pending = adapter.getProfileProxy(this, this, A2DP)
    }

    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
        pending = false
        if (!started) return adapter.closeProfileProxy(A2DP, proxy) // Asked before onStop, answered after it.
        // A second answer, to a request from before a quick stop and start: the one held stays, this one closes, in
        // either order, so none is left open.
        if (a2dp != null && a2dp !== proxy) return adapter.closeProfileProxy(A2DP, proxy)
        a2dp = proxy as BluetoothA2dp
        show()
    }

    override fun onServiceDisconnected(profile: Int) {
        a2dp = null
        headphones = null
        gen++
        nextDirectRead = null
        showRateLabel()
    }


    private fun enable(v: View, on: Boolean) {
        v.isEnabled = on
        v.alpha = if (on) 1f else 0.5f
    }

    private fun state(icon: Int, color: Int, text: CharSequence) {
        val c = getColor(color)
        state.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        state.compoundDrawableTintList = ColorStateList.valueOf(c)
        state.setTextColor(c)
        state.text = text
        state.shown = true
    }

    /** What a lock sends: the rate, the depth as the headphones' codecs were last read, and the quality's bitrate. */
    private fun summarize(p: Path?, hz: Int, q: Long) {
        if (usb) return // A USB DAC plays: the line says there are no headphones (usbCard)
        val s = if (p?.hardware == true) R.string.lock_summary_direct else R.string.lock_summary_hop
        summary.text = getString(s, khz(hz), lockDepth(ldacDepths), getString(R.string.kbps, Quality.kbps(q, hz)))
    }

    private fun showLast() {
        val on = AutoMode.on(this)
        auto.choose(if (on) 1 else 0, slide = true) // A slide only where the choice is a new one
        // With Auto lock on, Sample rate shows where the music put it, dimmed: no tap moves it.
        rateLabel.alpha = if (on) 0.5f else 1f
        rate.alpha = rateLabel.alpha
        for (v in rates) v.isEnabled = !on
        val p = Phone.path(this)
        val hz = Rate.target(this, p) // Until one is chosen, the phone's own, known after the first lock.
        rate.choose(Rate.HZ.indexOf(hz).coerceAtLeast(0), slide = true) // A slide only where the choice is a new one
        showRateLabel()
        val q = Quality.target(this)
        for ((i, v) in qualities.withIndex()) v.text = getString(R.string.kbps, Quality.kbps(Quality.ALL[i], hz))
        quality.choose(Quality.ALL.indexOf(q), slide = true) // A slide only where the choice is a new one
        summarize(p, hz, q)
        // A notice, as Pause playback first, is a lock refused, and a failed lock a problem too: in the warning color.
        // A lock that worked, in gray: the state line above already says Locked, in green.
        Last.notice?.let {
            last.text = it
            last.setTextColor(getColor(R.color.warning))
            last.shown = true
            return
        }
        val at = Last.at(this)
        last.shown = at > 0
        if (at == 0L) return
        val time = clock(at)
        val took = Last.took(this)
        last.setTextColor(getColor(if (Last.ok(this)) R.color.text2 else R.color.warning))
        last.text = if (Last.ok(this)) {
            val s = if (took < 1000) "$took ms" else "%.1f s".format(Locale.ROOT, took / 1000.0) // A point, as in a rate
            getString(R.string.last_lock, time, s)
        } else {
            val why = Last.text(this)
            if (why.isNullOrEmpty()) getString(R.string.last_failed_bare, time)
            else getString(R.string.last_failed, time, why)
        }
    }

    /**
     * Sample rate's label, named as what it is: the app's advice where the music put it there, for the headphones in
     * use, else the rate chosen. The text alone: the pills aren't drawn again.
     */
    private fun showRateLabel() {
        val a = advice
        val recommended = a != null && a.first == headphones && a.second == Rate.HZ.getOrNull(rate.chosen)
        val title = getText(if (recommended) R.string.sample_rate_recommended else R.string.sample_rate)
        if (rateLabel.text != title) rateLabel.text = title
    }

    /**
     * The device line: the headphones' kind in blue, then their battery as they report it, in the warning color when
     * low.
     */
    private fun line(d: BluetoothDevice) = line(getString(d.kind()), d.battery())

    /** A device's line: its [kind] in blue, then its battery [level] where it tells one. */
    private fun line(kind: String, level: Int?) {
        val battery = level?.let { getString(R.string.battery, it) }
        meta.text = SpannableString(listOfNotNull(kind, battery).joinToString(" · ")).apply {
            setSpan(ForegroundColorSpan(getColor(R.color.accent_text)), 0, kind.length, 0)
            if (battery != null && level <= LOW_BATTERY) {
                val at = kind.length + 3
                setSpan(ForegroundColorSpan(getColor(R.color.warning)), at, at + battery.length, 0)
            }
        }
        meta.shown = true
    }

    /**
     * Under the format: a rate or two beside LDAC's own, which the panel has right above, and a color that says
     * what they mean together: green for no resample, the warning color for one that Sample rate avoids, gray for
     * one nothing changes. TalkBack, which has no color, is told the same in words (the line's state).
     * While audio plays, the line goes by what was read ([music]). On a direct output, past the mixer: its rate, in
     * green at LDAC's own and in the warning color at another. Through a mixer that runs at LDAC's rate (software,
     * Samsung): the audio's rate, the same way. In both, music above LDAC's rates is gray with LDAC at the rate
     * Sample rate follows it to ([atTopRate]). Through a mixer of its own rate (hardware): the audio's rate and, where
     * it differs, the mixer's, which resamples it whatever is set, in gray; LDAC at another rate than the mixer's adds
     * a resample, in the warning color. With nothing known of what plays ([music] null), on RedMagic and the Legion
     * Tab, whose mixers were measured at 48 kHz ([path] keeps no other measured rate): the mixer's rate, in the warning
     * color while LDAC is at another, and no guess at the audio's. Sample rate follows ([follow]).
     */
    private fun note(c: BluetoothCodecConfig, path: Path?, music: Music? = null) {
        displayedDirectCodecHz = null
        if (!c.isLdac || c.hz <= 0) {
            note.shown = false
            return
        }
        if (music == null) {
            val knownMixer = path?.hardware == true && path.hz == 48000
            note.shown = knownMixer
            if (knownMixer) {
                val mismatch = c.hz != path.hz
                noteLine(getString(R.string.mixer_at, khz(path.hz)))
                note.setTextColor(getColor(if (mismatch) R.color.warning else R.color.text2))
                note.stateDescription = if (mismatch) getString(R.string.resample_if_mixed) else null
            }
            return
        }

        displayedDirectCodecHz = c.hz
        val hz = music.hz
        val mixer = music.mixerHz
        val fixedMixer = path?.hardware == true && mixer != null
        val top = !fixedMixer && atTopRate(hz, c.hz, ldacRates) // Resampled, and nothing to set
        val unavoidable = top || fixedMixer && hz != mixer
        val avoidable = !top && c.hz != (if (fixedMixer) mixer else hz)
        noteLine(rateLine(music, fixedMixer))
        note.setTextColor(getColor(when {
            avoidable -> R.color.warning
            unavoidable -> R.color.text2
            else -> R.color.success
        }))
        note.stateDescription = getString(when {
            avoidable && unavoidable -> R.string.resample_both
            avoidable -> R.string.resample_ldac
            top -> R.string.resample_top
            unavoidable -> R.string.resample_mixer
            else -> R.string.resample_none
        })
        note.shown = true
    }

    /**
     * What [music] plays at: past the mixer, or through it, which names its own rate where it is [fixed] (a hardware
     * path's) and differs.
     */
    private fun rateLine(music: Music, fixed: Boolean): String {
        val mixer = music.mixerHz
        return when {
            mixer == null -> getString(R.string.direct_at, khz(music.hz))
            fixed && music.hz != mixer -> getString(R.string.audio_mixer, khz(music.hz), khz(mixer))
            else -> getString(R.string.audio_at, khz(music.hz))
        }
    }

    /**
     * The line under the format: [text], in its color, and after it the headphones' media volume in gray, as last
     * read ("Direct 44.1 kHz · Vol 24%"), where it is known; a USB DAC's, as Android has it, at once.
     */
    private fun noteLine(text: CharSequence) {
        noteText = text
        val percent = if (usb) mediaVolume(audio) else volume
        val v = percent?.let { getString(R.string.volume, it) } ?: return run { note.text = text }
        note.text = SpannableString("$text · $v").apply {
            setSpan(ForegroundColorSpan(getColor(R.color.text2)), length - v.length, length, 0)
        }
    }

    /** The media volume read again, one dump at a time; a change meanwhile gets one more read when it is back. */
    private fun readVolume() {
        if (usb) return run { if (note.shown) noteLine(noteText) } // Android's own, with no dump
        if (!dumpable()) return
        if (volumeReading) {
            volumeAgain = true
            return
        }
        volumeReading = true
        Thread {
            val read = a2dpVolume()
            runOnUiThread {
                volumeReading = false
                // Not by gen: a look at the codec, right after the screen opens, makes the codec's reads stale, not
                // the volume.
                if (started) {
                    volume = read
                    if (note.shown) noteLine(noteText)
                }
                if (volumeAgain && started) readVolume()
                volumeAgain = false
            }
        }.start()
    }

    /**
     * Sample rate follows the music that plays: it moves to [hz] by itself, as if that rate were tapped, where the
     * headphones take LDAC at that rate, so the next lock leaves no resample, or none that Sample rate could avoid.
     * [hz] is the music's rate, or through a mixer of its own rate that mixer's. Also while LDAC is at that rate
     * already: Sample rate may stand elsewhere from music before. Never a lock by itself. Not for a reading begun
     * before a rate was last chosen by hand ([since], of [touched]): the hand's choice stands until music is read
     * again. The rate it names is the one advised, and Sample rate's label says so, also where Sample rate stood there
     * already, until a rate is chosen by hand or music names none.
     */
    private fun follow(hz: Int, path: Path?, since: Int) {
        if (since != touched) return
        val device = headphones ?: return
        val to = matchRate(hz, ldacRates)
        advice = to?.let { device to it }
        if (to != null && to != Rate.target(this, path)) {
            Rate.set(this, to)
            showLast()
        } else {
            showRateLabel()
        }
    }

    /**
     * What plays, or the codec, changed: the note's line stays until it is read again, and a read still out, of what
     * played before, counts for nothing, so Sample rate never follows music that has ended.
     */
    private fun stale() {
        gen++
        nextDirectRead = null
    }

    /**
     * The headphones the card showed, let go of: a read still out counts for nothing, and no advice stands for them.
     */
    private fun forget() {
        gen++ // A read still out would show a codec under what shows now.
        nextDirectRead = null
        config = null // Nor may a second read queued behind it.
        displayedDirectCodecHz = null
        headphones = null
        advice = null
        showRateLabel()
    }

    /**
     * Bluetooth off, no headphones, or no permission: only the message in the device card; for the permission, Allow
     * access, which asks again.
     */
    private fun empty(message: Int) {
        forget()
        usbCard(false)
        name.setText(message)
        // Nothing to lock, as with Bluetooth off, in the warning color; a request (Allow Nearby devices) stays plain.
        name.setTextColor(getColor(if (message == R.string.no_bluetooth) R.color.text else R.color.warning))
        meta.shown = false
        panel.shown = false
        state.shown = false
        pair.shown = false
        allow.shown = message == R.string.no_bluetooth
        enable(lock, false)
    }

    /** [again]: a look after a codec change, which leaves the state and format as they are until the new ones are in. */
    private fun show(again: Boolean = false, dac: AudioDeviceInfo? = audio.usbOutput()) {
        // The Lock card first, which needs no Bluetooth: a lock's result shows also with the proxy gone, as when
        // Bluetooth went off during the lock.
        showLast()
        // A lock still running keeps its Locking… through a redraw; its result redraws the screen. One that never
        // reported stops counting after a while: the screen then redraws itself.
        val locking = Last.isLocking
        lock.setText(if (locking) R.string.locking else R.string.lock_now)
        main.removeCallbacks(refresh)
        if (locking) main.postDelayed(refresh, Last.lockLeft)
        dac?.let { return showUsb(it, again) } // Needs no Bluetooth
        // A USB DAC just gone, and no proxy: not its card meanwhile. Bluetooth off says so (connect); else the proxy's
        // answer fills the card.
        val a = a2dp ?: return run {
            if (usb) {
                empty(R.string.no_device)
                connect()
            }
        }
        usbCard(false)
        gen++
        main.removeCallbacks(look) // This reads all that a look still waiting would: a lock's own notices queue one.
        nextDirectRead = null
        config = null // Set again below for an encoder read; until then no read shows a codec from before.
        if (checkSelfPermission(BLUETOOTH_CONNECT) != PERMISSION_GRANTED) return empty(R.string.no_bluetooth)
        val d = activeHeadphones(a) ?: return empty(R.string.no_device)
        if (headphones != d.address) {
            headphones = d.address
            if (advice?.first != headphones) advice = null
            showRateLabel()
        }

        name.text = d.name ?: d.address
        name.setTextColor(getColor(R.color.text))
        line(d)
        allow.shown = false

        val paired = isPaired(d)
        pair.shown = !paired
        enable(pair, true)
        enable(lock, paired && !locking)
        // Only with a codec to show: none yet, as right after a connection, would leave the last read's, maybe
        // another pair's.
        val status = if (paired) a.codecStatus(d) else null
        val c = status?.codecConfig
        panel.shown = c != null
        // Not the last look's; its room stays while the encoder is read, so the cards below don't jump up and back.
        if (c == null) state.shown = false else if (!again) state.visibility = View.INVISIBLE
        if (c == null) {
            note.shown = false
            return
        }
        val caps = status.codecsSelectableCapabilities
        ldacRates = caps.firstOrNull { it.isLdac }?.sampleRate ?: 0
        if (caps.isNotEmpty() && advice?.let { matchRate(it.second, ldacRates) == null } == true) {
            advice = null
            showRateLabel()
        }
        codec.text = c.codecLabel
        ldac = c.isLdac
        skips()
        if (!again || !c.isLdac) spec.text = specText(c.hz, c.bits, c.mode) // On LDAC, encoder() sets it.
        val path = Phone.path(this)
        ldacDepths = ldacBits(status)
        summarize(path, Rate.target(this, path), Quality.target(this)) // Again: showLast ran before the codecs were read.
        // Past the mixer on a hardware path, through it on a software one: either way the music's rate can be read.
        val active = c.isLdac && dumpable() && audio.isMusicActive // Asked once: each ask goes on to the audio server.
        val direct = started && !locking && c.hz > 0 && path != null && active
        // Keep the last direct result while refreshing, but not against a different codec rate: its room alone, then,
        // until what plays is read, not the mixer's line for a moment.
        if (!direct) note(c, path)
        else if (!again || displayedDirectCodecHz != c.hz) note.visibility = View.INVISIBLE
        if (direct) {
            val g = gen
            val t = touched
            nextDirectRead = { readDirect(g, c, path, t) }
            readNextDirect()
        }
        if (!c.isLdac) return state(R.drawable.ic_warning, R.color.warning, getString(R.string.not_locked)) // Codec is in the panel.

        // The DSP's encoder isn't in the dump, so a hardware path goes straight to the reported config.
        if (path?.hardware == true) return encoder(null, c)
        // The reported config can't be trusted for quality; the encoder's state can (~40 ms, so off the main thread).
        config = c
        readFor = d.address
        if (!dumpable()) return encoder(null, c) // Not even tried without DUMP.
        // While music plays, a Bluetooth dump makes Samsung's audio skip: the encoder as last read stands while the
        // report is the same, else the report alone; it's read again once playback stops (see fresh).
        if (active) return encoder(LastRead.get(this, d.address, c.reported(ldacDepths)), c, cached = true)
        read()
    }

    /**
     * A USB DAC that the music plays to, in the headphones' place: its name, USB where a codec stands, Play, Previous
     * and Next, and the line of what plays to it with the volume. Nothing of Bluetooth's: no pairing, no lock state,
     * no Lock, its card closed meanwhile (usbCard). [again]: a look while music plays, which keeps the line until the
     * new one is read.
     */
    private fun showUsb(device: AudioDeviceInfo, again: Boolean) {
        val sameDevice = usbShown == device.id
        forget()
        main.removeCallbacks(look)
        usbCard(true)
        usbShown = device.id
        name.text = device.productName?.toString()?.let(::deviceName) ?: getString(R.string.usb_audio)
        name.setTextColor(getColor(R.color.text))
        line(getString(R.string.usb_dac), null)
        allow.shown = false
        panel.shown = true
        codec.setText(R.string.usb)
        ldac = false
        skips()
        state.shown = false
        pair.shown = false
        enable(lock, false)
        if (!started || !dumpable() || !audio.isMusicActive) return run { note.shown = false }
        if (!again || !sameDevice) note.shown = false
        val g = gen
        nextDirectRead = { readUsb(g) }
        readNextDirect()
    }

    /**
     * The device card as a USB DAC's ([on]) or the headphones': a USB DAC has no codec to name, nor its format; the
     * line then stands under the buttons' row, at the room the format's line has there. The Lock card, which is for
     * headphones, closes meanwhile where it was open, says No headphones connected, and has no chevron, as no tap opens
     * it; it opens again after where it was open. The headphones' volume, not followed meanwhile, is read again.
     */
    private fun usbCard(on: Boolean) {
        if (!on) usbShown = null
        if (usb == on) return
        usb = on
        if (on && findViewById<View>(R.id.lock_body).shown) {
            lockAside = true
            lockFold(false)
        } else if (!on && lockAside) {
            lockAside = false
            lockFold(true)
        }
        // Closed meanwhile, with no chevron, and no tap opens it; its line says why. After, what the next lock sets.
        findViewById<View>(R.id.lock_chevron).shown = !on
        // The activity's own: in the header's apply, findViewById would look among the header's views alone
        val open = findViewById<View>(R.id.lock_body).shown
        findViewById<View>(R.id.lock_header).apply {
            isClickable = !on
            // Nor does TalkBack call it collapsed, as if a tap opened it
            stateDescription = if (on) null else getString(if (open) R.string.expanded else R.string.collapsed)
        }
        if (on) summary.setText(R.string.no_device)
        else Phone.path(this).let { summarize(it, Rate.target(this, it), Quality.target(this)) }
        if (!on) readVolume()
        codecLabel.shown = !on
        spec.shown = !on
        (note.layoutParams as ViewGroup.MarginLayoutParams).topMargin =
            (resources.displayMetrics.density * if (on) 8 else 2).roundToInt()
        note.requestLayout()
    }

    /** What plays to the USB DAC, read as the headphones' music is: one dump at a time, shown unless outdated. */
    private fun readUsb(g: Int) {
        directReading = true
        Thread {
            val read = usbMusic()
            runOnUiThread {
                directReading = false
                if (started && g == gen) usbNote(read?.takeIf { audio.isMusicActive })
                readNextDirect()
            }
        }.start()
    }

    /**
     * The line under USB: the music's rate, in green past the mixer or through one at that rate, in gray where the
     * mixer resamples it, which no lock changes (Audio relay's Direct output takes a music app past it). Nothing
     * while nothing can be told.
     */
    private fun usbNote(music: Music?) {
        if (music == null) return run { note.shown = false }
        val resampled = music.mixerHz.let { it != null && it != music.hz }
        noteLine(rateLine(music, fixed = true))
        note.setTextColor(getColor(if (resampled) R.color.text2 else R.color.success))
        note.stateDescription = getString(if (resampled) R.string.resample_mixer else R.string.resample_none)
        note.shown = true
    }

    private fun readNextDirect() {
        if (directReading) return
        val next = nextDirectRead ?: return
        nextDirectRead = null
        next()
    }

    /** One AudioFlinger dump at a time; a newer refresh replaces any waiting request. */
    private fun readDirect(g: Int, c: BluetoothCodecConfig, path: Path?, t: Int) {
        if (Last.isLocking || !audio.isMusicActive) {
            note(c, path)
            return
        }
        directReading = true
        Thread {
            val hardware = path?.hardware == true
            val read = music(hardware, c.hz)
            runOnUiThread {
                directReading = false
                if (started && g == gen && !Last.isLocking) {
                    val music = read?.takeIf { audio.isMusicActive }
                    note(c, path, music)
                    // Through a hardware path's mixer, the rate that adds no resample is the mixer's, not the music's.
                    if (music != null) follow(if (hardware) music.mixerHz ?: music.hz else music.hz, path, t)
                }
                readNextDirect()
            }
        }.start()
    }

    /** One encoder read at a time; a show() meanwhile gets one more read when this one is back, for its state. */
    private fun read() {
        if (reading) {
            reread = true
            return
        }
        reading = true
        val g = gen
        val at = readFor
        val r = config.reported(ldacDepths)
        val lockAt = Last.at(this)
        Thread {
            val playing = audio.isMusicActive // Music that started since show(): no dump either.
            val e = if (playing) null else ldacEncoder()
            runOnUiThread {
                reading = false
                if (reread || playing) {
                    reread = false
                    // Not once the headphones or their codec are gone. Through show(), which knows about playback.
                    if (started && config != null) show(again = true)
                } else if (g == gen) {
                    // Kept only while nothing newer is: not after a lock meanwhile, which kept its own.
                    if (e != null && at != null && Last.at(this) == lockAt && !Last.isLocking) LastRead.save(this, at, r, e)
                    config?.let { encoder(e, it) }
                }
            }
        }.start()
    }

    /**
     * Whether a music app plays or waits, for the play button; none without one. With DUMP the app that gets the
     * keys, by its own state; without, only whether anything plays: a Play then might start an app nobody meant.
     */
    private fun session() {
        if (sessionReading) {
            sessionAgain = true
            return
        }
        sessionReading = true
        val at = SystemClock.uptimeMillis()
        Thread {
            // With DUMP, always the state the music app reports to Android: the output can keep counting as playing for
            // a long while after a pause, as on the Astra. The media session's dump is small and quick, and safe while
            // music plays: it's Bluetooth's encoder dump that makes the audio skip. Without DUMP, the output alone.
            val p = mediaPlaying() ?: audio.isMusicActive.takeIf { it }
            runOnUiThread {
                sessionReading = false
                if (sessionAgain) {
                    sessionAgain = false
                    if (started) session()
                } else if (started && heeds(at, p)) {
                    playButton(p)
                }
            }
        }.start()
    }

    /**
     * Whether a read begun at [at] that found [p] may show, after a Play/Pause tap here: not one begun before the tap,
     * nor one that still disagrees with it while the music app follows and the music goes quiet (without DUMP, the
     * output can count as playing for a while after a pause). Either would flip the button back. From FRESH_MS on, all.
     */
    private fun heeds(at: Long, p: Boolean?) = at >= tapped + FRESH_MS || at > tapped && p == playing

    private fun playButton(p: Boolean?) {
        playing = p
        play.shown = p != null
        skips()
        if (p == null) return
        play.setImageResource(if (p) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = getString(if (p) R.string.pause else R.string.play)
    }

    /** Previous or Next to the music app, as a headset's buttons send them; a read after has Play/Pause follow. */
    private fun skip(key: Int) {
        audio.press(key)
        main.removeCallbacks(settled)
        main.postDelayed(settled, FRESH_MS)
    }

    /**
     * The codec's row, by its room: Play first, then the codec, then its Hi-Res badge where it fits beside, then
     * Previous and Next beside Play where they fit too, as in SoPlay's mini player. The codec and the badge by their
     * text, the buttons by their fixed size. Before the row is laid out, the badge as LDAC has it.
     */
    private fun skips() {
        fun View.margins() = (layoutParams as ViewGroup.MarginLayoutParams).let { it.marginStart + it.marginEnd }
        fun View.fixed() = layoutParams.width + margins()
        fun TextView.whole() =
            ceil(paint.measureText(text, 0, text.length)).toInt() + paddingLeft + paddingRight + margins()
        val width = (play.parent as View).width
        var room = width - (if (play.shown) play.fixed() else 0) - codec.whole()
        val badge = ldac && (width == 0 || room >= hiRes.whole())
        if (hiRes.shown != badge) hiRes.shown = badge
        if (badge) room -= hiRes.whole()
        val show = play.shown && room >= previous.fixed() + next.fixed()
        if (previous.shown != show) {
            previous.shown = show
            next.shown = show
        }
    }

    /** [cached]: music plays, so [e] is the encoder as last read, shown with when; or none for this report. */
    private fun encoder(e: Encoder?, c: BluetoothCodecConfig, cached: Boolean = false) {
        val hz = Last.hz(this)
        val q = Last.quality(this)
        val hardware = Phone.path(this)?.hardware == true
        spec.text = if (e == null) specText(c.hz, c.bits, c.mode) else specText(e.hz, e.bits, e.mode, e.kbps)
        val warn = R.drawable.ic_warning
        fun asOf(s: String) = if (cached) getString(R.string.checked_state, s, clock(LastRead.at(this))) else s
        // The quality as its bitrate, Playback quality's name for it; the mode's name where the dump has no bitrate.
        fun pace(e: Encoder) = if (e.kbps > 0) getString(R.string.kbps, e.kbps) else e.quality
        when (verdict(e, c.reported(ldacDepths), hz, q, hardware, dumpable())) {
            Verdict.LOCKED -> state(R.drawable.ic_check, R.color.success, asOf(getString(R.string.locked_state, e?.let(::pace))))
            // RedMagic and the Legion Tab (LDAC in the audio chip): rate, bits and the reported quality, which the chip
            // doesn't confirm.
            Verdict.REPORTED -> state(R.drawable.ic_check, R.color.text2, getString(R.string.locked_unreadable))
            Verdict.NOT_LOCKED -> state(
                warn, R.color.warning,
                // The panel shows the rest.
                if (e != null) asOf(getString(R.string.not_locked_state, pace(e))) else getString(R.string.not_locked),
            )
            // Music plays and the encoder wasn't read for this report: no fault, a wait (see fresh).
            Verdict.UNVERIFIED -> if (cached) {
                state(warn, R.color.text2, getString(R.string.playing_state))
            } else { // A software encoder belongs in the dump once DUMP is granted: a read that found none can't vouch for the lock.
                state(warn, R.color.warning, getString(R.string.unverified_state))
            }
            Verdict.NO_DUMP -> state(warn, R.color.warning, getString(R.string.no_dump_state))
        }
    }

    // The pairing dialog's answer, also to a screen Android rebuilt meanwhile, whose request went out from the
    // one before.
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        show()
        if (result != RESULT_OK && result != RESULT_CANCELED && result != CompanionDeviceManager.RESULT_USER_REJECTED) pairingFailed()
    }

    private fun pairingFailed() = state(R.drawable.ic_warning, R.color.warning, getString(R.string.failed))

    private fun clock(at: Long): String = DateFormat.getTimeFormat(this).format(Date(at))

    private fun pair() {
        val d = a2dp?.let { activeHeadphones(it) } ?: return
        enable(pair, false)
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(d.address).build())
            .setSingleDevice(true)
            .build()
        cdm.associate(
            request, mainExecutor,
            object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(sender: IntentSender) =
                    startIntentSenderForResult(sender, 0, null, 0, 0, 0)

                override fun onAssociationCreated(association: AssociationInfo) {
                    if (AutoMode.on(this@MainActivity)) AutoMode.watch(this@MainActivity, association, true)
                    show()
                }

                override fun onFailure(error: CharSequence?) {
                    Log.w(TAG, "pair: $error") // A code of Android's, as "user_rejected": no words for the screen
                    enable(pair, true)
                    pairingFailed()
                }
            },
        )
    }
}
