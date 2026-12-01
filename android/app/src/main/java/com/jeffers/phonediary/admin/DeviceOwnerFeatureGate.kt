package com.jeffers.phonediary.admin

import android.content.Context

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

    fun isPhase1Verified(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PHASE1_VERIFIED, false)

    fun markPhase1Verified(context: Context) {
        check(DeviceOwnerGuard.isOwner(context)) { "only the Device Owner may open the expansion gate" }
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PHASE1_VERIFIED, true)
            .apply()
    }

    fun clear(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
