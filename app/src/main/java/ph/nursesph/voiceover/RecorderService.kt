package ph.nursesph.voiceover

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.io.File

/**
 * Keeps recording even when the screen turns off or you switch apps.
 * Records one continuous AAC .m4a take (pause/resume stays in the same file).
 */
class RecorderService : Service() {

    enum class State { IDLE, RECORDING, PAUSED }

    inner class LocalBinder : Binder() {
        val service: RecorderService get() = this@RecorderService
    }

    private val binder = LocalBinder()
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var accumulatedMs = 0L
    private var segmentStart = 0L

    var state = State.IDLE
        private set

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    fun elapsedMs(): Long =
        accumulatedMs + if (state == State.RECORDING) SystemClock.elapsedRealtime() - segmentStart else 0L

    fun amplitude(): Int =
        if (state == State.RECORDING) runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0) else 0

    fun start(): Boolean {
        if (state != State.IDLE) return true
        val dir = File(filesDir, "takes").apply { mkdirs() }
        val file = File(dir, "take_${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(48000)
            r.setAudioEncodingBitRate(192000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            runCatching { r.release() }
            file.delete()
            return false
        }
        recorder = r
        outputFile = file
        accumulatedMs = 0L
        segmentStart = SystemClock.elapsedRealtime()
        state = State.RECORDING
        goForeground()
        return true
    }

    fun pause() {
        if (state != State.RECORDING) return
        runCatching { recorder?.pause() }
        accumulatedMs += SystemClock.elapsedRealtime() - segmentStart
        state = State.PAUSED
        updateNotification()
    }

    fun resume() {
        if (state != State.PAUSED) return
        runCatching { recorder?.resume() }
        segmentStart = SystemClock.elapsedRealtime()
        state = State.RECORDING
        updateNotification()
    }

    /** Ends the take. Returns the finished file, or null if it was too short / failed. */
    fun stop(): File? {
        if (state == State.IDLE) return null
        if (state == State.RECORDING) accumulatedMs += SystemClock.elapsedRealtime() - segmentStart
        val file = outputFile
        var ok = true
        try {
            recorder?.stop()
        } catch (e: RuntimeException) {
            ok = false
        } finally {
            runCatching { recorder?.release() }
            recorder = null
            outputFile = null
            state = State.IDLE
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (!ok || file == null || !file.exists() || file.length() == 0L) {
            file?.delete()
            return null
        }
        setPendingTake(this, file)
        return file
    }

    /** Throws the current take away. */
    fun cancel() {
        val file = outputFile
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        outputFile = null
        state = State.IDLE
        accumulatedMs = 0L
        file?.delete()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // Never lose a take: if we are being shut down mid-recording, finish the file
        // so the app can ask for a name the next time it opens.
        if (state != State.IDLE) stop()
        super.onDestroy()
    }

    private fun goForeground() {
        startForegroundService(Intent(this, RecorderService::class.java))
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun updateNotification() {
        if (state == State.IDLE) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows while a voice over is being recorded"
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val recording = state == State.RECORDING
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(if (recording) "Recording voice over…" else "Recording paused")
            .setContentText("Tap to open NursesPH Voice Over")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(recording)
            .setUsesChronometer(recording)
            .setWhen(System.currentTimeMillis() - elapsedMs())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 42
        private const val PREFS = "state"
        private const val KEY_PENDING = "pending_take"

        fun setPendingTake(ctx: Context, file: File) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PENDING, file.absolutePath).apply()
        }

        fun pendingTake(ctx: Context): File? {
            val path = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PENDING, null)
                ?: return null
            val f = File(path)
            return if (f.exists() && f.length() > 0) f else {
                clearPendingTake(ctx); null
            }
        }

        fun clearPendingTake(ctx: Context) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PENDING).apply()
        }
    }
}
