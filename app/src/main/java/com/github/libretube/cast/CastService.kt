package com.github.libretube.cast

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.github.libretube.LibreTubeApp
import com.github.libretube.R
import com.github.libretube.ui.activities.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the phone serving the video while it is cast, also with the screen off, and shows a
 * notification to pause or stop the cast.
 */
class CastService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "libretube:cast")
            ?.apply { setReferenceCounted(false); acquire(MAX_LOCK_MS) }
        // the low latency mode only works while the screen is on
        @Suppress("DEPRECATION")
        val wifiMode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(wifiMode, "libretube:cast")
            ?.apply { setReferenceCounted(false); acquire() }

        scope.launch {
            CastManager.session
                .map { it?.let { s -> Triple(s.title, s.device.name, s.state == RemoteState.PLAYING) } }
                .distinctUntilChanged()
                .collect { info ->
                    if (info == null) {
                        stopWhenIdle()
                    } else {
                        showNotification(info.first, info.second, info.third)
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        CastManager.session.value?.let {
            showNotification(it.title, it.device.name, it.state == RemoteState.PLAYING)
        }
        when (intent?.action) {
            ACTION_TOGGLE -> CastManager.togglePlay()
            ACTION_STOP -> CastManager.stop()
        }
        if (!CastManager.isCasting) stopWhenIdle()
        return START_NOT_STICKY
    }

    /** Stops the service, unless a next cast already asked for it. */
    private fun stopWhenIdle() {
        if (lastStartId != 0) stopSelf(lastStartId)
    }

    @SuppressLint("MissingPermission")
    private fun showNotification(title: String, device: String, playing: Boolean) {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, LibreTubeApp.PLAYER_CHANNEL_NAME)
            .setSmallIcon(R.drawable.ic_cast_connected)
            .setContentTitle(title)
            .setContentText(getString(R.string.cast_casting_to, device))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                getString(if (playing) R.string.pause else R.string.cast_play),
                action(ACTION_TOGGLE),
            )
            .addAction(R.drawable.ic_stop, getString(R.string.cast_stop), action(ACTION_STOP))
            .build()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
            )
        } catch (e: IllegalStateException) {
            // the app went to the background right after the cast started
            Log.w(TAG, "can't run in the foreground", e)
        }
    }

    private fun action(action: String) = PendingIntent.getService(
        this, action.hashCode(), intent(this).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    override fun onDestroy() {
        scope.cancel()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CastService"
        private const val NOTIFICATION_ID = 7_301
        private const val ACTION_TOGGLE = "com.github.libretube.cast.TOGGLE"
        private const val ACTION_STOP = "com.github.libretube.cast.STOP"
        /** A cast can run for hours; the lock is let go when the cast ends. */
        private const val MAX_LOCK_MS = 6 * 60 * 60 * 1000L

        private fun intent(context: Context) = Intent(context, CastService::class.java)

        /**
         * Casts start from the open app or while this service already runs, so a plain start is
         * allowed. `startForegroundService` would crash the app when the cast ends, or the phone
         * is too slow, before the notification shows.
         */
        fun start(context: Context) {
            try {
                context.startService(intent(context))
            } catch (e: IllegalStateException) {
                Log.w(TAG, "can't start in the background", e)
            }
        }
    }
}
