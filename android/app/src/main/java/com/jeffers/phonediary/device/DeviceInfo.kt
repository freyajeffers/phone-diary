package com.jeffers.phonediary.device

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerStatusReader
import com.jeffers.phonediary.data.ApkDigest
import java.util.Locale

/**
 * What this phone is — the same class of information as a User-Agent.
 *
 * A parent looking at "Freya phone" needs to confirm they are looking at the
 * right phone, and "today" is meaningless without the device's locale.
 * The timezone travels on the signed sync heartbeat instead (R7-04), never in
 * this unsigned metadata bag. None of this is content: it is hardware, OS, and display.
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
            // What kind of device this is, from the form factor down to what backs the
            // Keystore. Reported beside the phone's identity because a parent deciding
            // whether a limit can hold needs to know they are looking at a tablet with no
            // SIM, or at a shared tablet where a second profile is outside the policy.
            putAll(DeviceCapabilities.read(context).asInfo())
            // The last window the app drew in, not a live reading: the posture can only be
            // seen from an activity, and this runs from a worker. The timestamp is what
            // stops a Wednesday posture being read as a fact about Saturday.
            val posture = FoldPostureStore(context)
            put("fold_posture", posture.posture().wireValue)
            posture.observedAtEpochMillis().takeIf { it > 0L }?.let {
                put("fold_posture_at", it.toString())
            }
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
            put("screen_width_px", metrics.widthPixels.toString())
            put("screen_height_px", metrics.heightPixels.toString())
            put("density_dpi", metrics.densityDpi.toString())
            put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            put("app_version", BuildConfig.VERSION_NAME)
            // The SHA-256 of the APK this process is actually running (W12-02G, link 6):
            // the portal and offline verifiers compare it with the parent-pinned gate.
            runCatching { java.io.File(context.applicationInfo.sourceDir) }.getOrNull()?.let { apk ->
                ApkDigest.sha256(apk)?.let { put("apk_sha256", it) }
            }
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
            // The one reading that decides whether the server's silence alert speaks: a
            // phone that said it was about to die should not page a parent six hours
            // later. Absent when the platform will not say, which is "no reason to
            // stay quiet" — never a manufactured 100.
            batteryPercent(context)?.let { put("battery_pct", it) }
            // R4-02: why a phone can be silent without being dead. `UNKNOWN` is omitted rather
            // than reported as `false`, because "Android may stop us" is a claim the platform
            // has not made.
            val standing = BatteryOptimization.read(context)
            if (standing != BatteryStanding.UNKNOWN) {
                put("battery_unrestricted", (standing == BatteryStanding.UNRESTRICTED).toString())
            }
            put("standby_bucket", BatteryOptimization.readStandbyBucket(context))
        }.filterValues { it.isNotBlank() }
    }

    /**
     * The battery percentage the phone would show, or null when it cannot be read.
     *
     * A sticky broadcast is the only way to ask this without registering a receiver that
     * then has to be unregistered: `registerReceiver(null, …)` returns the current value
     * and nothing stays registered afterwards.
     */
    fun batteryPercent(context: Context): String? {
        val status =
            runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull() ?: return null
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return batteryPercent(level, scale)
    }

    /**
     * The arithmetic on its own, so it can be tested without a platform.
     *
     * Android reports a level against a scale that is usually 0..100 and has been 0..255
     * on some OEM builds; a level outside the scale is a reading to discard rather than
     * one to clamp, because a wrong percentage either hides a real silence or pages a
     * parent about a phone that never went quiet.
     */
    fun batteryPercent(
        level: Int,
        scale: Int,
    ): String? {
        if (scale <= 0 || level < 0 || level > scale) return null
        return ((level * 100) / scale).toString()
    }
}
