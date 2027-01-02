package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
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
 * Every outcome is shown in a persistent platform [AlertDialog] that closes only when the user
 * presses OK, so TalkBack users and visual readers alike can read the exact result before the
 * screen finishes (WCAG 2.2 SC 2.2.1).
 *
 * A plain `Activity` rather than `ComponentActivity`: `:feature-admin` deliberately does not depend
 * on the AndroidX activity artifact, and this screen needs one system intent, not a framework.
 */
@Suppress("DEPRECATION") // startActivityForResult is the dependency-free way to ask the keyguard
class WipeCancelActivity : Activity() {
    private val confirmRequestCode = 4_104
    private val stateTitleKey = "outcome_title"
    private val stateMessageKey = "outcome_message"

    private var outcomeTitleRes: Int = 0
    private var outcomeMessageRes: Int = 0
    private var outcomeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep FLAG_SECURE active while the outcome dialog is visible so countdown details stay
        // hidden from recents and screenshots.
        SecureWindow.apply(this, secure = true)
        if (savedInstanceState != null) {
            val savedTitle = savedInstanceState.getInt(stateTitleKey, 0)
            val savedMessage = savedInstanceState.getInt(stateMessageKey, 0)
            if (savedTitle != 0 && savedMessage != 0) {
                showOutcomeDialog(savedTitle, savedMessage)
            }
            return
        }
        confirmWithLockscreen()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (outcomeTitleRes != 0 && outcomeMessageRes != 0) {
            outState.putInt(stateTitleKey, outcomeTitleRes)
            outState.putInt(stateMessageKey, outcomeMessageRes)
        }
    }

    override fun onDestroy() {
        outcomeDialog?.dismiss()
        outcomeDialog = null
        super.onDestroy()
    }

    private fun confirmWithLockscreen() {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceSecure != true) {
            // A phone with no lockscreen credential has nothing that proves the holder is the
            // owner, so the wipe cannot be cancelled on its word. Refusing is the only
            // authentication available here; the refusal is journaled so the countdown still runs.
            DeviceOwnerRemoteActions.cancelPendingWipeByLocalAuth(this, verified = false)
            showOutcomeDialog(
                R.string.wipe_cancel_refused_title,
                R.string.wipe_cancel_no_lockscreen,
            )
            return
        }
        val intent =
            keyguard.createConfirmDeviceCredentialIntent(
                getString(R.string.wipe_cancel_confirm_title),
                getString(R.string.wipe_cancel_confirm_description),
            )
        if (intent == null) {
            record("DO_WIPE_CANCEL_DENIED", "no_credential_intent")
            showOutcomeDialog(
                R.string.wipe_cancel_failed_title,
                R.string.wipe_cancel_credential_unavailable,
            )
            return
        }
        val launched =
            runCatching {
                startActivityForResult(intent, confirmRequestCode)
                true
            }.getOrDefault(false)
        if (!launched) {
            record("DO_WIPE_CANCEL_DENIED", "credential_activity_unavailable")
            showOutcomeDialog(
                R.string.wipe_cancel_failed_title,
                R.string.wipe_cancel_credential_unavailable,
            )
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != confirmRequestCode) return
        if (resultCode == RESULT_OK) {
            cancelNow()
        } else {
            showOutcomeDialog(
                R.string.wipe_cancel_not_cancelled_title,
                R.string.wipe_cancel_auth_cancelled,
            )
        }
    }

    private fun cancelNow() {
        val cancelled = DeviceOwnerRemoteActions.cancelPendingWipeByLocalAuth(this, verified = true)
        record(
            "DO_WIPE_CANCELLED_LOCAL",
            when {
                !cancelled -> "nothing_pending"
                else -> "lockscreen_verified"
            },
        )
        RemoteWipeCountdownWorker.cancel(this)
        if (cancelled) {
            showOutcomeDialog(
                R.string.wipe_cancel_success_title,
                R.string.wipe_cancel_success_message,
            )
        } else {
            showOutcomeDialog(
                R.string.wipe_cancel_none_title,
                R.string.wipe_cancel_none_message,
            )
        }
    }

    private fun showOutcomeDialog(
        titleRes: Int,
        messageRes: Int,
    ) {
        outcomeTitleRes = titleRes
        outcomeMessageRes = messageRes
        outcomeDialog?.dismiss()
        val dialog =
            AlertDialog
                .Builder(this)
                .setTitle(titleRes)
                .setMessage(messageRes)
                .setCancelable(false)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .create()
        dialog.window?.let { window ->
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            SecureWindow.apply(window)
        }
        outcomeDialog = dialog
        dialog.show()
    }

    private fun record(
        type: String,
        label: String,
    ) {
        runCatching { CaptureLog.forContext(this).record(type, label) }
    }
}
