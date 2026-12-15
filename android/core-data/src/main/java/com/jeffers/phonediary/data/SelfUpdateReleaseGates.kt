package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The one binary a latched household approved, as the signed policy carries it (KB-W12-02D).
 *
 * This is a different statement from [ManagedDevicePolicy.ReleaseGate], which pins a *curated*
 * package the phone installs on a parent's behalf. This one pins the phone's own updater, and
 * it exists because the two halves of a Device Owner update are decided by different people:
 * the repository's signing key says "the maintainer published these bytes", and only the
 * parent can say "our family will run them". Whoever holds the release key — the maintainer, a
 * compromised build host, a mirror operator who was handed it — can publish a build the
 * parents never saw; a latched household's phone must not install that, and without a pin it
 * has nothing to compare against.
 *
 * [expiresAt] is not decoration. An approval that never expires is an approval a maintainer can
 * satisfy a year later with a build nobody reviewed, so the pin carries a deadline the phone
 * checks against its own anchored clock.
 */
data class SelfUpdatePin(
    val apkSha256: String,
    val versionCode: Int,
    val signerSha256: String,
    val expiresAt: String,
    val gitTag: String? = null,
    val rekorLogIndex: Long? = null,
)

/**
 * Reads `device_owner.auto_update.release_gate` out of a signed policy body.
 *
 * The parse is strict and fails to `null`, which for a latched household means "no pin" and
 * therefore "install nothing" — the safe direction. It is strict rather than lenient because
 * the failure this gate prevents is a silent install, and a gate read out of a typo (a
 * truncated digest, a version code that came through as a string) would match nothing while
 * looking set on the portal. A gate the phone cannot read *exactly* is a gate the phone does
 * not have.
 */
object SelfUpdateReleaseGates {
    /** The only mode this build implements. A future mode is a new value and a new client. */
    const val MODE_PARENT_PINNED = "parent_pinned"

    private val sha256Pattern = Regex("[0-9a-f]{64}")
    private val gitTagPattern = Regex("v[0-9]+\\.[0-9]+\\.[0-9]+")
    private val instantPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")

    /**
     * The pin for this phone's own updater, or null when the policy names none.
     *
     * A body that spells `auto_update` as a bare boolean has no object to read a gate out of,
     * and that is not an error: it is every policy written before this feature existed.
     */
    fun parse(update: JsonObject?): SelfUpdatePin? {
        val gate = update?.get("release_gate") as? JsonObject ?: return null
        if (gate.string("mode")?.trim() != MODE_PARENT_PINNED) return null
        val apkSha256 = gate.digest("allowed_apk_sha256") ?: return null
        val signerSha256 = gate.digest("allowed_signer_sha256") ?: return null
        val versionCode = gate.versionCode() ?: return null
        val expiresAt = gate.string("expires_at")?.trim()?.takeIf(instantPattern::matches) ?: return null
        return SelfUpdatePin(
            apkSha256 = apkSha256,
            versionCode = versionCode,
            signerSha256 = signerSha256,
            expiresAt = expiresAt,
            gitTag = gate.string("git_tag")?.trim()?.takeIf(gitTagPattern::matches),
            rekorLogIndex = gate.number("rekor_log_index")?.takeIf { it >= 0 },
        )
    }

    /**
     * The digest shape the phone compares as text: sixty-four lowercase hex characters.
     *
     * Uppercase is normalised rather than refused, because the comparisons are case-insensitive
     * everywhere else and a portal that shouted its digests would otherwise produce a pin the
     * phone silently ignored. Anything that is not a SHA-256 removes the gate.
     */
    private fun JsonObject.digest(key: String): String? {
        val value = string(key)?.trim()?.lowercase() ?: return null
        return value.takeIf(sha256Pattern::matches)
    }

    /**
     * Android's `versionCode` is a positive 32-bit int: the platform refuses zero and anything
     * above [Int.MAX_VALUE] at install time, so a pin outside that range cannot describe an
     * installable build. Both `2026120801` and `"2026120801"` are read, because JSON encoders
     * differ on which they emit and the publish-time validator has already refused anything
     * that is not a number.
     */
    private fun JsonObject.versionCode(): Int? {
        val value = number("allowed_version_code")?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
        return value
    }

    private fun JsonObject.number(key: String): Long? =
        (this[key] as? JsonPrimitive)?.let { value ->
            value.longOrNull ?: value.contentOrNull?.trim()?.toLongOrNull()
        }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
