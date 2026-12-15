package com.museai.container

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 1.3.9-bos — official Android foreground service for a
 * courier / Boss-prompt / Boss-reply-watch run.
 *
 * Why: live 2026-12-15, 1.3.8 on the virtual display with
 * Ambri on his main screen still cancelled code BACKGROUND
 * at 60% (1m58s, Muse 1 done, Muse 2 still queued).
 * Pause-logic changes alone do not survive Android /
 * OriginOS background handling; a visible foreground
 * service is the official route. Best-effort until a full
 * loop finishes live on the virtual display.
 *
 * Type dataSync: the run syncs tasks/results between the
 * Gemini and Muse web sessions. targetSdk 34, device
 * Android 16: FOREGROUND_SERVICE + FOREGROUND_SERVICE_
 * DATA_SYNC permissions, foregroundServiceType="dataSync"
 * in the manifest. dataSync has a long daily cap on
 * Android 15+ (hours), far above one courier run.
 *
 * The service never runs while idle: MainActivity starts
 * it at run start and stops it when the last stage ends.
 * No WakeLock: the foreground service keeps process
 * importance; a CPU wake lock would only add heat.
 */
class CourierForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_TEXT
        // Must promote to foreground promptly after
        // startForegroundService, on every start command.
        // QC1 M3: never swallow a startForeground failure
        // silently — stopSelf so MainActivity's isRunning
        // check sees the truth and can retry/report.
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.Q
            ) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(text),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(text)
                )
            }
            true
        }.getOrDefault(false)
        if (!promoted) {
            isRunning = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        isRunning = true
        // If the system kills us mid-run, do not resurrect
        // a service with no run behind it; MainActivity
        // owns run state and will report honestly.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        ensureChannel(this)
        val openIntent = Intent(
            this, MainActivity::class.java
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MuseNotificationHelper.EXTRA_OPEN_HOME, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Kurir Bos berjalan")
            .setContentText(text)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(text)
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        /**
         * True only after startForeground actually
         * succeeded; MainActivity cross-checks its belief
         * against this (QC1 M3).
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        private const val CHANNEL_ID = "kurir_bos_berjalan"
        private const val NOTIFICATION_ID = 13901
        private const val REQUEST_CODE = 13901
        private const val EXTRA_TEXT = "extra_stage_text"
        private const val DEFAULT_TEXT =
            "Kurir Bos berjalan — pantau dari beranda Muse Multi."

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT <
                Build.VERSION_CODES.O
            ) {
                return
            }
            val manager = context.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) !=
                null
            ) {
                return
            }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Kurir Bos berjalan",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description =
                    "Notifikasi selama kurir Bos, pengiriman " +
                        "perintah, atau pemantauan balasan " +
                        "Gemini berjalan."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        /**
         * Start or update the service. Returns false when
         * Android refuses the start (e.g. background-start
         * restriction); the caller logs it and the run
         * continues best-effort, never blocked.
         */
        fun startOrUpdate(
            context: Context,
            text: String
        ): Boolean {
            val intent = Intent(
                context, CourierForegroundService::class.java
            ).putExtra(EXTRA_TEXT, text)
            return runCatching {
                ensureChannel(context)
                ContextCompat.startForegroundService(
                    context, intent
                )
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            isRunning = false
            runCatching {
                context.stopService(
                    Intent(
                        context,
                        CourierForegroundService::class.java
                    )
                )
            }
        }
    }
}
