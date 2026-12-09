package com.jeffers.phonediary.admin

import android.app.Activity
import android.os.Bundle
import com.jeffers.phonediary.security.SecureWindow

/**
 * The API 31+ policy-compliance step of the setup wizard.
 *
 * The system sends the DPC here once it is the Device Owner, carrying the QR's
 * `PROVISIONING_ADMIN_EXTRAS_BUNDLE`. That bundle is the parent's whole message to a phone
 * with no keyboard in front of it — the portal URL, the backend, a one-use token and the
 * phone's name — so the only thing this screen does with it is hand it to
 * [ZeroTouchEnrollmentHandler] and get out of the wizard's way.
 *
 * The hand-off is synchronous and small (validate, wrap, queue) because everything after
 * it — redeeming the token, creating the account, enrolling — needs the network and
 * belongs to `ZeroTouchPairWorker`, not to the child watching the wizard's progress bar.
 * A failure here is recorded and swallowed: a QR that is wrong must not strand a phone
 * mid-provisioning, and the app can still be paired by typing a code.
 */
class PolicyComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Provisioning hands the phone a management role and can show a QR: no overlays,
        // no obscured touches, and no screenshots of the secret on screen.
        SecureWindow.apply(this, secure = true)
        ZeroTouchEnrollmentHandler.acceptIntent(this, intent)
        setResult(RESULT_OK)
        finish()
    }
}
