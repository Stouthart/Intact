package nl.stouthart.intact

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent

private const val CHANNEL = "lock"
private const val PROXY_TIMEOUT_MS = 5000L
private const val PAUSE_WAIT_MS = 2000L // How long the music app may take to say it paused
private const val PAUSE_POLL_MS = 100L
private const val AWAKE_MS = 30_000L // Longer than any lock takes

/** A start by Auto lock: the lock may pause the music itself where it must, and plays it on after. */
const val EXTRA_AUTO = "auto"

/**
 * Runs one hop in the foreground, so Android can't freeze the app halfway once it's left.
 * Started by Lock now, and by Auto lock (AutoService).
 */
class LockService : Service(), BluetoothProfile.ServiceListener {
    private val adapter get() = getSystemService(BluetoothManager::class.java).adapter
    private val main = Handler(Looper.getMainLooper())
    private var busy = false // A start is being handled; later taps join it.
    private var ran = false // The proxy was used, or the watchdog gave up: one lock per start, never two.
    private var auto = false // Started by Auto lock

    // Bluetooth turning off at the wrong moment, or a hung stack: never wait for the proxy forever.
    private val watchdog = Runnable {
        if (!ran) {
            ran = true
            Last.save(this, false, getString(R.string.bluetooth_timeout))
            stopSelf()
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        // Named in Android's settings by what it does, as its card: LDAC Lock. A tap opens Intact; no time, as it lasts
        // only seconds.
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.lock_title), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_headphones)
            .setContentTitle(getString(R.string.locking))
            .setContentIntent(open)
            .setShowWhen(false)
            .build()
        try {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) { // Refused: from the background, or with Nearby devices revoked and no pairing.
            Log.w(TAG, "startForeground", e)
            val why = when (e) {
                is ForegroundServiceStartNotAllowedException -> getString(R.string.auto_refused)
                is SecurityException -> getString(R.string.no_bluetooth_text)
                else -> e.message.orEmpty()
            }
            Last.save(this, false, why)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!busy) {
            busy = true
            auto = i?.getBooleanExtra(EXTRA_AUTO, false) == true
            // With Bluetooth off the proxy never connects, which would leave this service running for good.
            if (!adapter.isEnabled || !adapter.getProfileProxy(this, this, BluetoothProfile.A2DP)) {
                ran = true
                Last.save(this, false, getString(R.string.bluetooth_off))
                stopSelf()
            } else {
                main.postDelayed(watchdog, PROXY_TIMEOUT_MS)
            }
        }
        return START_NOT_STICKY
    }

    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
        val a2dp = proxy as BluetoothA2dp
        // A Bluetooth restart reconnects the proxy; that must not start a second hop.
        if (ran) return adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp)
        ran = true
        main.removeCallbacks(watchdog)
        Thread {
            // With the screen off the device may sleep in one of the lock's waits, with the music paused for it.
            val awake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "intact:lock").apply { acquire(AWAKE_MS) }
            lock(a2dp)
            awake.release()
            adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp)
            stopSelf()
        }.start()
    }

    override fun onServiceDisconnected(profile: Int) {}

    override fun onDestroy() {
        main.removeCallbacks(watchdog)
        super.onDestroy()
    }

    private fun lock(a2dp: BluetoothA2dp) {
        // The target a failure is saved with: the last lock's, until this one is planned; then its own, which a late
        // step may still have reached.
        var hz = Last.hz(this)
        var q = Last.quality(this)
        val audio = getSystemService(AudioManager::class.java)
        var paused = false // Auto lock paused the music for this lock: it plays on once the lock is done.
        var who: String? = null // The headphones, once known: Auto lock may try a refused lock once more

        // Pause playback first: nothing was changed. Auto lock tries once more where it paused no music for this
        // lock.
        fun refused() {
            if (auto && !paused) AutoMode.refused = who
            Last.notice(this, getString(R.string.pause_first))
        }

        try {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                Last.save(this, false, getString(R.string.no_bluetooth_text))
                return
            }
            val device = activeHeadphones(a2dp)
            if (device == null || !isPaired(device)) {
                val why = getString(if (device == null) R.string.no_device_text else R.string.not_paired)
                Last.save(this, false, why)
                return
            }
            who = device.address
            val t0 = SystemClock.elapsedRealtimeNanos()
            // Right after a connection Android drops a codec change until the codecs are agreed on: waited for, so
            // the plan below sees them all too.
            val status = a2dp.agreedStatus(device)
            if (status == null) {
                Last.save(this, false, getString(R.string.still_connecting))
                return
            }
            // Detected once per boot and firmware, while LDAC is the current codec; later locks reuse it.
            var path = Phone.path(this, sameBoot = true)
            var detect = 0L
            if (path == null && status.codecConfig?.isLdac == true) {
                val d0 = SystemClock.elapsedRealtimeNanos() // The detection alone, not the wait for the codecs
                path = detectPath()?.also { Phone.save(this, it) }
                detect = (SystemClock.elapsedRealtimeNanos() - d0) / 1000
            }
            val hardware = path?.hardware == true
            // Unknown (no DUMP) could be a hardware phone, where a change during playback means silence. Asked before
            // the hop, and again right before its first change (Hop). Not between a detour's steps: one stopped halfway
            // would leave AAC on.
            // Awake for a few seconds after a pause too: a tap right after one waits for the stream to sleep. With no
            // music app to ask, as right after a restart, it plays only if Android says so: else the wait goes on.
            // Auto lock pauses the music app first, as the Pause button does, and has it play on after the lock.
            if (path?.hardware != false && a2dp.isA2dpPlaying(device)) {
                if (auto && mediaPlaying() == true) {
                    pause(audio)
                    paused = true
                }
                if (!waitForSleep(
                        { a2dp.isA2dpPlaying(device) }, { mediaPlaying(it, idle = audio.isMusicActive) },
                        { SystemClock.elapsedRealtime() }, { Thread.sleep(it) },
                        if (auto) AUTO_SLEEP_WAIT_MS else SLEEP_WAIT_MS,
                    )
                ) {
                    refused() // The stream stayed awake
                    return
                }
            }
            val want = Quality.target(this)
            // Not detected yet since a restart, the rate is the one the card tells
            val plan = plan(status, path, Rate.target(this, path ?: Phone.path(this)), want)
            if (plan == null) { // Nothing is changed: a detour that can't end on LDAC would leave a worse codec.
                Last.save(this, false, getString(R.string.no_ldac))
                return
            }
            hz = plan.hz
            q = want
            val steps = Hop(
                this, a2dp, device, plan.steps, resend = !hardware, readable = hardware, pauseRequired = path?.hardware != false,
            ).run()
            val t1 = SystemClock.elapsedRealtimeNanos()
            val e = if (hardware) null else ldacEncoder() // The DSP's encoder isn't in the dump.
            val took = (t1 - t0) / 1_000_000
            Log.i(
                TAG, "Hop ${device.address.takeLast(5)} $took ms (${if (hardware) "hardware" else "software"} ${plan.hz} Hz " +
                    "${Quality.name(q)}, detect $detect µs; $steps), dumpsys ${(SystemClock.elapsedRealtimeNanos() - t1) / 1_000_000} ms: $e",
            )
            // Still the headphones it locked: after a switch meanwhile, the dump's one encoder is another pair's.
            if (activeHeadphones(a2dp) != device) {
                val why = getString(if (adapter.isEnabled) R.string.switched_text else R.string.bluetooth_off)
                return Last.save(this, false, why, took, plan.hz, q)
            }
            val c = a2dp.codecStatus(device)?.codecConfig
            val r = c.reported(ldacBits(status))
            if (e != null) LastRead.save(this, device.address, r, e) // For while music plays: see LastRead.
            // No path yet, as on the Legion Tab after a restart, which starts on aptX Adaptive: LDAC is current now.
            if (path == null && e == null && r?.ldac == true) path = detectPath()?.also { Phone.save(this, it) }
            when (verdict(e, r, plan.hz, q, path?.hardware == true, dumpable())) {
                Verdict.LOCKED -> Last.save(this, true, e.toString(), took, plan.hz, q)
                // The Astra: its report is all there is, and faithful there.
                Verdict.REPORTED -> Last.save(this, true, c?.label().orEmpty(), took, plan.hz, q)
                Verdict.NOT_LOCKED -> {
                    val on = e?.let { "LDAC ${specText(it.hz, it.bits, it.mode, it.kbps)}" }
                        ?: c?.let { "${it.codecLabel} ${specText(it.hz, it.bits, it.mode)}" }
                    Last.save(this, false, on?.let { getString(R.string.ended_on, it) }.orEmpty(), took, plan.hz, q)
                }
                // A software encoder with DUMP granted should be in the dump: without it, the quality is unknown.
                Verdict.UNVERIFIED -> Last.save(
                    this, false, getString(R.string.unverified_text), took, plan.hz, q,
                )
                Verdict.NO_DUMP -> Last.save(
                    this, false, getString(R.string.no_dump_text), took, plan.hz, q,
                )
            }
        } catch (e: PlaybackStarted) {
            // As when it played at the tap: no change was made, so a notice, not a failure.
            refused()
        } catch (e: SecurityException) {
            Log.w(TAG, "Lock", e)
            Last.save(this, false, getString(R.string.not_paired), 0, hz, q)
        } catch (e: Exception) {
            Log.w(TAG, "Lock", e)
            // Bluetooth turned off meanwhile: said so, not what that did to the hop, as "headphones changed".
            val why = if (adapter.isEnabled) e.message.orEmpty() else getString(R.string.bluetooth_off)
            Last.save(this, false, why, 0, hz, q)
        } finally {
            // Only to the headphones it paused for: gone meanwhile (or Bluetooth with them), Play would start the
            // music on the speaker.
            val there = paused && try { activeHeadphones(a2dp)?.address == who } catch (e: Exception) { false }
            if (there) audio.press(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
    }

    /** Pauses the music app with the key a headset's button sends, and waits until it says so, within PAUSE_WAIT_MS. */
    private fun pause(audio: AudioManager) {
        audio.press(KeyEvent.KEYCODE_MEDIA_PAUSE)
        val end = SystemClock.elapsedRealtime() + PAUSE_WAIT_MS
        while (true) {
            val left = end - SystemClock.elapsedRealtime() // Each read gets what is left of the wait, no more
            if (left <= 0 || mediaPlaying(left) == false) return
            Thread.sleep(minOf(PAUSE_POLL_MS, left))
        }
    }
}
