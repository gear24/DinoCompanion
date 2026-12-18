package com.example.dinocompanionapp.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.dinocompanionapp.DinoApplication
import com.example.dinocompanionapp.MainActivity
import com.example.dinocompanionapp.R

class DinoForegroundService : Service() {

    private val runtime by lazy { (application as DinoApplication).runtime }

    override fun onCreate() {
        super.onCreate()
        crearCanal()
        isRunning = true
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())

        when (intent?.action) {
            ACTION_TOGGLE_CONNECTION -> runtime.notificacionAccion1Ejecutar()
            ACTION_SECONDARY -> runtime.notificacionAccion2Ejecutar()
        }

        actualizarNotificacion()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (runtime.stopOnTaskRemoved) {
            runtime.disconnect()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun actualizarNotificacion() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun buildNotification(): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val action1Intent = PendingIntent.getService(
            this, 1,
            Intent(this, DinoForegroundService::class.java).setAction(ACTION_TOGGLE_CONNECTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val action2Intent = PendingIntent.getService(
            this, 2,
            Intent(this, DinoForegroundService::class.java).setAction(ACTION_SECONDARY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(runtime.notificacionTitulo())
            .setContentText(runtime.notificacionBody())
            .setContentIntent(abrir)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, runtime.notificacionAccion1Label(), action1Intent)
            .addAction(0, runtime.notificacionAccion2Label(), action2Intent)
            .build()
    }

    private fun crearCanal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "Dino Companion",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Mantiene la conexión con Dino activa"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "dino_foreground"
        const val NOTIF_ID = 1001
        const val ACTION_TOGGLE_CONNECTION = "com.example.dinocompanionapp.TOGGLE_CONN"
        const val ACTION_SECONDARY = "com.example.dinocompanionapp.SECONDARY"

        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Refresca la notificación SOLO si el servicio ya está corriendo.
         * No arranca el servicio por accidente cuando el usuario lo cerró.
         */
        fun refresh(context: Context) {
            if (!isRunning) return
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DinoForegroundService::class.java)
                )
            } catch (_: Exception) {}
        }
    }
}