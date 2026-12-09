package com.jeffers.phonediary.admin

import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.security.ZeroTouchStore

/**
 * The one place a scanned QR is turned into a queued pairing.
 *
 * Both Android entry points call this: [PolicyComplianceActivity] on API 31+, where the
 * system hands the extras bundle to the policy-compliance step of the setup wizard, and
 * `PhoneDiaryAdmin.onProfileProvisioningComplete`, the compatibility path older flows and
 * some OEM wizards still take. Wiring two independent copies would be two chances to
 * forget the token, so the second caller delegates here and nothing else happens twice.
 *
 * [accept] is deliberately idempotent: the setup wizard can deliver the same bundle twice
 * (mode selection, then compliance), and a parent who scans a replacement square should
 * replace the token rather than accumulate them.
 *
 * What it never does is pair. Pairing needs the network, and this runs on the main thread
 * of a wizard the child is staring at. It stages the token — Keystore-wrapped, see
 * [ZeroTouchStore] — asks the app to enqueue the worker through [ZeroTouchHandoff], and
 * returns, so the setup wizard finishes in milliseconds and the pairing happens on its own.
 */
object ZeroTouchEnrollmentHandler {
    /**
     * The bundle arrives as an extra of the provisioning intent. `getBundleExtra` is the
     * documented door; the `extras` lookup beside it covers wizards that re-wrap the
     * intent on the way through.
     */
    fun extrasOf(intent: Intent?): Map<String, String?> {
        if (intent == null) return emptyMap()
        val bundle =
            intent.getBundleExtra(ZeroTouchKeys.EXTRAS)
                ?: intent.extras?.getBundle(ZeroTouchKeys.EXTRAS)
                ?: return emptyMap()
        return fieldsOf(bundle)
    }

    /** Validates and stages the extras of a provisioning intent. */
    fun acceptIntent(
        context: Context,
        intent: Intent?,
    ): ZeroTouchResult = accept(context, extrasOf(intent))

    /**
     * Validates and stages `fields`. Returns what happened, and records it — a QR that
     * says nothing on the phone is a parent with no way to tell whether the square or the
     * phone is wrong.
     */
    fun accept(
        context: Context,
        fields: Map<String, String?>,
    ): ZeroTouchResult {
        // A phone that already belongs to a family must not be re-pointed by a QR someone
        // shows it afterwards. Factory reset clears this; nothing else does.
        if (DeviceStore(context).isEnrolled()) {
            record(context, "PROVISION_QR_IGNORED", "already paired")
            return ZeroTouchResult(ZeroTouchStatus.ALREADY_PAIRED)
        }

        val parsed = ZeroTouchBundle.parse(fields)
        if (parsed is ZeroTouchParse.Rejected) {
            // The refusal names the field, never the value: the token is a credential.
            val detail = if (parsed.field.isEmpty()) parsed.reason.name else "${parsed.reason.name}/${parsed.field}"
            record(context, "PROVISION_QR_REJECTED", detail)
            return ZeroTouchResult(ZeroTouchStatus.INVALID, parsed.reason, parsed.field)
        }

        val bundle = (parsed as ZeroTouchParse.Accepted).bundle
        val store = ZeroTouchStore(context)
        val payload = bundle.toJson()
        if (store.pending() == payload) {
            // The wizard delivered the same square twice. The worker is already queued.
            return ZeroTouchResult(ZeroTouchStatus.ALREADY_STAGED)
        }

        if (!store.stage(payload)) {
            record(context, "PROVISION_QR_UNSTAGEABLE", bundle.profile)
            return ZeroTouchResult(ZeroTouchStatus.UNAVAILABLE)
        }

        if (!ZeroTouchHandoff.enqueue(context)) {
            // Staging without a worker would be a token that expires in silence.
            record(context, "PROVISION_HANDOFF_MISSING", bundle.profile)
            return ZeroTouchResult(ZeroTouchStatus.UNAVAILABLE)
        }

        record(context, "PROVISION_QR_STAGED", bundle.profile)
        return ZeroTouchResult(ZeroTouchStatus.STAGED)
    }

    private fun fieldsOf(bundle: Bundle): Map<String, String?> =
        ZeroTouchKeys.REQUIRED.plus(ZeroTouchKeys.PROFILE).associateWith { name ->
            runCatching { bundle.getString(name) }.getOrNull()
        }

    private fun record(
        context: Context,
        action: String,
        detail: String,
    ) {
        runCatching { CaptureLog.forContext(context).record(action, detail) }
    }
}

/** What the handler did, so a caller (and a log line) can tell "queued" from "ignored". */
enum class ZeroTouchStatus {
    STAGED,
    ALREADY_STAGED,
    ALREADY_PAIRED,
    UNAVAILABLE,
    INVALID,
}

data class ZeroTouchResult(
    val status: ZeroTouchStatus,
    val refusal: ZeroTouchRefusal? = null,
    val field: String = "",
)

/**
 * The bridge to the worker, which lives above this module because pairing needs the API
 * client and the enrollment service.
 *
 * Same shape as the guard's other upward calls: the lower module declares what it needs,
 * `PhoneDiaryApplication` installs the implementation once, and a missing installation is
 * an honest failure rather than a silent no-op.
 */
fun interface PairingHandoff {
    /** Queues the staged token. False when it could not be queued at all. */
    fun enqueueZeroTouch(context: Context): Boolean
}

object ZeroTouchHandoff {
    @Volatile
    private var handoff: PairingHandoff? = null

    fun install(handoff: PairingHandoff) {
        this.handoff = handoff
    }

    fun enqueue(context: Context): Boolean = handoff?.enqueueZeroTouch(context) ?: false
}
