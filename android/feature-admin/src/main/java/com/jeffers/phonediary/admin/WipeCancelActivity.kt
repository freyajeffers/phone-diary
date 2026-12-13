package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.security.SecureWindow

/**
 * The child's own switch for a parent-ordered wipe (R10-ADV8-04).
 *
 * A twenty-four hour countdown that only a parent could stop would be a pause, not a safety
 * control. This screen is the other half: the person holding the phone confirms it is theirs with
 * the phone's own lockscreen credential — PIN, pattern, password or biometric, whatever the device
 * already trusts — and the wipe is cancelled. Nothing here is a new secret: the check is
 * `KeyguardManager`'s, so the phone's own authentication is the authority.
 *
 * On a phone with no lockscreen credential there is nothing to confirm against. Refusing to cancel
 * would mean a child with an unsecured phone cannot stop a wipe at all, so the cancellation is
 * allowed and the receipt says why.
 *
 * A plain `Activity` rather than `ComponentActivity`: `:feature-admin` deliberately does not depend
 * on the AndroidX activity artifact, and this screen needs one system intent, not a framework.
 */
@Suppress("DEPRECATION") // startActivityForResult is the dependency-free way to ask the keyguard
class WipeCancelActivity : Activity() {
    private val confirmRequestCode = 4_104

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Nothing is displayed, and nothing about the countdown should appear in recents.
        SecureWindow.apply(this, secure = true)
        if (savedInstanceState != null) return
        confirmWithLockscreen()
    }

    private fun confirmWithLockscreen() {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val intent =
            if (keyguard?.isDeviceSecure == true) {
                keyguard.createConfirmDeviceCredentialIntent(
                    "Stop the wipe?",
                    "Confirm it is your phone to cancel the erase.",
                )
            } else {
                null
            }
        if (intent == null) {
            cancelNow(verified = false)
        } else {
            startActivityForResult(intent, confirmRequestCode)
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != confirmRequestCode) return
        if (resultCode == RESULT_OK) cancelNow(verified = true) else finish()
    }

    private fun cancelNow(verified: Boolean) {
        val cancelled = DeviceOwnerRemoteActions.cancelPendingWipeByLocalAuth(this)
        record(
            "DO_WIPE_CANCELLED_LOCAL",
            when {
                !cancelled -> "nothing_pending"
                verified -> "lockscreen_verified"
                else -> "phone_had_no_lockscreen_credential"
            },
        )
        RemoteWipeCountdownWorker.cancel(this)
        finish()
    }

    private fun record(
        type: String,
        label: String,
    ) {
        runCatching { CaptureLog.forContext(this).record(type, label) }
    }
}
