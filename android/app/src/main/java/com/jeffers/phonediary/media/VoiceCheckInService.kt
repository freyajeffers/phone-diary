package com.jeffers.phonediary.media

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground, visibly-notified user-initiated voice note / SOS audio clip service (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-08 / R10-ADV2-05 / R10-ADV2-09 / R10-ADV8-12):
 * - Requires an ephemeral in-process [UserInitiatedUiToken] minted only by foreground Activity tap handlers.
 * - Hard-blocked while `EMERGENCY_STOP_COLLECTION` is active; double-start guarded by [isRecording].
 * - Notification uses `VISIBILITY_PRIVATE` with generic `publicVersion` (no lock-screen leak).
 * - Stream-hashes the audio and deletes plaintext in `finally`; sweeps orphaned files.
 */
class VoiceCheckInService : Service() {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private val isRecording = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "pd-voice-checkin").apply { isDaemon = true }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        sweepOrphanedAudio(this)
        when (intent?.action) {
            ACTION_START -> {
                val token = intent.getStringExtra(EXTRA_UI_TOKEN)
                val emergencyStopExtra = intent.getBooleanExtra(EXTRA_EMERGENCY_STOP, false)
                if (emergencyStopExtra) {
                    stopSelf()
                } else {
                    val appContext = applicationContext
                    runCatching {
                        workerExecutor.execute {
                            val gateOpen = runCatching { CollectionGateStore.isOpen(appContext) }.getOrDefault(false)
                            mainHandler.post {
                                if (gateOpen && consumeUiToken(token)) {
                                    startRecording()
                                } else {
                                    stopSelf()
                                }
                            }
                        }
                    }.onFailure { stopSelf() }
                }
            }
            ACTION_STOP -> stopAndFinalize()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { recorder?.release() }
        recorder = null
        outputFile?.delete()
        outputFile = null
        isRecording.set(false)
        workerExecutor.shutdown()
        runCatching { workerExecutor.awaitTermination(1_500L, TimeUnit.MILLISECONDS) }
        sweepOrphanedAudio(this)
        super.onDestroy()
    }

    private fun startRecording() {
        if (!isRecording.compareAndSet(false, true)) return
        val hasPermission =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            isRecording.set(false)
            stopSelf()
            return
        }
        ensureChannel()
        val publicNotif =
            Notification
                .Builder(this, CHANNEL_ID)
                .setContentTitle("Phone Diary")
                .setContentText("Active status")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build()
        val notification =
            Notification
                .Builder(this, CHANNEL_ID)
                .setContentTitle("Phone Diary — Recording Voice Note")
                .setContentText("Microphone is active (user-initiated, max 60s).")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotif)
                .setOngoing(true)
                .build()

        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        val out = File(noBackupFilesDir, "voice-note-${System.currentTimeMillis()}.m4a")
        outputFile = out
        recorder =
            MediaRecorder(this).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(64_000)
                setAudioSamplingRate(44_100)
                setMaxDuration(60_000)
                setOutputFile(out.absolutePath)
                setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        stopAndFinalize()
                    }
                }
                prepare()
                start()
            }
    }

    private fun stopAndFinalize() {
        if (!isRecording.compareAndSet(true, false)) return
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null

        val file = outputFile
        outputFile = null
        val appContext = applicationContext
        val scheduled =
            runCatching {
                workerExecutor.execute {
                    try {
                        finalizeVoiceFile(appContext, file)
                    } finally {
                        file?.delete()
                        mainHandler.post {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
                true
            }.getOrDefault(false)
        if (!scheduled) {
            file?.delete()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun finalizeVoiceFile(
        context: Context,
        file: File?,
    ) {
        if (file == null || !file.exists() || file.length() <= 0) return
        val md = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), md).use { dis ->
            val buf = ByteArray(8192)
            while (dis.read(buf) != -1) { /* stream hash */ }
        }
        val sha256 = md.digest().joinToString("") { "%02x".format(it) }
        val bytes = file.length()
        val now = Instant.now().toString()
        CaptureLog.forContext(context).record("VOICE_NOTE", "User-initiated voice note recorded")
        EventStore(context).append(
            DeviceEvent(
                eventId = UUID.randomUUID().toString(),
                eventType = "USER_VOICE_NOTE",
                observedAt = now,
                recordedAt = now,
                payload =
                    buildJsonObject {
                        put("initiated_by", "user_foreground")
                        put("sha256", sha256)
                        put("bytes", bytes)
                    },
            ),
        )
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Voice Notes", NotificationManager.IMPORTANCE_LOW).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
    }

    companion object {
        const val ACTION_START = "com.jeffers.phonediary.action.VOICE_START"
        const val ACTION_STOP = "com.jeffers.phonediary.action.VOICE_STOP"
        const val EXTRA_UI_TOKEN = "extra_ui_token"
        const val EXTRA_EMERGENCY_STOP = "extra_emergency_stop"
        private const val CHANNEL_ID = "pd_voice_note"
        private const val NOTIFICATION_ID = 4102
        private val pendingUiToken = AtomicReference<String?>(null)

        /** Minted strictly by an interactive foreground Activity tap handler (R10-ADV8-12). */
        fun mintUiToken(): String = UUID.randomUUID().toString().also { pendingUiToken.set(it) }

        private fun consumeUiToken(token: String?): Boolean {
            val present = !token.isNullOrBlank()
            return present && pendingUiToken.compareAndSet(token, null)
        }

        fun sweepOrphanedAudio(context: Context) {
            context.noBackupFilesDir
                ?.listFiles { f -> f.name.startsWith("voice-note-") && f.name.endsWith(".m4a") }
                ?.forEach { runCatching { it.delete() } }
        }

        fun hasAudioPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
    }
}
