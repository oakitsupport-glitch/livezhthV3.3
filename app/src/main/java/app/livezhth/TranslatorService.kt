package app.livezhth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service (type "microphone"): keeps listening and talking into the earphones
 * while the screen is off or another app is open.
 */
class TranslatorService : Service() {
    private var pipeline: Pipeline? = null
    private var wake: PowerManager.WakeLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var registered = false

    private val deviceCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { pipeline?.onRouteChanged() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { pipeline?.onRouteChanged() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> shutdown()
            ACTION_PAUSE -> pipeline?.setPaused(!Bus.paused.value)
            else -> begin()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        createChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("กำลังเริ่ม...", false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        if (pipeline != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveZhTh:listen").apply { acquire(4 * 60 * 60 * 1000L) }
        val p = Pipeline(applicationContext, Prefs(this))
        pipeline = p
        p.start()
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.registerAudioDeviceCallback(deviceCb, Handler(Looper.getMainLooper()))
        registered = true
        Bus.route.value = Route.describe(this)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        scope.launch {
            combine(Bus.status, Bus.paused) { s, paused -> s to paused }.collect { (s, paused) ->
                nm.notify(NOTIF_ID, buildNotification(s, paused))
            }
        }
    }

    private fun shutdown() {
        if (registered) {
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(deviceCb)
            registered = false
        }
        pipeline?.stop(); pipeline = null
        wake?.let { if (it.isHeld) it.release() }; wake = null
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "แปลสด", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(status: String, paused: Boolean): Notification {
        fun action(act: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, TranslatorService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("แปลสด จีน → ไทย")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, if (paused) "ต่อ" else "พัก", action(ACTION_PAUSE, 1))
            .addAction(0, "หยุด", action(ACTION_STOP, 2))
            .build()
    }

    companion object {
        private const val CHANNEL = "live"
        private const val NOTIF_ID = 7
        const val ACTION_STOP = "app.livezhth.STOP"
        const val ACTION_PAUSE = "app.livezhth.PAUSE"

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, TranslatorService::class.java))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, TranslatorService::class.java).setAction(ACTION_STOP))

        fun togglePause(ctx: Context) =
            ctx.startService(Intent(ctx, TranslatorService::class.java).setAction(ACTION_PAUSE))
    }
}
