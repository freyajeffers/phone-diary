package com.jeffers.phonediary.screens

import android.content.pm.PackageManager
import com.jeffers.phonediary.data.ManagedDevicePolicy
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal fun formatYesNo(value: Boolean): String = if (value) "Yes" else "No"

internal fun formatLocalDateTime(
    epochMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale)
    return Instant.ofEpochMilli(epochMillis).atZone(zone).format(formatter)
}

internal fun formatIsoTimestamp(
    iso: String,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val trimmed = iso.trim()
    if (trimmed.isEmpty()) return "unknown time"
    val instant =
        runCatching { Instant.parse(trimmed) }
            .recoverCatching { OffsetDateTime.parse(trimmed).toInstant() }
            .getOrNull()
            ?: return trimmed
    return formatLocalDateTime(instant.toEpochMilli(), zone, locale)
}

internal fun humanPackageName(packageName: String): String {
    val trimmed = packageName.trim()
    if (trimmed.isEmpty()) return "Unknown app"
    val tail = trimmed.split('.').lastOrNull { it.isNotBlank() }.orEmpty()
    val tidy = tail.replace(Regex("[_-]+"), " ").trim()
    return if (tidy.isNotEmpty()) {
        tidy.replaceFirstChar { it.titlecase(Locale.getDefault()) }
    } else {
        trimmed
    }
}

internal fun resolvePackageLabel(
    packageManager: PackageManager?,
    packageName: String,
): String {
    if (packageManager == null) return humanPackageName(packageName)
    return runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        val label = packageManager.getApplicationLabel(info).toString().trim()
        label.ifBlank { humanPackageName(packageName) }
    }.getOrElse { humanPackageName(packageName) }
}

internal fun formatHardeningProfile(profile: ManagedDevicePolicy.HardeningProfile?): String =
    when (profile) {
        ManagedDevicePolicy.HardeningProfile.DEV -> "Developer"
        ManagedDevicePolicy.HardeningProfile.STANDARD -> "Standard"
        ManagedDevicePolicy.HardeningProfile.STRICT -> "Strict"
        null -> "Not set"
    }

internal fun formatProofCategory(category: String): String =
    when (category.trim().lowercase(Locale.US)) {
        "diary" -> "Diary"
        "export" -> "Diary export"
        "audit" -> "Activity log"
        "files", "file_system" -> "File details"
        "usage" -> "App usage"
        "screen" -> "Screen activity"
        "screen_text" -> "Screen text"
        "notifications" -> "Notification activity"
        "notification_text" -> "Notification text"
        "location" -> "Location"
        "location_coarse" -> "Approximate location"
        "location_precise" -> "Precise location"
        "sms_metadata" -> "Text message activity"
        "sms_text" -> "Text message content"
        "call_log" -> "Call history"
        "records" -> "Records"
        else -> humanizeToken(category, "Records")
    }

internal fun formatPendingCosignAction(action: String): String =
    when (action.trim().lowercase(Locale.US)) {
        "delete_family" -> "deleting the family account"
        "reset_device" -> "resetting this phone"
        "unenroll_device_owner" -> "stopping management on this phone"
        "publish_policy" -> "updating the family rules"
        else -> humanizeToken(action, "a family action").lowercase(Locale.getDefault())
    }

private fun humanizeToken(
    raw: String,
    fallback: String,
): String {
    val tidy = raw.trim().replace(Regex("[_-]+"), " ").replace(Regex("\\s+"), " ")
    return if (tidy.isNotEmpty()) {
        tidy.replaceFirstChar { it.titlecase(Locale.getDefault()) }
    } else {
        fallback
    }
}
