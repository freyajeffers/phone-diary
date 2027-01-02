package com.jeffers.phonediary.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The one transformation a wrapped secret is ever written with, shared by the vault and its AEAD. */
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_BYTES = 12
private const val TAG_BITS = 128

/**
 * The production AEAD: a non-exportable Keystore key, StrongBox where the phone has it.
 *
 * A top-level class rather than a nested object so the vault's own surface stays the handful
 * of decisions it is (detekt counts functions per type, and the cipher's two are not the
 * vault's), and because it is genuinely a separate thing: the vault decides *which label* a
 * value is bound to, this decides *how* it is encrypted.
 */
private class KeystoreAead(
    private val key: () -> SecretKey,
) : DeviceKeyVault.Aead {
    override fun encrypt(
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(
        sealed: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(sealed.size > IV_BYTES) { "wrapped key is too short" }
        val iv = sealed.copyOfRange(0, IV_BYTES)
        val ciphertext = sealed.copyOfRange(IV_BYTES, sealed.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }
}

/**
 * Wraps the device's Ed25519 private key with a Keystore key.
 *
 * Android Keystore does not reliably hold Ed25519 keys on every API level the
 * app supports, so the curve key itself stays in software — but it is never
 * stored in the clear. The wrapping key lives in the Keystore, is non-exportable,
 * and is hardware-backed where the device has it (StrongBox, falling back to the
 * TEE). Copying `device.json` off the device therefore yields ciphertext that
 * cannot be decrypted anywhere else.
 *
 * This is what "Keystore-wrapped" means in the README: an attacker with
 * filesystem access needs code execution inside the app's sandbox to abuse the
 * key, not just a file copy.
 */
private fun encode(sealed: ByteArray): String = Base64.getEncoder().encodeToString(sealed)

private fun decode(value: String): ByteArray = Base64.getDecoder().decode(value)

/** A slot name as the bytes the AEAD authenticates. */
private fun label(aad: String): ByteArray = aad.toByteArray(Charsets.UTF_8)

@Suppress("TooManyFunctions")
object DeviceKeyVault {
    private const val TAG = "PD_VAULT"
    private const val KEY_ALIAS = "pd_device_key_wrap"
    private const val KEYSTORE = "AndroidKeyStore"

    /**
     * Whether this build may run on a key that is not in secure hardware.
     *
     * False by default, and the application sets it from `BuildConfig.DEBUG` at process
     * start (`DiaryEnvironment` carries the same fact for the library modules that have no
     * `BuildConfig`). The old behaviour was a catch-all fallback to the TEE: a phone whose
     * StrongBox threw got a software-or-TEE key with one log line, so a silent downgrade
     * was indistinguishable from a normal start (R9-CR-09). A release build now refuses,
     * and a debug build still falls back so a developer's emulator can run at all.
     */
    @Volatile
    var allowNonStrongBoxFallback: Boolean = false

    /** What the Keystore reports about a key, as far as this vault cares. */
    enum class SecurityLevel { STRONGBOX, TRUSTED_ENVIRONMENT, SOFTWARE }

    /**
     * A phone that cannot put the wrapping key in secure hardware is refused, not downgraded.
     *
     * Thrown from [wrappingKey] when StrongBox is unavailable and [allowNonStrongBoxFallback]
     * is false (a release build), and when the Keystore answers with a software key at all.
     */
    class InsecureKeyStore(
        val level: SecurityLevel,
    ) : IllegalStateException("the device wrapping key is $level, refused by a release build")

    /**
     * One authenticated encryption, with the associated data that binds a ciphertext to its slot.
     *
     * The seam exists because Android Keystore does not exist on the JVM: a test cannot ask
     * this phone's hardware key anything, so the *binding* rule ([seal]/[openTagged] and the
     * label they hand the AEAD) is proven against a real AES-GCM key the test owns, and the
     * Keystore half is left to the device test. Production never passes anything but
     * [KeystoreAead] — the parameter is a test seam in the same shape as
     * [DatabaseKeyVault]'s `wrap`/`unwrap`.
     *
     * [encrypt] returns `iv || ciphertext`, so a different implementation must keep that
     * framing to stay compatible with the values already on the phone.
     */
    interface Aead {
        fun encrypt(
            plaintext: ByteArray,
            aad: ByteArray,
        ): ByteArray

        fun decrypt(
            sealed: ByteArray,
            aad: ByteArray,
        ): ByteArray
    }

    /** The production AEAD, over this object's Keystore key. */
    private val keystore: Aead = KeystoreAead(::wrappingKey)

    /** True when the wrapped key can actually be unwrapped on this device. */
    fun isAvailable(): Boolean =
        runCatching {
            wrappingKey()
            true
        }.getOrDefault(false)

    /**
     * The hardware backing of the existing wrapping key, or null when the Keystore is
     * unavailable, holds no key yet, or holds a key not permitted by this build.
     *
     * Reads the live Keystore entry without generating a new key, so callers can report
     * actual runtime hardware backing instead of assuming StrongBox on debug builds.
     */
    fun activeSecurityLevel(): SecurityLevel? =
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry ?: return@runCatching null
            val level = securityLevel(entry)
            level.takeIf { permitted(it, allowNonStrongBoxFallback) }
        }.getOrNull()

    /**
     * The same wrap with a domain label bound into the authenticated data.
     *
     * A wrapping key shared by several files also shares its ciphertext between them: without a
     * label, the encrypted session token could be moved into the slot that holds the encrypted
     * device key and would decrypt there. The label is not a secret — it is the thing that makes
     * a ciphertext valid only in the one slot it was written for (R10-ADV2-01, R12-A2-04).
     *
     * [EMPTY_AAD] is the label the Ed25519 key has always used, so an enrollment wrapped before
     * this existed still unwraps.
     */
    fun wrapWithAad(
        plaintext: ByteArray,
        aad: String,
    ): String = encode(keystore.encrypt(plaintext, label(aad)))

    fun unwrapWithAad(
        wrappedBase64: String,
        aad: String,
    ): ByteArray = keystore.decrypt(decode(wrappedBase64), label(aad))

    /** The label used before domains existed: no bound data. */
    const val EMPTY_AAD = ""

    /**
     * A ciphertext that names the slot it belongs to, in front of the ciphertext itself.
     *
     * The AEAD label alone would be enough *if* every value were written by this build: a label
     * is only checked by deriving the same key and failing the tag, so a transplanted ciphertext
     * fails closed but the failure is indistinguishable from a wrong key, and a legacy value with
     * no label at all would open in whichever slot happened to hand it over. Naming the slot in
     * the value makes the mismatch a fact that can be read, refused and reported before any key
     * work happens (R12-A2-04).
     *
     * Format: `pdkv1:<domain>:<base64(iv||ciphertext)>`. A value with no prefix was written
     * before domains existed and is still opened by [openTagged], which says so.
     */
    private const val SEAL_PREFIX = "pdkv1:"

    /** What one open produced. [legacy] means the value predates domains and should be re-sealed. */
    data class Opened(
        val plaintext: ByteArray,
        val legacy: Boolean,
    )

    /** The value names another slot. Refused before any decryption is attempted. */
    class WrongDomain(
        val bound: String,
        val expected: String,
    ) : Exception("that value belongs to the $bound slot, not to $expected")

    /** Wraps [plaintext] for one slot, naming the slot in the value. */
    fun seal(
        plaintext: ByteArray,
        domain: String,
        aead: Aead = keystore,
    ): String = SEAL_PREFIX + domain + ":" + encode(aead.encrypt(plaintext, label(domain)))

    /**
     * Opens a value written by [seal], and refuses one written for another slot.
     *
     * A value with no slot marker predates domains: it is opened with the empty label — which is
     * what it was written with — and reported as [Opened.legacy] so the caller can write it back
     * sealed. That fallback is the migration, and every store that uses it re-seals on the same
     * read, so the unlabelled form survives exactly one open on a phone that has anything to
     * write.
     */
    fun openTagged(
        value: String,
        domain: String,
        aead: Aead = keystore,
    ): Opened {
        if (!value.startsWith(SEAL_PREFIX)) {
            return Opened(aead.decrypt(decode(value), label(EMPTY_AAD)), legacy = true)
        }
        val remainder = value.removePrefix(SEAL_PREFIX)
        val separator = remainder.indexOf(':')
        require(separator > 0) { "a domain-bound secret has no slot name" }
        val bound = remainder.substring(0, separator)
        if (bound != domain) throw WrongDomain(bound, domain)
        return Opened(aead.decrypt(decode(remainder.substring(separator + 1)), label(domain)), legacy = false)
    }

    /** True when [value] names its slot, i.e. it was written by a build that had domains. */
    fun isDomainBound(value: String): Boolean = value.startsWith(SEAL_PREFIX)

    /**
     * Gets or creates the wrapping key.
     *
     * StrongBox is attempted first because it is a separate security chip; devices without
     * it throw. What happens next is the decision this method owns (R9-CR-09): a release
     * build refuses rather than silently running on a weaker key, and only a debug build
     * falls back to the TEE. A key that the Keystore itself reports as software-backed is
     * refused in every build type, because that is not a fallback, it is a downgrade.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { entry ->
            val level = securityLevel(entry)
            if (!permitted(level, allowNonStrongBoxFallback)) throw InsecureKeyStore(level)
            return entry.secretKey
        }

        return try {
            generate(strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            fallback(e, SecurityLevel.TRUSTED_ENVIRONMENT)
        } catch (e: InsecureKeyStore) {
            throw e
        } catch (e: Exception) {
            fallback(e, SecurityLevel.TRUSTED_ENVIRONMENT)
        }
    }

    /**
     * The one place a weaker key is allowed, and only when [allowNonStrongBoxFallback] says so.
     *
     * Kept separate from [wrappingKey] so the rule reads as one line: a release build gets
     * the exception, a debug build gets a TEE key and a log line saying it is not production.
     */
    private fun fallback(
        cause: Exception,
        level: SecurityLevel,
    ): SecretKey {
        if (!allowNonStrongBoxFallback) {
            Log.e(TAG, "StrongBox unavailable and this build does not allow a fallback", cause)
            throw InsecureKeyStore(level)
        }
        Log.i(TAG, "StrongBox unavailable; using the TEE (debug build only)", cause)
        return generate(strongBox = false)
    }

    /**
     * What the Keystore says about [entry], read from its `KeyInfo`.
     *
     * `KeyInfo.securityLevel` is the platform's own answer (`SECURITY_LEVEL_STRONGBOX`,
     * `..._TRUSTED_ENVIRONMENT`, `..._SOFTWARE`); anything unreadable is treated as the
     * strongest claim the entry could make only if it really says so, so an unknown value
     * is [SecurityLevel.SOFTWARE]. Getting this wrong in the other direction would let a
     * software key pass as hardware.
     */
    private fun securityLevel(entry: KeyStore.SecretKeyEntry): SecurityLevel {
        val key = entry.secretKey
        // KeyInfo is not on SecretKey: the Keystore's SecretKeyFactory answers for it.
        val info =
            runCatching {
                javax.crypto.SecretKeyFactory
                    .getInstance(key.algorithm, KEYSTORE)
                    .getKeySpec(key, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
            }.getOrNull() ?: return SecurityLevel.SOFTWARE
        return securityLevelOf(info.securityLevel)
    }

    /**
     * `KeyInfo.securityLevel` mapped to this vault's answer.
     *
     * An unknown value is [SecurityLevel.SOFTWARE]: only an explicit strong answer may
     * count as one. Kept separate from [securityLevel] so the mapping is testable with the
     * platform's constants and no Keystore.
     */
    fun securityLevelOf(keyInfoSecurityLevel: Int): SecurityLevel =
        when (keyInfoSecurityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> SecurityLevel.STRONGBOX
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> SecurityLevel.TRUSTED_ENVIRONMENT
            else -> SecurityLevel.SOFTWARE
        }

    /**
     * Whether a key at [level] may be used, given whether this build allows a fallback.
     *
     * The rule in one place (R9-CR-09): software is never acceptable; the TEE is acceptable
     * only where the caller said a fallback is allowed (a debug build); StrongBox always is.
     */
    fun permitted(
        level: SecurityLevel,
        allowFallback: Boolean = allowNonStrongBoxFallback,
    ): Boolean =
        when (level) {
            SecurityLevel.STRONGBOX -> true
            SecurityLevel.TRUSTED_ENVIRONMENT -> allowFallback
            SecurityLevel.SOFTWARE -> false
        }

    private fun generate(strongBox: Boolean): SecretKey {
        val builder =
            KeyGenParameterSpec
                .Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // No user-authentication requirement: the guard must be able to read
                // the policy and sign while the phone is simply being used.
                .setUserAuthenticationRequired(false)
                // And explicitly no unlocked-device requirement (R10-ADV2-03). An earlier
                // wave set this on the wrapped database key and deadlocked locked-screen
                // background sync into `CORRUPTED_OR_WIPED`: the guard, the sync worker and the
                // collectors all run while the phone is locked, so a key they cannot use is a
                // phone that stops recording the moment the screen goes dark. The locked-screen
                // boundary is file-based encryption's job (the file is CE storage), not this
                // key's. An interactive-only secret — the local wipe-cancellation PIN, which
                // S0-4A2b adds — gets its own key with this set to true.
                .setUnlockedDeviceRequired(false)

        if (strongBox) {
            builder.setIsStrongBoxBacked(true)
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(builder.build())
        return generator.generateKey()
    }

    /**
     * Destroys the wrapping key: every ciphertext this app wrote becomes unreadable.
     *
     * The answer says whether the entry is really gone, because "erased" is a
     * precondition, not a log line: a caller that proceeds on a Keystore that still holds
     * the key has wiped files and kept access. A missing entry is success (the goal
     * state), and a failure is reported rather than swallowed.
     */
    fun destroy(): Boolean =
        runCatching {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
        }.onFailure { Log.e(TAG, "could not destroy the device wrapping key", it) }
            .isSuccess
}
