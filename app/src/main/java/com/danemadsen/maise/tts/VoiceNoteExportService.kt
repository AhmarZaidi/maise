package com.danemadsen.maise.tts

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
import com.danemadsen.maise.MainActivity
import com.danemadsen.maise.R

/**
 * Foreground Service that keeps the export synthesis process alive in the background
 * and displays real-time progress in the system notification shade.
 */
class VoiceNoteExportService : Service() {

    companion object {
        const val CHANNEL_ID = "voice_note_export_channel"
        const val NOTIF_ID_PROGRESS = 2001
        const val NOTIF_ID_COMPLETE = 2002

        const val ACTION_START = "com.danemadsen.maise.action.START_EXPORT"
        const val ACTION_UPDATE = "com.danemadsen.maise.action.UPDATE_EXPORT"
        const val ACTION_COMPLETE = "com.danemadsen.maise.action.COMPLETE_EXPORT"
        const val ACTION_CANCEL = "com.danemadsen.maise.action.CANCEL_EXPORT"
        const val ACTION_STOP = "com.danemadsen.maise.action.STOP_EXPORT"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_PROGRESS = "extra_progress"
        const val EXTRA_NOTE_TITLE = "extra_note_title"
        const val EXTRA_NOTE_DURATION = "extra_note_duration"

        fun start(context: Context, title: String) {
            try {
                val intent = Intent(context, VoiceNoteExportService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_TITLE, title)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                android.util.Log.e("VoiceNoteExportService", "Failed to start export foreground service", e)
            }
        }

        fun updateProgress(context: Context, progress: Int, title: String) {
            try {
                val intent = Intent(context, VoiceNoteExportService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_PROGRESS, progress)
                    putExtra(EXTRA_TITLE, title)
                }
                context.startService(intent)
            } catch (e: Exception) {
                // Service may have finished or stopped
            }
        }

        fun notifyComplete(context: Context, note: ExportedVoiceNote) {
            try {
                val intent = Intent(context, VoiceNoteExportService::class.java).apply {
                    action = ACTION_COMPLETE
                    putExtra(EXTRA_NOTE_TITLE, note.title)
                    putExtra(EXTRA_NOTE_DURATION, note.durationMs)
                }
                context.startService(intent)
            } catch (e: Exception) {
                // Service may have stopped
            }
        }

        fun stop(context: Context) {
            try {
                val intent = Intent(context, VoiceNoteExportService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(intent)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private var currentTitle: String = "Exporting Voice Note"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        safeStartForeground(0, currentTitle)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        when (action) {
            ACTION_START -> {
                currentTitle = intent?.getStringExtra(EXTRA_TITLE) ?: currentTitle
                safeStartForeground(0, currentTitle)
            }
            ACTION_UPDATE -> {
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: currentTitle
                currentTitle = title
                try {
                    val notif = buildProgressNotification(progress, title)
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIF_ID_PROGRESS, notif)
                } catch (e: Exception) {
                    android.util.Log.e("VoiceNoteExportService", "Failed to update progress notif", e)
                }
            }
            ACTION_COMPLETE -> {
                val noteTitle = intent?.getStringExtra(EXTRA_NOTE_TITLE) ?: "Voice Note"
                val durationMs = intent?.getLongExtra(EXTRA_NOTE_DURATION, 0L) ?: 0L
                val totalSecs = (durationMs / 1000).toInt()
                val mins = totalSecs / 60
                val secs = totalSecs % 60
                val timeStr = String.format(java.util.Locale.US, "%02d:%02d", mins, secs)

                try {
                    val completeNotif = buildCompleteNotification(noteTitle, timeStr)
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIF_ID_COMPLETE, completeNotif)
                } catch (e: Exception) {
                    android.util.Log.e("VoiceNoteExportService", "Failed to show complete notif", e)
                }

                stopForegroundSafely()
                stopSelf()
            }
            ACTION_CANCEL -> {
                try {
                    VoiceNoteExportManager.getInstance(this).cancelExport()
                } catch (e: Exception) {
                    // Ignore
                }
                stopForegroundSafely()
                stopSelf()
            }
            ACTION_STOP -> {
                stopForegroundSafely()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun safeStartForeground(progress: Int, title: String) {
        try {
            val notif = buildProgressNotification(progress, title)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID_PROGRESS, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID_PROGRESS, notif)
            }
        } catch (e: Exception) {
            android.util.Log.e("VoiceNoteExportService", "startForeground failed safely", e)
        }
    }

    private fun stopForegroundSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            // Ignore
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Voice Note Export",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows real-time progress for exported voice notes"
                    setShowBadge(false)
                    setSound(null, null)
                }
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            } catch (e: Exception) {
                android.util.Log.e("VoiceNoteExportService", "Failed to create channel", e)
            }
        }
    }

    private fun buildProgressNotification(progress: Int, title: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, VoiceNoteExportService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Exporting Voice Note ($progress%)")
            .setContentText(title)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, false)
            .setContentIntent(openAppPendingIntent)
            .addAction(R.mipmap.ic_launcher, "Cancel", cancelPendingIntent)
            .build()
    }

    private fun buildCompleteNotification(title: String, durationStr: String): Notification {
        val openExportsIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", 1) // Opens Exports tab
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            2,
            openExportsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Export Complete ($durationStr)")
            .setContentText(title)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(openPendingIntent)
            .build()
    }
}
