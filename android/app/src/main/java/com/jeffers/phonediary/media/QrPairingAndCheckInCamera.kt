package com.jeffers.phonediary.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Strictly foreground, user-initiated Camera helper (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-09 / R10-ADV2-09 / R10-ADV8-12):
 * - Parses pairing URIs with exact schemes, hosts, and a single bounded code parameter.
 * - Blocks check-in receipts during an emergency stop and requires a foreground UI token.
 * - Callers MUST hash check-in frames in memory (or strip EXIF and shred `0600` temp files in `finally`).
 */
object QrPairingAndCheckInCamera {
    private val ALLOWED_HTTPS_HOSTS = setOf("portal.freyajeffers.rocks", "phonediary.org")

    fun hasCameraPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun extractPairingCode(qrText: String): String? {
        val uri = runCatching { Uri.parse(qrText.trim()) }.getOrNull() ?: return null
        val text = qrText.trim()
        val schemeOk =
            when (uri.scheme?.lowercase()) {
                "phonediary" -> uri.host == "pair"
                "https" -> uri.host in ALLOWED_HTTPS_HOSTS && uri.path == "/pair"
                else -> false
            } ||
                text.startsWith("phonediary://pair?") ||
                ALLOWED_HTTPS_HOSTS.any { text.startsWith("https://$it/pair?") }
        if (!schemeOk) return null
        val queryCode =
            Regex("[?&]code=([A-Za-z0-9-]+)(?:&|$)")
                .find(text)
                ?.groupValues
                ?.getOrNull(1)
        val code = queryCode?.trim() ?: return null
        return code.takeIf { it.length in 6..64 && it.all { c -> c.isLetterOrDigit() || c == '-' } }
    }

    fun recordUserCheckInPhotoReceipt(
        context: Context,
        sha256Hex: String,
        userInitiatedUiToken: String,
        emergencyStopActive: Boolean = false,
    ): Boolean {
        if (emergencyStopActive || userInitiatedUiToken.isBlank()) return false
        if (!sha256Hex.matches(Regex("^[0-9a-f]{64}$"))) return false
        val now = Instant.now().toString()
        CaptureLog.forContext(context).record("CHECK_IN_PHOTO", "User-initiated check-in photo recorded")
        EventStore(context).append(
            DeviceEvent(
                eventId = UUID.randomUUID().toString(),
                eventType = "USER_CHECK_IN_PHOTO",
                observedAt = now,
                recordedAt = now,
                payload =
                    buildJsonObject {
                        put("initiated_by", "user_foreground")
                        put("sha256", sha256Hex)
                    },
            ),
        )
        return true
    }
}
