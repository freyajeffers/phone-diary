package com.jeffers.phonediary.network

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.util.Log

/**
 * The certificate an always-on VPN package has to be signed by, before the phone is locked
 * into it (R12-AN-03).
 *
 * An always-on VPN in lockdown mode is the phone's only network path. The coordinator used to
 * check one thing — that a package with that name was installed — and then hand the platform
 * a lockdown against it. A package name is not an identity: any app may be installed under a
 * name, and the moment the real VPN is missing (an update failed, a parent uninstalled it,
 * the child did) the next installed app to claim the name becomes the phone's sole route to
 * the network, chosen by whoever controls it.
 *
 * The policy names the signer's certificate digest. The comparison is over the *certificate*,
 * not the APK, so a legitimate update signed by the same key keeps working while a different
 * key — a rebuilt or repackaged app — does not.
 *
 * Stated plainly: this pins the VPN to a key the parent enrolled once. It does not prove the
 * package is still the same software; that is the platform signature scheme's job and the
 * updater's (KB-S0-4A2b). It does answer "is this the publisher the family chose".
 */
object VpnSigner {
    /** A policy that names a VPN package and no signer cannot be enforced. */
    const val REASON_NOT_PINNED = "vpn_signer_not_pinned"

    /** The installed package is signed by a key the policy did not name. */
    const val REASON_MISMATCH = "vpn_signer_mismatch"

    /** More than one signer: the answer is ambiguous, so it is a refusal. */
    const val REASON_NOT_SINGLE = "vpn_signer_not_single"

    /** The package is not installed, which is the older check and still the first one. */
    const val REASON_NOT_INSTALLED = "vpn_package_not_installed"

    /** A refusal, with a reason short enough to log and specific enough to act on. */
    data class Verdict(
        val accepted: Boolean,
        val reason: String,
    ) {
        companion object {
            val ACCEPT = Verdict(true, "")
        }
    }

    /**
     * @param expected the policy's digest, in any shape a tool prints it; normalised here
     * @param signerDigests every certificate the installed package is signed by
     */
    fun verdict(
        expected: String?,
        signerDigests: List<String>,
    ): Verdict {
        val pinned = normalise(expected)
        if (pinned == null) return Verdict(false, REASON_NOT_PINNED)
        if (signerDigests.isEmpty()) return Verdict(false, REASON_NOT_INSTALLED)
        val normalised = signerDigests.mapNotNull(::normalise)
        if (normalised.size != signerDigests.size) return Verdict(false, REASON_MISMATCH)
        if (normalised.size != 1) return Verdict(false, REASON_NOT_SINGLE)
        return if (normalised[0] == pinned) Verdict.ACCEPT else Verdict(false, REASON_MISMATCH)
    }

    /**
     * A digest as the comparisons want it: lower-case hex, no separators, nothing else.
     *
     * The portal, `apksigner` and `keytool` all print SHA-256 digests differently — colons,
     * spaces, lower case, and `apksigner` sometimes renders the digest with a hyphen between
     * every byte pair in its `--print-certs` summary shape. A parent pasting what a tool
     * showed them must not be told the key is wrong because of a colon. Anything that is
     * not 64 hex digits is not a digest and is refused rather than repaired.
     */
    fun normalise(digest: String?): String? {
        val stripped = digest?.filterNot { it == ':' || it == ' ' || it == '-' }?.lowercase().orEmpty()
        if (stripped.length != DIGEST_HEX_LENGTH || !stripped.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return stripped
    }

    /**
     * Every certificate digest the installed package is signed by.
     *
     * Two platform details decide what is read, and both are read wrongly if they are read
     * optimistically:
     *
     * - `GET_SIGNING_CERTIFICATES` exists from API 28. This app's floor is 33, so the flag is
     *   always the right question here; a build with a lower floor must branch to
     *   `GET_SIGNATURES` and `PackageInfo.signatures` instead, because the signing flag is
     *   silently ignored below 28 and `signingInfo` comes back null.
     * - A package with more than one signer (a co-signed build) has no rotation history, and
     *   `signingCertificateHistory` returns *every* certificate it carries. Taking the last
     *   one would accept a package signed by the pinned key and somebody else's, which is a
     *   different binary from the one the policy named. So all of them are returned here and
     *   [verdict] refuses anything that is not exactly one.
     *
     * A rotation is the single-signer case: the history is old signers then the current one,
     * and only the current one is returned. That is what makes a key rotation survivable —
     * an app updated under a new key matches the new pin, while an APK still signed by the
     * old key does not.
     */
    fun signerDigests(
        context: Context,
        packageName: String,
    ): List<String> =
        runCatching {
            val info =
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            val signing = info.signingInfo ?: return@runCatching emptyList()
            currentSigners(signing.apkContentsSigners.toList(), signing.hasMultipleSigners())
                ?.map { signature -> sha256(signature.toByteArray()) }
                .orEmpty()
        }.onFailure { error ->
            Log.w(TAG, "could not read the signer of a configured VPN package", error)
        }.getOrDefault(emptyList())

    /**
     * Which of a package's certificates sign the version installed now.
     *
     * The platform's answer differs by case, and the difference is the whole pin:
     *
     * - **Co-signed** (`hasMultipleSigners`): every certificate in `apkContentsSigners` is a
     *   current signer and there is no history. All are returned, so [verdict] sees more than
     *   one and refuses. Keeping only the last would accept a package that the pinned key
     *   signed *alongside* another one.
     * - **Rotated** (single signer with a history): `signingCertificateHistory` is ordered
     *   oldest first, current last, so the current signer is the last element. Only it is
     *   returned: a policy pins who signs the app now, and the retired keys are what let an
     *   update under the old key still install, not what the pin should match.
     * - **Never rotated**: the history is the one certificate, and the same `last` answers.
     *
     * Null when there is nothing to read, which the caller turns into a refusal.
     */
    fun currentSigners(
        apkContentsSigners: List<Signature>,
        multiSigner: Boolean,
    ): List<Signature>? =
        if (multiSigner) {
            apkContentsSigners.takeIf { it.isNotEmpty() }
        } else {
            apkContentsSigners.lastOrNull()?.let(::listOf)
        }

    /** The SHA-256 of a certificate's encoded bytes, in the form [normalise] produces. */
    fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    private const val DIGEST_HEX_LENGTH = 64
    private const val TAG = "PD_VPN"
}
