package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log

/**
 * Does nothing itself, but Android freezes an app about 20 seconds after it leaves the screen unless
 * it has a service like this. It runs from Apply until the launcher has picked up the new loop.
 * Main thread only.
 */
class RenderService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.plugin_name), NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_bokeh).setContentTitle("Making your wallpaper").build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, notification)
        } catch (e: RuntimeException) {
            Log.w("Bokeh", "Can't stay awake", e)
            stopSelf()
        }
        stopIfDone()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, type: Int) = stopSelf()
    override fun onDestroy() { running = null; super.onDestroy() }

    companion object {
        private const val CHANNEL = "render"
        private var running: RenderService? = null

        /** Only works while the app is on the screen; otherwise the render goes on for as long as Android lets it. */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, RenderService::class.java)) }
                .onFailure { Log.w("Bokeh", "Can't stay awake", it) }
        }

        // Not by stopService: Android punishes stopping such a service before it has shown its notification
        fun stopIfDone() { if (!LoopStore.busy) running?.stopSelf() }
    }
}
