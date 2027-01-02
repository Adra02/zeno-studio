package app.zeno.studio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class RecorderForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Registrazione Zeno REC",
                    NotificationManager.IMPORTANCE_LOW).apply {
                    description = "La registrazione è attiva; uscire dall'app la ferma."
                    setShowBadge(false)
                }
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Zeno REC sta registrando")
            .setContentText("Il take viene salvato automaticamente.")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else startForeground(NOTIFICATION_ID, notification)
        if (intent?.action == ACTION_STOP) stopForeground(STOP_FOREGROUND_REMOVE)
        return START_NOT_STICKY
    }

    companion object {
        const val CHANNEL_ID = "zeno-rec-recording"
        const val NOTIFICATION_ID = 8201
        const val ACTION_STOP = "app.zeno.studio.REC_STOP"

        fun start(context: Context) {
            val intent = Intent(context, RecorderForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RecorderForegroundService::class.java))
        }
    }
}
