package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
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
 * On a phone with no lockscreen credential there is nothing to confirm against, so the
 * cancellation is refused and the countdown runs: a child with an unsecured phone cannot stop
 * a wipe, but the alternative — trusting the holder of an unlocked phone — would make the
 * cancellation meaningless. The refusal is logged with the same journal entry shape as a
 * cancellation.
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
        if (keyguard?.isDeviceSecure != true) {
            // A phone with no lockscreen credential has nothing that proves the holder is the
            // owner, so the wipe cannot be cancelled on its word. Refusing is the only
            // authentication available here; the refusal is journaled so the countdown still runs.
            val appContext = applicationContext
            Thread {
                runCatching {
                    DeviceOwnerRemoteActions.cancelPendingWipeByLocalAuth(appContext, verified = false)
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast
                            .makeText(
                                this,
                                "This phone has no lockscreen PIN, so the wipe cannot be cancelled.",
                                Toast.LENGTH_LONG,
                            ).show()
                        finish()
                    }
                }
            }.start()
            return
        }
        val intent =
            keyguard.createConfirmDeviceCredentialIntent(
                "Stop the wipe?",
                "Confirm it is your phone to cancel the erase.",
            )
        if (intent == null) {
            record("DO_WIPE_CANCEL_DENIED", "no_credential_intent")
            return
        }
        val launched =
            runCatching {
                startActivityForResult(intent, confirmRequestCode)
                true
            }.getOrDefault(false)
        if (!launched) {
            record("DO_WIPE_CANCEL_DENIED", "credential_activity_unavailable")
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != confirmRequestCode) return
        if (resultCode == RESULT_OK) cancelNow() else finish()
    }

    private fun cancelNow() {
        val appContext = applicationContext
        Thread {
            val cancelled =
                runCatching {
                    DeviceOwnerRemoteActions.cancelPendingWipeByLocalAuth(appContext, verified = true)
                }.getOrDefault(false)
            runCatching {
                CaptureLog.forContext(appContext).record(
                    "DO_WIPE_CANCELLED_LOCAL",
                    when {
                        !cancelled -> "nothing_pending"
                        else -> "lockscreen_verified"
                    },
                )
            }
            runCatching { RemoteWipeCountdownWorker.cancel(appContext) }
            runOnUiThread { if (!isFinishing && !isDestroyed) finish() }
        }.start()
    }

    private fun record(
        type: String,
        label: String,
    ) {
        val appContext = applicationContext
        Thread {
            runCatching { CaptureLog.forContext(appContext).record(type, label) }
            runOnUiThread { if (!isFinishing && !isDestroyed) finish() }
        }.start()
    }
}
