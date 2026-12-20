package nl.stouthart.intact

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log

private const val CHANNEL = "detour"
private const val NOTICE = 2 // The lock's is 1

/**
 * Audio relay in the foreground while it is on, so Android keeps the connection to the relay. Started by the Direct
 * output setting, by the screen while it is on, and by the relay as it starts; ends with the setting, and as Intact is
 * swiped away from the recent apps (Detour.closed).
 */
class DetourService : Service() {
    private var client: DetourClient? = null
    private var said: String? = null // The notification's line, as last posted
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val open by lazy {
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }
    private val told: () -> Unit = { mainExecutor.execute(::tell) }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.detour), NotificationManager.IMPORTANCE_LOW),
        )
        try {
            val title = line()
            startForeground(NOTICE, notification(title), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            said = title
        } catch (e: Exception) { // Refused, as for a start Android doesn't allow from the background
            Log.w(TAG, "detour: startForeground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        // Started by the relay with Direct output off, or with Intact closed: it has run here. The start had to come to
        // the foreground first, and ends here.
        if (!Detour.wanted(this) || Detour.closed(this)) {
            Detour.see(this)
            stopSelf()
            return START_NOT_STICKY
        }
        val c = client
        if (c == null) {
            Detour.listeners += told
            client = DetourClient(this).also { it.start() }
        } else c.poke() // As a relay that starts starts this: connected to at once, not after the wait
        return START_STICKY
    }

    /** Intact swiped away from the recent apps: closed. The connection ends with this, and the relay waits. */
    override fun onTaskRemoved(root: Intent?) {
        Detour.close(this)
        stopSelf()
    }

    override fun onDestroy() {
        Detour.listeners -= told
        client?.stop()
        client = null
        // Android can already have removed the foreground notification before telling us to stop.
        notifications.cancel(NOTICE)
        super.onDestroy()
    }

    /** The notification anew where its line changed, on the service's main thread. */
    private fun tell() {
        if (client == null || !Detour.wanted(this)) return
        val title = line()
        if (title == said) return
        notifications.notify(NOTICE, notification(title))
        said = title
    }

    /** How Audio relay stands, as its card says it: looking for the relay, as the service starts. */
    private fun line() = Detour.says(this, if (Detour.state == Detour.State.OFF) Detour.State.CONNECTING else Detour.state)

    /** How Audio relay stands, such as "Relaying" and the app's name: a tap opens Intact. */
    private fun notification(title: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_detour)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
}
