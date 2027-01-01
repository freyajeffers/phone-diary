package com.jeffers.phonediary.guard

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.ScreenScreenshotStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor

internal data class CapturedScreenshotMeta(
    val objectPath: String,
    val width: Int,
    val height: Int,
    val sha256: String,
)

/**
 * Captures one low-resolution WebP still screenshot via
 * [AccessibilityService.takeScreenshot] (API 30+), downscales it to at most
 * 480 px wide, compresses at quality 55, and stores it in [ScreenScreenshotStore].
 *
 * Fails closed (returns null to [onResult]) on FLAG_SECURE windows, Android's
 * built-in screenshot rate limit, missing enrollment, or unsupported API levels
 * so the structural snapshot and text event still record normally.
 */
internal object ScreenScreenshotCapturer {
    private fun isSafeSingleAppForeground(
        service: AccessibilityService,
        expectedPackage: String,
    ): Boolean {
        val appWindows =
            runCatching {
                service.windows.orEmpty().count { w ->
                    w.type == AccessibilityWindowInfo.TYPE_APPLICATION
                }
            }.getOrDefault(0)
        if (appWindows > 1) return false
        val activePkg = runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return activePkg == expectedPackage
    }

    fun captureAsync(
        service: AccessibilityService,
        executor: Executor,
        eventId: String,
        expectedPackage: String,
        onResult: (CapturedScreenshotMeta?) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        if (!isSafeSingleAppForeground(service, expectedPackage)) {
            onResult(null)
            return
        }
        val enrollment = runCatching { DeviceStore(service.applicationContext).load() }.getOrNull()
        val objectPath =
            enrollment?.let {
                ScreenScreenshotStore.storageObjectPath(it.familyId, it.deviceId, eventId)
            }
        if (objectPath == null) {
            onResult(null)
            return
        }
        runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        if (!isSafeSingleAppForeground(service, expectedPackage)) {
                            runCatching { screenshot.hardwareBuffer.close() }
                            onResult(null)
                            return
                        }
                        val meta =
                            runCatching {
                                encodeAndStore(service, eventId, objectPath, screenshot)
                            }.getOrNull()
                        onResult(meta)
                    }

                    override fun onFailure(errorCode: Int) {
                        onResult(null)
                    }
                },
            )
        }.onFailure { onResult(null) }
    }

    private fun encodeAndStore(
        service: AccessibilityService,
        eventId: String,
        objectPath: String,
        result: AccessibilityService.ScreenshotResult,
    ): CapturedScreenshotMeta? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val buffer = result.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        var softwareBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        return try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            val (targetW, targetH) =
                ScreenScreenshotStore.scaledDimensions(
                    softwareBitmap.width,
                    softwareBitmap.height,
                )
            scaledBitmap =
                if (targetW == softwareBitmap.width && targetH == softwareBitmap.height) {
                    softwareBitmap
                } else {
                    Bitmap.createScaledBitmap(softwareBitmap, targetW, targetH, true)
                }
            val output = ByteArrayOutputStream()
            val ok =
                scaledBitmap.compress(
                    Bitmap.CompressFormat.WEBP_LOSSY,
                    ScreenScreenshotStore.WEBP_QUALITY,
                    output,
                )
            if (!ok) return null
            val stored =
                ScreenScreenshotStore(service.applicationContext).save(
                    eventId = eventId,
                    webpBytes = output.toByteArray(),
                    width = targetW,
                    height = targetH,
                ) ?: return null
            CapturedScreenshotMeta(
                objectPath = objectPath,
                width = stored.width,
                height = stored.height,
                sha256 = stored.sha256,
            )
        } finally {
            if (scaledBitmap != null && scaledBitmap !== softwareBitmap) scaledBitmap.recycle()
            softwareBitmap?.recycle()
            hardwareBitmap?.recycle()
            buffer.close()
        }
    }
}
