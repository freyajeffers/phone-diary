package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import com.jeffers.phonediary.data.PolicyStore

/**
 * When the user-space device admin is worth offering, and how it is asked for.
 *
 * The decision is three facts and no policy: a Device Owner already blocks removal, an active
 * admin is a question already answered, and a phone with no rules yet has nothing to protect.
 * Keeping it as a pure function matters because the offer is the one control in this app that
 * asks an ordinary install for device-admin rights, and the conditions under which that is
 * *not* asked are the part a regression would quietly remove.
 */
object UserSpaceAdminOffer {
    /**
     * The three facts a report needs, read once so the offer and the report cannot
     * disagree about the phone they describe.
     *
     * Ownership is not a grant and is not a state the portal gates on: it travels in
     * `devices.info` too. This is the same fact read from the same place the offer uses,
     * so a report can never say "not a device owner" while the offer would refuse one.
     */
    data class Facts(
        val isDeviceOwner: Boolean,
        val adminActive: Boolean,
        val hasPublishedPolicy: Boolean,
    )

    fun read(context: Context): Facts =
        Facts(
            isDeviceOwner = DeviceOwnerGuard.isOwner(context),
            adminActive = adminActive(context),
            hasPublishedPolicy = hasPolicy(context),
        )

    /**
     * The sentence Android shows on its own confirmation screen.
     *
     * The system dialog lists no policies for this receiver — there are none — so without a
     * sentence that says what the admin does, the request reads as a generic permission grab.
     */
    const val EXPLANATION: String =
        "Android will ask before Phone Diary is removed or switched off. This does not change " +
            "what the phone records and does not stop anyone using the phone."

    fun shouldOffer(
        isDeviceOwner: Boolean,
        adminActive: Boolean,
        hasPolicy: Boolean,
    ): Boolean = hasPolicy && !isDeviceOwner && !adminActive

    fun shouldOffer(context: Context): Boolean {
        val facts = read(context)
        return shouldOffer(
            isDeviceOwner = facts.isDeviceOwner,
            adminActive = facts.adminActive,
            hasPolicy = facts.hasPublishedPolicy,
        )
    }

    fun adminActive(context: Context): Boolean = UserSpaceAdminState.read(context)

    private fun hasPolicy(context: Context): Boolean {
        val published = runCatching { PolicyStore(context).load() != null }.getOrDefault(false)
        return published
    }

    fun activationIntent(context: Context): Intent {
        val request =
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, UserSpaceAdmin.component(context))
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, EXPLANATION)
        return request
    }
}
