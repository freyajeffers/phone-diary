package com.jeffers.phonediary.device

import android.content.Context
import android.os.Build
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerStatusReader
import java.util.Locale
import java.util.TimeZone

/**
 * What this phone is — the same class of information as a User-Agent.
 *
 * A parent looking at "Freya phone" needs to confirm they are looking at the
 * right phone, and "today" is meaningless without the device's locale and
 * timezone. None of this is content: it is hardware, OS, and display.
 *
 * Deliberately absent: IMEI, serial numbers, advertising ID, account names.
 * Identifiers that outlive the install are how a "phone diary" becomes a tracking
 * product, and nothing here needs one.
 */
object DeviceInfo {
    fun collect(context: Context): Map<String, String> {
        val metrics = context.resources.displayMetrics
        val ownerStatus =
            if (DeviceOwnerGuard.isOwner(context)) {
                runCatching { DeviceOwnerStatusReader.read(context) }.getOrNull()
            } else {
                null
            }

        return buildMap {
            put("manufacturer", Build.MANUFACTURER.orEmpty())
            put("model", Build.MODEL.orEmpty())
            put("device", Build.DEVICE.orEmpty())
            put("product", Build.PRODUCT.orEmpty())
            put("brand", Build.BRAND.orEmpty())
            put("hardware", Build.HARDWARE.orEmpty())
            put("sdk_int", Build.VERSION.SDK_INT.toString())
            put("release", Build.VERSION.RELEASE.orEmpty())
            put("security_patch", Build.VERSION.SECURITY_PATCH.orEmpty())
            put("locale", Locale.getDefault().toLanguageTag())
            put("timezone", TimeZone.getDefault().id)
            put("screen_width_px", metrics.widthPixels.toString())
            put("screen_height_px", metrics.heightPixels.toString())
            put("density_dpi", metrics.densityDpi.toString())
            put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            put("app_version", BuildConfig.VERSION_NAME)
            // Whether this phone is managed by the app itself. Not content, and not a
            // capability claim: the portal needs it to tell a parent whether the switch
            // they are looking at can be put back by the app or only by a person.
            put("device_owner", DeviceOwnerGuard.isOwner(context).toString())
            ownerStatus?.let { status ->
                put("device_owner_hardening_profile", status.hardeningProfile?.name?.lowercase() ?: "unknown")
                put("device_owner_affiliation_verified", status.affiliationVerified.toString())
                put("device_owner_affiliation_ids", status.affiliationIds.sorted().joinToString(","))
                put("device_owner_expected_affiliation_id", status.expectedAffiliationId.orEmpty())
                put("device_owner_restrictions", status.restrictions.joinToString(","))
                put(
                    "device_owner_update_outcome",
                    status.updateStatus
                        .outcome
                        .name
                        .lowercase(),
                )
                put("device_owner_update_checked_at", status.updateStatus.checkedAtEpochMillis.toString())
                put("device_owner_update_candidate_version", status.updateStatus.versionCode.toString())
            }
        }.filterValues { it.isNotBlank() }
    }
}
