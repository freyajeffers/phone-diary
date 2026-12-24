package com.jeffers.phonediary.media

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.DisplayMetrics
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The real Android sensor backend. It owns no policy decisions: the controller owns the deadline,
 * consent and encryption, while this class only starts/stops the platform capture primitives.
 */
class AndroidMediaCaptureBackend(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
) : MediaCaptureBackend {
    private val executor: Executor = context.mainExecutor
    private var recording: Recording? = null
    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null

    @Volatile private var aborted = false

    override suspend fun capture(
        kind: MediaCaptureGuard.Kind,
        output: File,
        projectionConsent: Intent?,
        deadlineMillis: Long,
    ) {
        aborted = false
        when (kind) {
            MediaCaptureGuard.Kind.PHOTO -> capturePhoto(output)
            MediaCaptureGuard.Kind.VIDEO -> captureVideo(output)
            MediaCaptureGuard.Kind.AUDIO -> captureAudio(output, deadlineMillis)
            MediaCaptureGuard.Kind.SCREENSHOT -> captureScreenshot(output, projectionConsent)
        }
    }

    override fun abort() {
        aborted = true
        runCatching { recording?.stop() }
        recording = null
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
    }

    private suspend fun provider(): ProcessCameraProvider =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener(
                    {
                        runCatching { continuation.resume(future.get()) }
                            .onFailure(continuation::resumeWithException)
                    },
                    executor,
                )
                continuation.invokeOnCancellation { future.cancel(true) }
            }
        }

    private suspend fun capturePhoto(output: File) {
        val provider = provider()
        val capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
        withContext(Dispatchers.Main) {
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, capture)
        }
        try {
            suspendCancellableCoroutine { continuation ->
                val options = ImageCapture.OutputFileOptions.Builder(output).build()
                capture.takePicture(
                    options,
                    executor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                            if (aborted) continuation.cancel() else continuation.resume(Unit)
                        }

                        override fun onError(exception: ImageCaptureException) {
                            continuation.resumeWithException(exception)
                        }
                    },
                )
            }
        } finally {
            withContext(Dispatchers.Main) { provider.unbindAll() }
        }
    }

    private suspend fun captureVideo(output: File) {
        val provider = provider()
        val video =
            VideoCapture.withOutput(
                Recorder
                    .Builder()
                    .setQualitySelector(QualitySelector.from(Quality.HD))
                    .build(),
            )
        withContext(Dispatchers.Main) {
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, video)
        }
        try {
            suspendCancellableCoroutine { continuation ->
                val pending: PendingRecording =
                    video.output.prepareRecording(context, FileOutputOptions.Builder(output).build())
                recording =
                    pending.start(executor) { event ->
                        if (event is VideoRecordEvent.Finalize) {
                            recording = null
                            if (event.error == VideoRecordEvent.Finalize.ERROR_NONE) {
                                continuation.resume(Unit)
                            } else {
                                continuation.resumeWithException(
                                    IllegalStateException("video finalize error ${event.error}"),
                                )
                            }
                        }
                    }
                continuation.invokeOnCancellation { abort() }
            }
        } finally {
            recording?.stop()
            recording = null
            withContext(Dispatchers.Main) { provider.unbindAll() }
        }
    }

    private suspend fun captureAudio(
        output: File,
        deadlineMillis: Long,
    ) {
        val mediaRecorder = MediaRecorder(context)
        recorder = mediaRecorder
        try {
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mediaRecorder.setOutputFile(output.absolutePath)
            mediaRecorder.prepare()
            mediaRecorder.start()
            while (!aborted && System.currentTimeMillis() < deadlineMillis) delay(25)
        } finally {
            runCatching { mediaRecorder.stop() }
            mediaRecorder.release()
            recorder = null
        }
    }

    private suspend fun captureScreenshot(
        output: File,
        consent: Intent?,
    ) {
        requireNotNull(consent) { "media_projection_consent_missing" }
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        val mediaProjection =
            requireNotNull(manager.getMediaProjection(-1, consent)) {
                "media_projection_unavailable"
            }
        projection = mediaProjection
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.display.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val reader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)
        imageReader = reader
        try {
            val image =
                suspendCancellableCoroutine<android.media.Image> { continuation ->
                    reader.setOnImageAvailableListener(
                        { source -> source.acquireLatestImage()?.let(continuation::resume) },
                        android.os.Handler(context.mainLooper),
                    )
                    mediaProjection.createVirtualDisplay(
                        "PhoneDiaryCapture",
                        width,
                        height,
                        metrics.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        reader.surface,
                        null,
                        null,
                    )
                    continuation.invokeOnCancellation { abort() }
                }
            image.use {
                val plane = it.planes.first()
                val bitmap =
                    android.graphics.Bitmap.createBitmap(
                        width,
                        height,
                        android.graphics.Bitmap.Config.ARGB_8888,
                    )
                bitmap.copyPixelsFromBuffer(plane.buffer as ByteBuffer)
                output.outputStream().use { stream ->
                    bitmap.compress(
                        android.graphics.Bitmap.CompressFormat.PNG,
                        100,
                        stream,
                    )
                }
                bitmap.recycle()
            }
        } finally {
            reader.close()
            imageReader = null
            mediaProjection.stop()
            projection = null
        }
    }
}
