package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.security.SecureWindow

class GetProvisioningModeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Provisioning hands the phone a management role and can show a QR: no overlays,
        // no obscured touches, and no screenshots of the secret on screen.
        SecureWindow.apply(this, secure = true)

        @Suppress("DEPRECATION")
        val allowedModes =
            intent.getIntegerArrayListExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES,
            ) ?: arrayListOf()
        val selectedMode = selectProvisioningMode(allowedModes)

        if (selectedMode == null) {
            // R5-05: no silent second-best. This used to fall back to a work profile, which
            // asked for a managed profile on a phone whose administrator is the phone itself —
            // so the household got a container with none of the guard in it and no Device Owner
            // at all, and nothing in the flow said so. Cancelling is the honest answer: the
            // parent is told provisioning did not complete instead of being handed a phone that
            // looks managed.
            CaptureLog.forContext(this).record(
                "DO_PROVISIONING_REFUSED",
                "Fully managed device provisioning was not offered; setup was cancelled rather " +
                    "than falling back to a work profile",
            )
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        val resultIntent =
            Intent().apply {
                putExtra(DevicePolicyManager.EXTRA_PROVISIONING_MODE, selectedMode)
            }
        setResult(RESULT_OK, resultIntent)
        finish()
    }
}

/**
 * The provisioning mode this app will accept, or null when the platform does not offer the one
 * this product is built for.
 *
 * Only `PROVISIONING_MODE_FULLY_MANAGED_DEVICE` is acceptable: Phone Diary's guard is a Device
 * Owner (suspension, force-stop protection, the block screen, the always-on VPN), and a managed
 * profile gets none of that while looking like a managed phone in Settings. Returning null is
 * the refusal; the activity turns it into `RESULT_CANCELED`.
 */
fun selectProvisioningMode(allowedModes: List<Int>): Int? =
    allowedModes.firstOrNull { it == DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE }
