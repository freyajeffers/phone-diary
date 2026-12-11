package com.jeffers.phonediary.admin

import android.app.Activity
import android.os.Bundle
import android.os.UserManager
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.security.SecureWindow

/**
 * The API 31+ policy-compliance step of the setup wizard: the child's disclosure.
 *
 * The system sends the DPC here once it is the Device Owner, carrying the QR's
 * `PROVISIONING_ADMIN_EXTRAS_BUNDLE`. That bundle is the parent's whole message to a phone
 * with no keyboard in front of it — the portal URL, the backend, a one-use token and the
 * phone's name — so this screen hands it to [ZeroTouchEnrollmentHandler]: validate, wrap,
 * queue. Everything after that (redeeming the token, creating the account, enrolling) needs
 * the network and belongs to `ZeroTouchPairWorker`, not to the child watching the wizard's
 * progress bar.
 *
 * What changed (R12-A1-03) is that it no longer finishes on the spot. It used to carry
 * `@android:style/Theme.NoDisplay`, so the phone became the family's during provisioning and
 * the person holding it was told nothing at all. A disclosure that is skipped is not a
 * disclosure, so this screen stays until it is read and continued.
 *
 * It is honest about the two limits of what it can do:
 *
 *  - the phone is *already* managed when this runs, because the platform grants the role
 *    before this step. Holding the pairing behind the button would strand a factory-reset
 *    handset in a wizard that cannot finish, so the button acknowledges rather than
 *    authorises, and the copy on screen says so;
 *  - a QR that failed is stated here rather than swallowed. A parent then reads "the square
 *    could not be used" instead of finding a phone that finished setup into nothing.
 */
class PolicyComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Provisioning hands the phone a management role and can show a QR: no overlays,
        // no obscured touches, and no screenshots of the secret on screen.
        SecureWindow.apply(this, secure = true)
        val outcome = ZeroTouchEnrollmentHandler.acceptIntent(this, intent)
        setContentView(R.layout.activity_policy_compliance)
        showPairingState(outcome)
        showGraduation()
        findViewById<Button>(R.id.policy_continue).setOnClickListener {
            setResult(RESULT_OK)
            finish()
        }
    }

    /** What happened to the QR, in a sentence a non-technical reader can act on. */
    private fun showPairingState(outcome: ZeroTouchResult) {
        val message =
            when (outcome.status) {
                ZeroTouchStatus.STAGED, ZeroTouchStatus.ALREADY_STAGED -> R.string.policy_compliance_pairing_now
                ZeroTouchStatus.ALREADY_PAIRED -> R.string.policy_compliance_already_paired
                ZeroTouchStatus.INVALID, ZeroTouchStatus.UNAVAILABLE -> R.string.policy_compliance_pairing_failed
            }
        findViewById<TextView>(R.id.policy_pairing_state).apply {
            text = getString(message)
            visibility = View.VISIBLE
        }
    }

    /**
     * The graduation date, when the policy already on this phone carries one.
     *
     * Read off the main thread and only once the user is unlocked: the policy lives in the
     * encrypted store, which cannot be opened before the first unlock, and opening a database
     * — or asking the Keystore for a key — on the wizard's main thread for a date that is
     * usually not there yet is a stall in the one screen a child is waiting on.
     */
    private fun showGraduation() {
        if (!isUserUnlocked()) return
        val label = findViewById<TextView>(R.id.policy_graduation)
        Thread {
            val body = runCatching { PolicyStore(applicationContext).load()?.body }.getOrNull()
            val sentence = graduationSentence(GraduationDisclosure.fromPolicyBody(body))
            runOnUiThread { if (!isFinishing) label.text = sentence }
        }.start()
    }

    private fun graduationSentence(date: String?): String =
        if (date == null) {
            getString(R.string.policy_compliance_graduation_unknown)
        } else {
            getString(R.string.policy_compliance_graduation_set, date)
        }

    private fun isUserUnlocked(): Boolean =
        runCatching { (getSystemService(USER_SERVICE) as UserManager).isUserUnlocked }
            .getOrDefault(false)
}
