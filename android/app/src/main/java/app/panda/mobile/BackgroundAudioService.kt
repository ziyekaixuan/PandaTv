package app.panda.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL

/**
 * Foreground media service that keeps WebView audio playing while the app is
 * backgrounded or the screen is off, and exposes notification / media-session
 * controls that call back into the web player.
 *
 * Deliberately no audio-focus request here: Chromium already holds audio
 * focus for the web media element, and a second AUDIOFOCUS_GAIN request from
 * this service steals it, making the WebView pause playback immediately.
 * Focus loss (calls, other apps) is handled by Chromium itself.
 */
class BackgroundAudioService : Service() {
    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var title: String = "PandaTv"
    private var playing: Boolean = false
    private var coverUrl: String = ""
    private var coverBitmap: Bitmap? = null
    private var coverLoadingUrl: String = ""
    private var destroyed: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        mediaSession = MediaSession(this, "PandaTvBackgroundAudio").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { control?.invoke("play") }
                override fun onPause() { control?.invoke("pause") }
                override fun onStop() { control?.invoke("stop") }
            })
            isActive = true
        }
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PandaTv:BackgroundAudio")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // Optimistically flip local state before forwarding to JS: if the
            // hidden page is frozen and the JS report never comes back, the
            // notification toggle must still switch so the user can retry.
            ACTION_PLAY -> { playing = true; control?.invoke("play") }
            ACTION_PAUSE -> { playing = false; control?.invoke("pause") }
            ACTION_STOP -> {
                control?.invoke("stop")
                stopForegroundAndNotification()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: title
                playing = intent?.getBooleanExtra(EXTRA_PLAYING, playing) ?: playing
                val cover = intent?.getStringExtra(EXTRA_COVER).orEmpty()
                if (cover != coverUrl) {
                    coverUrl = cover
                    coverBitmap = null
                    loadCover(cover)
                }
            }
        }
        updateState()
        return START_STICKY
    }

    /**
     * Explicitly drop the foreground notification. stopService/stopSelf
     * alone can leave the media notification lingering on some OEM builds
     * until the process dies; stopForeground(REMOVE) + cancel guarantees
     * it disappears the moment playback stops.
     */
    private fun stopForegroundAndNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
            ?.cancel(NOTIFICATION_ID)
    }

    override fun onDestroy() {
        destroyed = true
        stopForegroundAndNotification()
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    private fun updateState() {
        if (playing) {
            wakeLock?.takeIf { !it.isHeld }?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } else {
            wakeLock?.takeIf { it.isHeld }?.release()
        }
        mediaSession?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "PandaTv")
                .apply { coverBitmap?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build(),
        )
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP,
                )
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (playing) 1f else 0f,
                )
                .build(),
        )
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleAction = if (playing) ACTION_PAUSE else ACTION_PLAY
        val toggleIcon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val toggleLabel = if (playing) "暂停" else "播放"
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .apply { coverBitmap?.let { setLargeIcon(it) } }
            .setContentTitle(title)
            .setContentText(if (playing) "正在后台播放" else "已暂停")
            .setContentIntent(openIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .addAction(toggleIcon, toggleLabel, servicePendingIntent(toggleAction, 1))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", servicePendingIntent(ACTION_STOP, 2))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1),
            )
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, BackgroundAudioService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** Download cover art off-thread; any failure silently keeps the app icon. */
    private fun loadCover(url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (url == coverLoadingUrl) return
        coverLoadingUrl = url
        Thread {
            val bitmap = runCatching {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) PandaTv")
                // Many poster CDNs hotlink-protect by Referer; send the origin.
                runCatching {
                    val parsed = URL(url)
                    connection.setRequestProperty("Referer", "${parsed.protocol}://${parsed.host}/")
                }
                connection.inputStream.use { input ->
                    val raw = BitmapFactory.decodeStream(input) ?: return@use null
                    val max = 512
                    if (raw.width <= max && raw.height <= max) raw
                    else {
                        val scale = max.toFloat() / maxOf(raw.width, raw.height)
                        Bitmap.createScaledBitmap(
                            raw,
                            (raw.width * scale).toInt().coerceAtLeast(1),
                            (raw.height * scale).toInt().coerceAtLeast(1),
                            true,
                        )
                    }
                }
            }.getOrNull()
            if (bitmap != null && url == coverUrl) {
                coverBitmap = bitmap
                // Refresh metadata + notification with the artwork.
                android.os.Handler(mainLooper).post { if (!destroyed) updateState() }
            }
        }.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "后台播放", NotificationManager.IMPORTANCE_LOW).apply {
                description = "后台音频播放控制"
                setShowBadge(false)
            },
        )
    }


    companion object {
        private const val CHANNEL_ID = "background_audio"
        private const val NOTIFICATION_ID = 4108
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        const val ACTION_PLAY = "app.panda.mobile.BACKGROUND_AUDIO_PLAY"
        const val ACTION_PAUSE = "app.panda.mobile.BACKGROUND_AUDIO_PAUSE"
        const val ACTION_STOP = "app.panda.mobile.BACKGROUND_AUDIO_STOP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PLAYING = "playing"
        private const val EXTRA_COVER = "cover"

        /** Set by MainActivity; forwards notification/session controls to the web player. */
        @Volatile
        var control: ((String) -> Unit)? = null

        fun update(context: Context, title: String, playing: Boolean, cover: String = "") {
            val intent = Intent(context, BackgroundAudioService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_PLAYING, playing)
                .putExtra(EXTRA_COVER, cover)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BackgroundAudioService::class.java))
        }
    }
}
