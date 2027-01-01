package com.jeffers.phonediary.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.Updates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The device-administration half, used only when a family chooses to make this app the
 * phone's Device Owner.
 *
 * Why it exists: the accessibility service is the thing that enforces time limits, and any
 * app can be switched off in Settings in two taps. A Device Owner is the only Android role
 * that may write `Settings.Secure.ACCESSIBILITY_ENABLED`, so it is the only way this product
 * can put the switch back — see [DeviceOwnerGuard].
 *
 * What it deliberately does not do: nothing is requested unless the app *is* the owner, and
 * becoming one requires provisioning a fresh device (a factory reset), which is a decision a
 * parent makes once, knowingly. A normal install never asks for device-admin rights.
 */
class PhoneDiaryAdmin : DeviceAdminReceiver() {
    override fun onEnabled(
        context: Context,
        intent: Intent,
    ) {
        val appContext = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        ADMIN_SCOPE.launch {
            try {
                applyBaseline(appContext)
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    override fun onProfileProvisioningComplete(
        context: Context,
        intent: Intent,
    ) {
        // The compatibility path: a wizard that does not use the Android 12 policy-compliance
        // step still hands the DPC its QR extras here. Same handler as
        // PolicyComplianceActivity, so whichever door the system uses, one copy of the rules
        // decides — and losing the token on this path is what makes a zero-touch setup look
        // like it worked until the portal shows no phone.
        val pending = runCatching { goAsync() }.getOrNull()
        ADMIN_SCOPE.launch {
            try {
                ZeroTouchEnrollmentHandler.acceptIntent(context, intent)
                applyBaseline(context)
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    private fun applyBaseline(context: Context) {
        if (!DeviceOwnerGuard.isOwner(context)) return
        if (!prepareSystemAppBaseline(context)) return
        val body = PolicyStore(context).load()?.body
        val policy = body?.let { ManagedDevicePolicy.fromBody(it) } ?: ManagedDevicePolicy()
        DeviceOwnerGuard.harden(context, policy, PolicyStore.requiredCategoriesFromBody(body))
        DeviceOwnerPackageController.reconcile(context)
        DeviceOwnerScheduleCoordinator.refresh(context)
        Updates.ensurePeriodic(context)
        PolicyDriftScheduler.ensurePeriodic(context)
    }

    /** Capture the post-provisioning inventory before any policy mutation, then restore it. */
    private fun prepareSystemAppBaseline(context: Context): Boolean {
        if (!DeviceOwnerStateLedger.captureSystemAppBaselines(context)) {
            CaptureLog.forContext(context).record(
                "DO_SYSTEM_APP_BASELINE_FAILED",
                "System-app inventory could not be captured before hardening",
            )
            return false
        }
        val result = DeviceOwnerSystemAppRestorer.restoreSystemAppsResult(context)
        if (result.errors.isNotEmpty()) {
            CaptureLog.forContext(context).record(
                "DO_SYSTEM_APP_RESTORE_FAILED",
                result.errors.joinToString(","),
            )
            return false
        }
        return true
    }

    companion object {
        private val ADMIN_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun component(context: Context): ComponentName = ComponentName(context, PhoneDiaryAdmin::class.java)
    }
}
