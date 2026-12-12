package com.jeffers.phonediary.media

import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Platform boundary for the hardware-specific capture implementations. */
interface MediaCaptureBackend {
    suspend fun capture(
        kind: MediaCaptureGuard.Kind,
        output: File,
        projectionConsent: Intent?,
        deadlineMillis: Long,
    )

    /** Interrupts the active sensor operation; implementations must be idempotent. */
    fun abort() = Unit
}

/** Platform boundary for the authenticated private `media` bucket upload. */
interface MediaArtifactUploader {
    suspend fun upload(
        encryptedFile: File,
        contentType: String,
    ): String
}

/** The authenticated device RPC written only after the bucket upload succeeds. */
fun interface MediaArtifactRecorder {
    suspend fun record(
        requestId: String,
        receipt: MediaCaptureGuard.Receipt,
    )
}

data class MediaCaptureReceipt(
    val storagePath: String,
    val receipt: MediaCaptureGuard.Receipt,
)

/**
 * Coordinates a single, already-approved child capture.
 *
 * Hardware implementations are deliberately injected: this keeps encryption, cutoff and gate
 * ordering testable, while CameraX/MediaRecorder/MediaProjection remain a handset concern. The
 * backend must stop at [deadlineMillis]; the controller never turns an overrun into a shorter
 * receipt.
 */
class MediaCaptureController(
    private val backend: MediaCaptureBackend,
    private val uploader: MediaArtifactUploader,
    private val encryptionKey: SecretKey,
    private val recorder: MediaArtifactRecorder? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun capture(
        request: MediaCaptureGuard.Request,
        collectionConsented: Boolean,
        killSwitchOn: () -> Boolean,
        projectionConsent: Intent? = null,
        workDir: File,
    ): Result<MediaCaptureReceipt> =
        withContext(Dispatchers.IO) {
            val decision =
                MediaCaptureGuard.decide(
                    request = request,
                    nowMillis = nowMillis(),
                    killSwitchOn = killSwitchOn(),
                    collectionConsented = collectionConsented,
                    mediaProjectionConsent = projectionConsent != null,
                )
            if (decision !is MediaCaptureGuard.Decision.Allow) {
                return@withContext Result.failure(IllegalStateException(decision.toString()))
            }

            workDir.mkdirs()
            val startedAt = nowMillis()
            val plain = File.createTempFile("capture-", ".raw", workDir)
            val encrypted = File.createTempFile("capture-", ".enc", workDir)
            try {
                val stop =
                    captureWithWatchdog(
                        backend = backend,
                        kind = request.kind,
                        output = plain,
                        projectionConsent = projectionConsent,
                        startedAt = startedAt,
                        killSwitchOn = killSwitchOn,
                    )
                if (stop != null) {
                    if (stop.reason == "kill_switch_on") {
                        check(
                            stop.switchAt != null &&
                                MediaCaptureGuard.abortedWithinBudget(stop.switchAt, stop.stoppedAt),
                        ) {
                            "kill_switch_abort_outside_budget"
                        }
                    }
                    return@withContext Result.failure(IllegalStateException(stop.reason))
                }
                encrypt(plain, encrypted)
                val stoppedAt = nowMillis()
                val digest = sha256(encrypted)
                val receipt =
                    MediaCaptureGuard.receiptFor(
                        request = request,
                        startedAtMillis = startedAt,
                        stoppedAtMillis = stoppedAt,
                        byteSize = encrypted.length(),
                        sha256 = digest,
                    ) ?: return@withContext Result.failure(IllegalStateException("invalid_capture"))
                val path = uploader.upload(encrypted, contentType(request.kind))
                recorder?.record(request.id, receipt)
                Result.success(MediaCaptureReceipt(path, receipt))
            } finally {
                // The clear recording and its encrypted staging copy must not survive an upload
                // attempt. The bucket is the only durable copy; a failed upload is not recoverable
                // from this process.
                plain.delete()
                encrypted.delete()
            }
        }

    private data class CaptureStop(
        val reason: String,
        val switchAt: Long?,
        val stoppedAt: Long,
    )

    private suspend fun captureWithWatchdog(
        backend: MediaCaptureBackend,
        kind: MediaCaptureGuard.Kind,
        output: File,
        projectionConsent: Intent?,
        startedAt: Long,
        killSwitchOn: () -> Boolean,
    ): CaptureStop? =
        coroutineScope {
            var stop: CaptureStop? = null
            val watchdog: Job =
                launch {
                    while (true) {
                        delay(WATCHDOG_INTERVAL_MILLIS)
                        val now = nowMillis()
                        when {
                            killSwitchOn() -> {
                                stop = CaptureStop("kill_switch_on", now, now)
                                backend.abort()
                                return@launch
                            }
                            MediaCaptureGuard.shouldStop(now - startedAt) -> {
                                stop = CaptureStop("capture_deadline", null, now)
                                backend.abort()
                                return@launch
                            }
                        }
                    }
                }
            try {
                withTimeout(
                    MediaCaptureGuard.MAX_CAPTURE_MILLIS +
                        MediaCaptureGuard.KILL_SWITCH_BUDGET_MILLIS,
                ) {
                    backend.capture(
                        kind = kind,
                        output = output,
                        projectionConsent = projectionConsent,
                        deadlineMillis = MediaCaptureGuard.deadlineMillis(startedAt),
                    )
                }
            } catch (_: TimeoutCancellationException) {
                backend.abort()
                stop = stop ?: CaptureStop("capture_deadline", null, nowMillis())
            } finally {
                watchdog.cancel()
            }
            stop
        }

    private fun encrypt(
        input: File,
        output: File,
    ) {
        val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, GCMParameterSpec(128, iv))
        output.outputStream().use { stream ->
            stream.write(iv)
            cipher.doFinal(input.readBytes()).also(stream::write)
        }
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") {
            "%02x".format(it)
        }

    private fun contentType(kind: MediaCaptureGuard.Kind): String =
        when (kind) {
            MediaCaptureGuard.Kind.PHOTO -> "image/jpeg"
            MediaCaptureGuard.Kind.SCREENSHOT -> "image/png"
            MediaCaptureGuard.Kind.AUDIO -> "audio/mp4"
            MediaCaptureGuard.Kind.VIDEO -> "video/mp4"
        }

    private companion object {
        const val WATCHDOG_INTERVAL_MILLIS: Long = 25
    }
}
