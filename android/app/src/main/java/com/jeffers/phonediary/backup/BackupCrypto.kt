package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.PersonFacing
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sealing a backup with a passphrase.
 *
 * Why this exists at all: a debug build and a release build of this app share
 * `com.jeffers.phonediary` but not a signing key, so Android refuses to install one
 * over the other and the only way across is uninstall → data gone. The backup is the
 * migration path, which means it carries the device's private key — so it is
 * encrypted with something the user knows, never stored beside the file.
 *
 * Format, deliberately boring and self-describing:
 *
 *     "PDBK" | version(1) | mode(1) | salt(16) | iv(12) | AES-256-GCM ciphertext+tag
 *
 * Two modes, because the key has two possible homes:
 *
 *   0  passphrase — PBKDF2-HMAC-SHA256 with a high iteration count. Kept for the case
 *      where a family wants a backup the server cannot read.
 *   1  key — the 32-byte key Supabase holds for this device. This is the default: a
 *      passphrase a parent has to remember is a backup that cannot be opened in two
 *      years, on a new phone, at the moment it matters.
 *
 * Both are AES-256-GCM, so a modified file fails the same way a wrong key does.
 */
object BackupCrypto {
    private val MAGIC = byteArrayOf('P'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private const val VERSION: Byte = 1
    private const val MODE_PASSPHRASE: Byte = 0
    private const val MODE_KEY: Byte = 1

    /** Which key a container is sealed under. The byte is in the header, not a guess. */
    enum class Mode {
        PASSPHRASE,
        KEY,
    }

    /** What a container says about itself, read without any key being involved. */
    data class Envelope(
        val version: Int,
        val mode: Mode,
        /** Ciphertext and GCM tag, in bytes. */
        val bodyBytes: Int,
    )

    /**
     * A file that cannot be a backup this app wrote or can read.
     *
     * Separate from [WrongPassphrase] on purpose: this one is decided before a key is
     * used, so it is the one refusal that can happen without spending anything.
     */
    class NotBackup(
        message: String,
    ) : Exception(message),
        PersonFacing

    /**
     * Reads the header only.
     *
     * The restore path calls this before it asks the server for the device's backup
     * key, because that request spends a parent's one-time code and a code spent on a
     * foreign or truncated file is a code a parent has to issue again. Everything the
     * header declares — the magic, the format version, the mode, the size — is
     * checkable for free.
     */
    fun inspect(container: ByteArray): Envelope {
        val header = MAGIC.size + 2 + SALT_BYTES + IV_BYTES
        if (container.size <= header || !container.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw NotBackup("That file is not a Phone Diary backup.")
        }
        val version = container[MAGIC.size].toInt() and 0xFF
        if (version != VERSION.toInt()) {
            throw NotBackup("That backup uses format $version; this build reads format ${VERSION.toInt()}.")
        }
        val mode =
            when (container[MAGIC.size + 1]) {
                MODE_KEY -> Mode.KEY
                MODE_PASSPHRASE -> Mode.PASSPHRASE
                else -> throw NotBackup("That file is not a Phone Diary backup.")
            }
        return Envelope(version = version, mode = mode, bodyBytes = container.size - header)
    }

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256

    /** Minimum passphrase length enforced by the UI and re-checked here. */
    const val MIN_PASSPHRASE_LENGTH = 10

    class WrongPassphrase(
        cause: Throwable? = null,
    ) : Exception("The passphrase does not open this backup", cause)

    /** Seals with the key Supabase holds for the device. The default path. */
    fun sealWithKey(
        plaintext: ByteArray,
        keyMaterial: ByteArray,
    ): ByteArray {
        require(keyMaterial.size >= 16) { "backup key material is too short" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyFromMaterial(keyMaterial, salt), GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plaintext)

        return MAGIC + byteArrayOf(VERSION, MODE_KEY) + salt + iv + sealed
    }

    // AEAD decryption fails through several unrelated exception types; all of them mean
    // "wrong key", and distinguishing them to the caller would leak which check failed.
    @Suppress("TooGenericExceptionCaught")
    fun openWithKey(
        container: ByteArray,
        keyMaterial: ByteArray,
    ): ByteArray {
        val (salt, iv, body) = split(container, MODE_KEY)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyFromMaterial(keyMaterial, salt), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(body)
        } catch (e: Exception) {
            // AEAD failure is the normal path for a wrong passphrase; the cause is kept
            // so a support case can tell a wrong passphrase from a corrupt file.
            throw WrongPassphrase(e)
        }
    }

    /**
     * Derives the AES key from the server-held material and this file's salt. A plain
     * SHA-256 rather than PBKDF2: the material is 32 random bytes, not a guessable
     * password, so there is nothing to stretch — the salt is there to keep two files
     * from sharing a key.
     */
    private fun keyFromMaterial(
        keyMaterial: ByteArray,
        salt: ByteArray,
    ): SecretKeySpec {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(keyMaterial)
        digest.update(salt)
        digest.update("phone-diary-backup-v1".toByteArray())
        return SecretKeySpec(digest.digest(), "AES")
    }

    private fun split(
        container: ByteArray,
        mode: Byte,
    ): Triple<ByteArray, ByteArray, ByteArray> {
        val header = MAGIC.size + 2 + SALT_BYTES + IV_BYTES
        if (container.size <= header) throw WrongPassphrase()
        if (!container.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw WrongPassphrase()
        if (container[MAGIC.size] != VERSION) throw WrongPassphrase()
        if (container[MAGIC.size + 1] != mode) throw WrongPassphrase()

        val saltStart = MAGIC.size + 2
        val ivStart = saltStart + SALT_BYTES
        val bodyStart = ivStart + IV_BYTES
        return Triple(
            container.copyOfRange(saltStart, ivStart),
            container.copyOfRange(ivStart, bodyStart),
            container.copyOfRange(bodyStart, container.size),
        )
    }

    /** @return the sealed container, safe to write to disk or storage. */
    fun seal(
        plaintext: ByteArray,
        passphrase: CharArray,
    ): ByteArray {
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
        }

        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plaintext)

        return MAGIC + byteArrayOf(VERSION, MODE_PASSPHRASE) + salt + iv + sealed
    }

    /**
     * @throws WrongPassphrase when the container is not ours, is damaged, or the
     *         passphrase is wrong — the three are deliberately indistinguishable, so
     *         a wrong guess learns nothing about the contents.
     *
     * Same as openWithKey: a wrong passphrase is one outcome to the person holding the file.
     */
    @Suppress("TooGenericExceptionCaught")
    fun open(
        container: ByteArray,
        passphrase: CharArray,
    ): ByteArray {
        val (salt, iv, body) = split(container, MODE_PASSPHRASE)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(body)
        } catch (e: Exception) {
            // AEAD failure is the normal path for a wrong passphrase; it must not look
            // like a crash, and it must not leak whether the file was even ours. The
            // cause is kept so support can tell a wrong passphrase from a corrupt file.
            throw WrongPassphrase(e)
        }
    }

    private fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
    ): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val key = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(key, "AES")
    }
}
