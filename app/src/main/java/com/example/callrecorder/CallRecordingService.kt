package com.example.callrecorder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Automatic call recording, with a short delay before recording actually
 * starts.
 *
 * Flow:
 *  1. Call connects -> a "Call in progress — starting soon" notification
 *     appears immediately (Android requires a foreground-service
 *     notification right away, even before the mic is in use).
 *  2. After RECORDING_START_DELAY_MS (10 seconds), recording actually
 *     begins, and the notification switches to a "Stop Recording" button.
 *  3. If the call ends before those 10 seconds are up, nothing is ever
 *     recorded — this filters out missed calls, instant declines, and
 *     accidental taps, which also avoids the broken-tiny-file issue.
 *  4. Tap "Stop Recording" (or end the call) once actually recording ->
 *     stops and saves.
 */
class CallRecordingService : Service() {

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var isRecording = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val delayHandler = Handler(Looper.getMainLooper())
    private var pendingStartRunnable: Runnable? = null

    companion object {
        const val ACTION_CALL_ACTIVE = "com.example.callrecorder.action.CALL_ACTIVE"
        const val ACTION_CALL_ENDED = "com.example.callrecorder.action.CALL_ENDED"
        const val ACTION_START = "com.example.callrecorder.action.START"
        const val ACTION_STOP = "com.example.callrecorder.action.STOP"

        private const val CHANNEL_ID = "call_recording_channel"
        private const val NOTIFICATION_ID = 1001

        // How long to wait after a call connects before recording actually
        // starts. Change this single value to adjust the delay.
        private const val RECORDING_START_DELAY_MS = 10_000L
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLogger.log(this, "CallRecordingService received action: ${intent?.action}")
        try {
            when (intent?.action) {
                ACTION_CALL_ACTIVE, ACTION_START -> scheduleDelayedStart()
                ACTION_STOP -> stopRecording(callEnded = false)
                ACTION_CALL_ENDED -> {
                    cancelPendingStart()
                    stopRecording(callEnded = true)
                }
            }
        } catch (e: Exception) {
            // Nothing in here should ever throw silently again — if it does,
            // we now have the exact exception type and message in the log.
            AppLogger.log(
                this,
                "UNCAUGHT EXCEPTION in onStartCommand for action ${intent?.action}: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
        }
        // Ask Android to try restarting this service if it gets killed while
        // recording — won't recover an in-progress MediaRecorder session,
        // but gives a better chance of catching the next phone state change.
        return START_STICKY
    }

    /** Call just connected: show a "starting soon" notification immediately, then wait before recording. */
    private fun scheduleDelayedStart() {
        if (isRecording) {
            AppLogger.log(this, "scheduleDelayedStart: already recording, ignoring trigger")
            return
        }
        if (pendingStartRunnable != null) {
            AppLogger.log(this, "scheduleDelayedStart: already counting down, ignoring duplicate trigger")
            return
        }

        createNotificationChannel()
        startForegroundCompat(buildWaitingNotification())

        AppLogger.log(this, "Scheduled recording to start in ${RECORDING_START_DELAY_MS}ms")
        val runnable = Runnable {
            pendingStartRunnable = null
            startRecording()
        }
        pendingStartRunnable = runnable
        delayHandler.postDelayed(runnable, RECORDING_START_DELAY_MS)
    }

    /** Cancels the countdown if the call ends before the delay elapses. */
    private fun cancelPendingStart() {
        pendingStartRunnable?.let { delayHandler.removeCallbacks(it) }
        pendingStartRunnable = null
    }

    /** Begin capturing audio and switch the notification to a Stop button. */
    private fun startRecording() {
        if (isRecording) {
            AppLogger.log(this, "startRecording() called but already recording — ignored")
            return
        }
        createNotificationChannel()
        startForegroundCompat(buildRecordingNotification())

        val dir = File(getExternalFilesDir(Environment.DIRECTORY_MUSIC), "CallRecordings")
        if (!dir.exists()) dir.mkdirs()

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        outputFile = File(dir, "call_$timestamp.m4a")
        AppLogger.log(this, "Attempting to start MediaRecorder, output: ${outputFile?.absolutePath}")

        recorder = MediaRecorder().apply {
            // Trying VOICE_COMMUNICATION instead of plain MIC: on some
            // devices the generic MIC source gets muted by the audio policy
            // during an active call (an anti-recording measure), while the
            // VoIP-oriented communication source is sometimes treated
            // differently. Not guaranteed to work — if this device blocks
            // call audio at the hardware/firmware level, no audio source
            // will succeed.
            setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioEncodingBitRate(128000)
            setAudioSamplingRate(44100)
            setOutputFile(outputFile?.absolutePath)
            try {
                prepare()
                start()
                isRecording = true
                acquireWakeLock()
                AppLogger.log(this@CallRecordingService, "MediaRecorder started successfully")
            } catch (e: Exception) {
                AppLogger.log(
                    this@CallRecordingService,
                    "MediaRecorder FAILED to start: ${e.javaClass.simpleName}: ${e.message}"
                )
                stopSelf()
            }
        }
    }

    /** User tapped "Stop Recording", or the call ended. */
    private fun stopRecording(callEnded: Boolean) {
        AppLogger.log(this, "stopRecording called (callEnded=$callEnded, isRecording=$isRecording)")
        if (isRecording) {
            var stopFailed = false
            try {
                recorder?.stop()
                AppLogger.log(
                    this,
                    "Recording stopped. File size: ${outputFile?.length() ?: -1} bytes"
                )
            } catch (e: Exception) {
                // MediaRecorder throws this when stopped almost immediately
                // after starting (too little audio data was captured yet) —
                // the resulting file is broken and unplayable either way.
                AppLogger.log(this, "recorder.stop() FAILED: ${e.javaClass.simpleName}: ${e.message}")
                stopFailed = true
            }
            try {
                recorder?.reset()
                recorder?.release()
            } catch (e: Exception) {
                e.printStackTrace()
            }
            recorder = null
            isRecording = false
            releaseWakeLock()

            if (stopFailed) {
                // Delete the broken file instead of leaving an unplayable
                // ghost recording in the list.
                outputFile?.delete()
            }
        }

        stopForeground(STOP_FOREGROUND_REMOVE)

        if (callEnded) {
            // Call is over entirely — clear the notification.
            val manager = getSystemService(NotificationManager::class.java)
            manager?.cancel(NOTIFICATION_ID)
            stopSelf()
        }
        // If the call is still ongoing and the user manually tapped Stop,
        // we simply leave it stopped — no auto-resume mid-call.
    }

    /**
     * Explicitly declares the foreground service type at call time (not just
     * in the manifest). On Android 14 this is the more reliable way to start
     * a microphone-type foreground service — relying on the manifest alone
     * has, in testing, intermittently thrown a silent SecurityException that
     * aborted the whole function before it could log anything.
     */
    private fun startForegroundCompat(notification: android.app.Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            AppLogger.log(
                this,
                "startForeground FAILED: ${e.javaClass.simpleName}: ${e.message}"
            )
            throw e // re-throw so the outer try/catch in onStartCommand also logs context
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Call Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows while a call is being recorded"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildWaitingNotification(): android.app.Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Call in progress")
            .setContentText("Recording will start shortly…")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun buildRecordingNotification(): android.app.Notification {
        val stopIntent = Intent(this, CallRecordingService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording call")
            .setContentText("Tap to stop")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_btn_speak_now, "Stop Recording", stopPending)
            .build()
    }

    /**
     * Keeps the CPU awake while actively recording, to reduce (not
     * guarantee) the chance of the OS suspending/killing this process
     * mid-recording on aggressive battery-management OEM skins.
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "CallRecorder::RecordingWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L) // safety timeout: auto-release after 30 min max
        }
        AppLogger.log(this, "Wake lock acquired")
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
            AppLogger.log(this, "Wake lock released")
        }
        wakeLock = null
    }

    override fun onDestroy() {
        // Safety net: if this service is being killed while still holding
        // the wake lock, release it so we don't drain the battery further.
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
