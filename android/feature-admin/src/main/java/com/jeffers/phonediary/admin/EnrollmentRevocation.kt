package com.jeffers.phonediary.admin

import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.SplitCustodyStore
import com.jeffers.phonediary.security.BreakGlassStore
import com.jeffers.phonediary.security.DatabaseKeyVault
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.DnsPauseStore
import java.io.File

/**
 * The identity half of an unenrollment: everything this phone holds *about being enrolled*.
 *
 * Kept out of [DeviceOwnerUnenroller] because it is not a Device Owner operation. The owner
 * teardown restores policy and gives up the owner role; this erases the secrets that made
 * the phone a member of a family at all, and it runs only from a caller that already holds
 * a verified authorization for the command that asked for it.
 *
 * The order is the whole design:
 *
 *  1. the push endpoint is marked for unregistration while the old enrollment still exists
 *     to authenticate it (a cleanup bound after the identity is gone can never run), and a
 *     handoff that could not persist that work is reported rather than passed over;
 *  2. the break-glass seed goes, then the pinned custody keys, then the DNS pause window;
 *  3. the enrollment document is erased, and the device wrapping key destroyed *after* it,
 *     so a surviving ciphertext has no key to open it.
 *
 * The wrapping key is also what opens the diary database and the pending push cleanup, so it
 * is destroyed only when neither is still needed: a phone that keeps its diary (an unenroll
 * releases management, it does not delete the record) keeps the key that opens it, and a
 * cleanup that still has to run keeps the key that opens its saved enrollment. Destroying it
 * in either case would leave a readable-looking phone with an unreadable diary, or a cleanup
 * that can never authenticate.
 *
 * Idempotent by construction: every step is "erase what is there", and a second run finds
 * nothing and reports success. That is what a duplicated command needs.
 */
object EnrollmentRevocation {
    /**
     * The audible half of an unenroll, for the phone's own receipt.
     *
     * Content-free on purpose: two verdicts, never a seed, a token, a key fingerprint or a
     * family id.
     */
    fun receipt(
        ownerCleared: Boolean,
        enrollmentCleared: Boolean,
    ): String =
        "unenroll: owner=${if (ownerCleared) "released" else "retained"}, " +
            "enrollment=${if (enrollmentCleared) "erased" else "retained"}"

    /**
     * Erases the enrollment and the secrets wrapped under it.
     *
     * @return the errors, empty when the identity is gone. A non-empty list is a phone that
     *   may still hold a session or a seed, which is the one state a caller must not report
     *   as done.
     */
    fun revoke(context: Context): List<String> {
        val errors = mutableListOf<String>()
        val enrollment = runCatching { DeviceStore(context).load() }.getOrNull()
        if (enrollment != null) {
            // The handoff answers false when it could not persist the cleanup (or a
            // component is uninstalled). Either way the saved enrollment it needs is still
            // under the wrapping key, so the failure is recorded and the key is kept below.
            val bound =
                runCatching { PushEndpointHandoff.prepareIdentityClear(context, enrollment) }
                    .getOrDefault(false)
            if (!bound) errors += "push_cleanup"
        }
        runCatching { BreakGlassStore(context).destroy() }.onFailure { errors += "breakglass_seed" }
        runCatching { SplitCustodyStore(context).clearCustody() }.onFailure { errors += "custody_keys" }
        runCatching { DnsPauseStore(context).clear() }
        val cleared =
            runCatching { DeviceStore(context).clear() }
                .fold(
                    { true },
                    { failure ->
                        errors += "enrollment:${failure.message ?: "unreadable"}"
                        false
                    },
                )
        val wrappingKeyStillNeeded = keepsWrappingKey(context, pushCleanupPending = "push_cleanup" in errors)
        if (!wrappingKeyStillNeeded &&
            !runCatching { DeviceKeyVault.destroy() }.getOrDefault(false)
        ) {
            errors += "device_wrapping_key"
        }
        CaptureLog.forContext(context).record(
            "DO_ENROLLMENT_REVOKED",
            receipt(ownerCleared = true, enrollmentCleared = cleared && errors.isEmpty()),
        )
        return errors
    }

    /**
     * Whether something other than the enrollment is still wrapped under the device key.
     *
     * The diary database's own key is one ([DatabaseKeyVault] unwraps it through the same
     * Keystore key), and the push cleanup's saved enrollment is the other (it is what lets
     * the worker unregister the endpoint after the identity is gone).
     */
    private fun keepsWrappingKey(
        context: Context,
        pushCleanupPending: Boolean,
    ): Boolean {
        // The database file is databases/diary.db; :feature-admin sits below :core-data, so
        // the name is repeated here rather than imported (DiaryDatabase.FILE_NAME).
        val diaryExists = File(context.getDatabasePath("diary.db").path).exists()
        return DatabaseKeyVault.exists(context) || diaryExists || pushCleanupPending
    }
}
