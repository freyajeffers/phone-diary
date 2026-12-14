package com.jeffers.phonediary.network

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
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
     * Decides from facts alone, so the rule can be tested without an installed package.
     *
     * @param expected the policy's digest, already normalised by [normalise]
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
     * A digest as the comparisons want it: upper-case hex, no separators, nothing else.
     *
     * The portal, `apksigner` and `keytool` all print SHA-256 digests differently — colons,
     * spaces, lower case — and a parent pasting what a tool showed them must not be told the
     * key is wrong because of a colon. Anything that is not 64 hex digits is not a digest and
     * is refused rather than repaired.
     */
    fun normalise(digest: String?): String? {
        val stripped = digest?.filterNot { it == ':' || it == ' ' || it == '-' }?.lowercase().orEmpty()
        if (stripped.length != DIGEST_HEX_LENGTH || !stripped.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return stripped
    }

    /** Every certificate digest the installed package carries. */
    fun signerDigests(
        context: Context,
        packageName: String,
    ): List<String> =
        runCatching {
            val info =
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            val signing = info.signingInfo ?: return@runCatching emptyList()
            val signatures: Array<Signature> =
                if (signing.hasMultipleSigners()) {
                    signing.apkContentsSigners
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    // The current signer, not the whole rotation history: a policy pins who
                    // signs the app now, and the history is what lets an old key stay valid.
                    signing.signingCertificateHistory.takeLast(1).toTypedArray()
                } else {
                    signing.apkContentsSigners
                }
            signatures.map { signature -> sha256(signature.toByteArray()) }
        }.onFailure { error ->
            Log.w(TAG, "could not read the signer of a configured VPN package", error)
        }.getOrDefault(emptyList())

    /** The SHA-256 of a certificate's encoded bytes, in the form [normalise] produces. */
    fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    private const val DIGEST_HEX_LENGTH = 64
    private const val TAG = "PD_VPN"
}
