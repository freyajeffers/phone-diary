package com.jeffers.phonediary.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.jeffers.phonediary.MainActivity
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.CollectionGateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import javax.crypto.SecretKey

/**
 * Runtime providers are installed by the phone integration when hardware and auth are ready.
 *
 * [killSwitchOn] defaults to the collection gate's answer, so an emergency stop halts media
 * capture even when nothing wired the runtime: the switch is read from the same record every
 * other collector reads (R9-SM-01, R10-ADV8-12). A caller that installs its own switch replaces
 * it, and [emergencyKillSwitch] is the composition it should keep.
 */
object MediaCaptureRuntime {
    var backend: MediaCaptureBackend? = null
    var uploader: MediaArtifactUploader? = null
    var encryptionKey: SecretKey? = null
    var recorder: MediaArtifactRecorder? = null

    /**
     * The application the default switch reads through.
     *
     * A `var` rather than a constructor argument because this object is a static seam the
     * service fills in at start; a unit test that never sets it gets a closed switch, which is
     * the safe direction for a test that forgot.
     */
    var context: Context? = null

    /** The stop switch: closed unless the collection record says collection may run. */
    var killSwitchOn: () -> Boolean = {
        val app = context
        if (app == null) {
            true
        } else {
            !CollectionGateStore.isOpen(app)
        }
    }

    /**
     * The switch a caller that supplies its own should keep: its own condition, or the
     * collection gate, whichever says stop.
     */
    fun emergencyKillSwitch(own: () -> Boolean): () -> Boolean = { own() || killSwitchOn() }
}

/**
 * Visible, child-initiated foreground boundary for Release 0.3 media capture.
 *
 * No request is accepted from an implicit start: callers must include the explicit child-tap
 * extra. The service is intentionally unusable until the runtime installs the authenticated
 * backend and uploader, so a partially configured build cannot record locally or upload to an
 * arbitrary path.
 */
class MediaCaptureForegroundService :
    Service(),
    LifecycleOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        createChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val request = requestFrom(intent)
        if (intent?.getBooleanExtra(EXTRA_CHILD_TAP, false) != true || request == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // The emergency stop is checked before the foreground notice is even posted: a capture
        // that a stop is supposed to halt must not start showing itself as active first.
        if (MediaCaptureRuntime.killSwitchOn()) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        startForeground(
            NOTIFICATION_ID,
            notification(request.kind),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
        val uploader = MediaCaptureRuntime.uploader
        val key = MediaCaptureRuntime.encryptionKey
        if (uploader == null || key == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val backend =
            MediaCaptureRuntime.backend ?: AndroidMediaCaptureBackend(this, this).also {
                MediaCaptureRuntime.backend = it
            }
        scope.launch {
            val controller =
                MediaCaptureController(
                    backend = backend,
                    uploader = uploader,
                    encryptionKey = key,
                    recorder = MediaCaptureRuntime.recorder,
                )
            controller.capture(
                request = request,
                collectionConsented = intent.getBooleanExtra(EXTRA_COLLECTION_CONSENTED, false),
                killSwitchOn = MediaCaptureRuntime.killSwitchOn,
                projectionConsent = intent.getParcelableExtra(EXTRA_PROJECTION_CONSENT, Intent::class.java),
                workDir = File(cacheDir, "media_capture"),
            )
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun requestFrom(intent: Intent?): MediaCaptureGuard.Request? {
        if (intent == null) return null
        val kind = MediaCaptureGuard.kindFromWire(intent.getStringExtra(EXTRA_KIND)) ?: return null
        return MediaCaptureGuard.Request(
            id = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty(),
            kind = kind,
            requestedAtMillis = intent.getLongExtra(EXTRA_REQUESTED_AT, 0L),
            expiresAtMillis = intent.getLongExtra(EXTRA_EXPIRES_AT, 0L),
            nonce = intent.getStringExtra(EXTRA_NONCE).orEmpty(),
        )
    }

    private fun notification(kind: MediaCaptureGuard.Kind): Notification =
        NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Child-approved ${kind.name.lowercase()} capture is active")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            ).build()

    private fun createChannel() {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Child-approved media capture",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    companion object {
        const val EXTRA_CHILD_TAP = "child_tap"
        const val EXTRA_COLLECTION_CONSENTED = "collection_consented"
        const val EXTRA_KIND = "kind"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_REQUESTED_AT = "requested_at_millis"
        const val EXTRA_EXPIRES_AT = "expires_at_millis"
        const val EXTRA_NONCE = "nonce"
        const val EXTRA_PROJECTION_CONSENT = "projection_consent"
        private const val CHANNEL_ID = "media_capture"
        private const val NOTIFICATION_ID = 0x4D43
    }
}
