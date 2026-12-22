package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * What the server says about the device this phone remembers being.
 *
 * The three failure classes the setup screen used to conflate are told apart here, and
 * only here: an auth problem is [SyncProblem.REAUTH_REQUIRED]/[SyncProblem.SESSION_UNUSABLE],
 * a local record problem is [SyncProblem.ENROLLMENT_UNREADABLE], and the server's own
 * verdict about the row is [REVOKED]/[WIPED]/[FAMILY_MISMATCH]/[UNKNOWN]. The difference
 * matters because the actions differ: a fresh sign-in fixes auth, a good copy fixes a local
 * record, and only a parent can fix a removed row.
 *
 * These values are the wire vocabulary of `rpc_verify_device_identity_v1`, not free text.
 */
enum class DeviceIdentityState {
    /** The remembered row exists, is enrolled, and is in the remembered family. */
    ACTIVE,

    /** The family removed this phone. The row is kept, with its history. */
    REVOKED,

    /** The family reset this phone from their page. The row is kept. */
    WIPED,

    /** The remembered row exists but belongs to a different family now. */
    FAMILY_MISMATCH,

    /**
     * No row matches both the install id and the device id.
     *
     * Deliberately not "the phone was never paired": the row may have been deleted, the
     * identifiers may be from a different installation, or the server may have been
     * restored from a backup. The one thing it means is that nothing on the server can be
     * addressed by what this phone remembers.
     */
    UNKNOWN,
    ;

    companion object {
        fun fromWire(value: String?): DeviceIdentityState =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: UNKNOWN
    }
}

/**
 * One answer from `rpc_verify_device_identity_v1`.
 *
 * [deviceId], [familyId] and [familyName] are present only when the server matched the
 * pair this phone sent, so an [UNKNOWN] answer names no row. [boundToCaller] says whether
 * the session that asked is already the account bound to the row; a repair re-enrolls
 * through a fresh anonymous account, so false is the normal case, not an error.
 */
data class DeviceIdentity(
    val state: DeviceIdentityState,
    val deviceId: String? = null,
    val familyId: String? = null,
    val familyName: String = "",
    val boundToCaller: Boolean = false,
    val policyRevision: Int = 0,
) {
    /** True when the server matched a row: the answer is about this phone, not a miss. */
    val known: Boolean get() = state != DeviceIdentityState.UNKNOWN

    /**
     * The problem the home screen should record for this answer, or "" when there is none.
     *
     * A verified revocation is its own value rather than [SyncProblem.DEVICE_UNKNOWN]: the
     * latter is a suspicion raised by any refused call, and this one is the server's
     * explicit answer about this row.
     */
    fun syncProblem(): String =
        when (state) {
            DeviceIdentityState.ACTIVE -> ""
            DeviceIdentityState.REVOKED -> SyncProblem.DEVICE_REVOKED
            DeviceIdentityState.WIPED -> SyncProblem.DEVICE_RESET
            DeviceIdentityState.FAMILY_MISMATCH, DeviceIdentityState.UNKNOWN -> SyncProblem.DEVICE_UNKNOWN
        }

    companion object {
        /**
         * Reads the RPC's envelope.
         *
         * A missing `state` is [DeviceIdentityState.UNKNOWN] rather than a crash: the
         * caller's next step for an unreadable answer is the same as for a miss (do not
         * enroll over anything), and throwing here would turn a server-side change into
         * a dead setup screen. For the same reason a row is never named by an answer
         * that did not confirm it: whatever the server echoed, an [DeviceIdentityState.UNKNOWN]
         * answer carries no device id and no family id.
         */
        fun from(answer: JsonObject): DeviceIdentity {
            val state = DeviceIdentityState.fromWire(answer["state"]?.jsonPrimitive?.contentOrNull)
            if (state == DeviceIdentityState.UNKNOWN) return DeviceIdentity(state = state)
            return DeviceIdentity(
                state = state,
                deviceId = answer["device_id"]?.jsonPrimitive?.contentOrNull,
                familyId = answer["family_id"]?.jsonPrimitive?.contentOrNull,
                familyName = answer["family_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                boundToCaller = answer["bound_to_caller"]?.jsonPrimitive?.contentOrNull == "true",
                policyRevision = answer["policy_revision"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            )
        }
    }
}

/** What a re-pair may do with the server's answer about the remembered device. */
enum class RePairAction {
    /** The row is still there (active, revoked or reset): re-enroll against that same row. */
    REUSE_EXISTING_ROW,

    /**
     * The server cannot confirm the remembered device. Nothing may be enrolled: a new
     * device row would leave the old one beside it, with the diary's history split across
     * two ids.
     */
    SURFACE_AND_STOP,
}

/** The decision a verify-first re-pair makes, with the reason it made it. */
data class RePairDecision(
    val action: RePairAction,
    val problem: String,
    val sentence: String,
)
