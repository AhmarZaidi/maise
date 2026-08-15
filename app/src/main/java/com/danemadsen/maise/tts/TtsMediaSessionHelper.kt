package com.danemadsen.maise.tts

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.session.MediaButtonReceiver
import com.danemadsen.maise.MainActivity
import com.danemadsen.maise.R

private const val CHANNEL_ID = "maise_tts_playback"
private const val NOTIFICATION_ID = 2001

class TtsMediaSessionHelper(
    private val context: Context,
    private val onPlayRequested: () -> Unit,
    private val onPauseRequested: () -> Unit,
    private val onRewindRequested: () -> Unit,
    private val onForwardRequested: () -> Unit,
    private val onSeekRequested: (Long) -> Unit
) {

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val mediaSession: MediaSessionCompat

    init {
        createNotificationChannel()

        mediaSession = MediaSessionCompat(context, "MaiseTtsMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { onPlayRequested() }
                override fun onPause() { onPauseRequested() }
                override fun onRewind() { onRewindRequested() }
                override fun onFastForward() { onForwardRequested() }
                override fun onSeekTo(pos: Long) { onSeekRequested(pos) }
            })
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TTS Audio Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Media controls for Maise text-to-speech audio"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun updatePlaybackState(
        isPlaying: Boolean,
        currentPosMs: Long,
        totalDurationMs: Long,
        textPreview: String,
        voiceName: String
    ) {
        val actions = PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_REWIND or
                PlaybackStateCompat.ACTION_FAST_FORWARD or
                PlaybackStateCompat.ACTION_SEEK_TO

        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, currentPosMs, if (isPlaying) 1.0f else 0.0f)
            .build()
        mediaSession.setPlaybackState(playbackState)

        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, textPreview.ifEmpty { "Text-to-Speech" })
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Maise • $voiceName")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, totalDurationMs)
            .build()
        mediaSession.setMetadata(metadata)
        mediaSession.isActive = true

        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rewindIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(context, PlaybackStateCompat.ACTION_REWIND)
        val playPauseIntent = if (isPlaying) {
            MediaButtonReceiver.buildMediaButtonPendingIntent(context, PlaybackStateCompat.ACTION_PAUSE)
        } else {
            MediaButtonReceiver.buildMediaButtonPendingIntent(context, PlaybackStateCompat.ACTION_PLAY)
        }
        val forwardIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(context, PlaybackStateCompat.ACTION_FAST_FORWARD)

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_synthesize)
            .setContentTitle(textPreview.ifEmpty { "Text-to-Speech" })
            .setContentText("Maise • $voiceName")
            .setContentIntent(contentIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)
            .addAction(R.drawable.ic_replay_5, "-5s", rewindIntent)
            .addAction(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play, if (isPlaying) "Pause" else "Play", playPauseIntent)
            .addAction(R.drawable.ic_forward_5, "+5s", forwardIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()

        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            // Handled if notification permission is not granted
        }
    }

    fun dismiss() {
        mediaSession.isActive = false
        notificationManager.cancel(NOTIFICATION_ID)
    }

    fun release() {
        dismiss()
        mediaSession.release()
    }
}
