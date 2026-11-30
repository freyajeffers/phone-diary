package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle

class GetProvisioningModeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        @Suppress("DEPRECATION")
        val allowedModes =
            intent.getIntegerArrayListExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES,
            ) ?: arrayListOf()
        val selectedMode = selectProvisioningMode(allowedModes)

        val resultIntent =
            Intent().apply {
                putExtra(DevicePolicyManager.EXTRA_PROVISIONING_MODE, selectedMode)
            }
        setResult(RESULT_OK, resultIntent)
        finish()
    }
}

internal fun selectProvisioningMode(allowedModes: List<Int>): Int =
    when {
        allowedModes.contains(DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE) ->
            DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
        allowedModes.contains(DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE) ->
            DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE
        else -> DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
    }
