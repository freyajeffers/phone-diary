package com.jeffers.phonediary.admin

import android.content.Context

/** Pure proof rule for opening restrictive Device Owner controls. */
object DeviceOwnerGateEvidence {
    fun isSufficient(
        isOwner: Boolean,
        ownerObservedAfterReplacement: Boolean,
        versionCode: Int,
        offboardingPinConfigured: Boolean,
    ): Boolean = isOwner && ownerObservedAfterReplacement && versionCode > 0 && offboardingPinConfigured
}

/**
 * Safety interlock between lifecycle verification and restrictive Device Owner controls.
 *
 * It defaults closed. An operator may open it only after the Phase 1 physical acceptance
 * evidence has been archived; a normal install and a freshly provisioned handset therefore
 * cannot accidentally strand a child behind Phase 2-4 controls.
 */
object DeviceOwnerFeatureGate {
    private const val PREFS = "device_owner_expansion"
    private const val PHASE1_VERIFIED = "phase1_lifecycle_verified"
    private const val OWNER_UPDATE_OBSERVED = "owner_update_observed"
    private const val OWNER_UPDATE_VERSION = "owner_update_version"

    fun isPhase1Verified(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PHASE1_VERIFIED, false)

    fun hasPhase1Evidence(context: Context): Boolean {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return DeviceOwnerGateEvidence.isSufficient(
            isOwner = DeviceOwnerGuard.isOwner(context),
            ownerObservedAfterReplacement = preferences.getBoolean(OWNER_UPDATE_OBSERVED, false),
            versionCode = preferences.getInt(OWNER_UPDATE_VERSION, 0),
            offboardingPinConfigured = DeviceOwnerUnenroller.hasConfiguredPin(context),
        )
    }

    /** Records the Android-observable half of the physical lifecycle gate. */
    fun recordOwnerUpdateEvidence(
        context: Context,
        versionCode: Int,
    ) {
        check(DeviceOwnerGuard.isOwner(context)) { "only the Device Owner may record lifecycle evidence" }
        require(versionCode > 0) { "a positive replacement version is required" }
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(OWNER_UPDATE_OBSERVED, true)
            .putInt(OWNER_UPDATE_VERSION, versionCode)
            .apply()
    }

    fun markPhase1Verified(context: Context) {
        check(DeviceOwnerGuard.isOwner(context)) { "only the Device Owner may open the expansion gate" }
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        check(
            DeviceOwnerGateEvidence.isSufficient(
                isOwner = true,
                ownerObservedAfterReplacement = preferences.getBoolean(OWNER_UPDATE_OBSERVED, false),
                versionCode = preferences.getInt(OWNER_UPDATE_VERSION, 0),
                offboardingPinConfigured = DeviceOwnerUnenroller.hasConfiguredPin(context),
            ),
        ) { "managed replacement and offboarding PIN evidence are required before opening the local gate" }
        preferences.edit().putBoolean(PHASE1_VERIFIED, true).apply()
    }

    fun clear(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
