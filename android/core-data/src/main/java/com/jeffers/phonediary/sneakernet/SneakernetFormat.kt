package com.jeffers.phonediary.sneakernet

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The container a sneakernet bundle travels in.
 *
 * A sneakernet transfer is the one path where the file leaves the two parties who own the
 * data: it is written to a USB stick, a camera roll, a chat attachment, or a printer's
 * inbox. So the file is the trust boundary. It is encrypted with a passphrase the parent
 * types on both ends, which means the carrier — Google Drive, a messaging app, the
 * teenager's own laptop — learns nothing from it, and a modified file fails to open
 * rather than opening differently.
 *
 * Format, fixed and self-describing:
 *
 *     "PDSN" | version(1) | mode(1) | iterations(4, big-endian) | salt(16) | iv(12) |
 *     AES-256-GCM ciphertext+tag
 *
 * The header is the AEAD's associated data, so the iteration count and salt a file
 * declares are the ones it was encrypted with: lowering the count in a copied file
 * invalidates the tag instead of weakening the key.
 *
 * Key derivation is PBKDF2-HMAC-SHA256. It is not the strongest password KDF available,
 * but it is the one every platform this project already ships on implements identically,
 * and a bundle the phone cannot open is worse than one that is merely good. The portal's
 * `portal/src/lib/sneakernet.js` derives the same key with the same parameters, and
 * `sneakernet-parity-vectors.json` pins the bytes both sides must produce.
 */
object SneakernetFormat {
    const val VERSION: Int = 1
    const val MODE_PASSPHRASE: Int = 1

    /**
     * PBKDF2 iterations. High enough to cost a guesser real time, low enough that a
     * mid-range phone opens a bundle in well under a second.
     */
    const val ITERATIONS: Int = 200_000

    /**
     * The band a file's declared iteration count must fall inside (R12-A2-05).
     *
     * The count is read from the file, and the header is only authenticated *after* the key is
     * derived with it — so a file that declares `Int.MAX_VALUE` is a CPU denial of service on the
     * child's phone, and one that declares `1` is a file whose key was stretched almost not at
     * all. The header's AEAD tag does not save this: the tag is checked with the key the count
     * produces, and producing it is the attack.
     *
     * The floor is a hundred thousand because a bundle that costs a modern phone under a
     * tenth of a second to open is a bundle an attacker can brute-force in bulk; the ceiling is
     * the portal's own constant with room to raise it once, so raising the default does not
     * require a format change.
     */
    const val MIN_ITERATIONS: Int = 100_000

    const val MAX_ITERATIONS: Int = 600_000

    const val SALT_BYTES: Int = 16
    const val IV_BYTES: Int = 12
    private const val KEY_BITS: Int = 256
    private const val TAG_BITS: Int = 128

    /** The shortest passphrase accepted. Twelve characters is a sentence, not a word. */
    const val MIN_PASSPHRASE_LENGTH: Int = 12

    private val MAGIC = byteArrayOf('P'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte(), 'N'.code.toByte())

    /** Header size: everything the AEAD authenticates but does not encrypt. */
    const val HEADER_BYTES: Int = 4 + 2 + 4 + SALT_BYTES + IV_BYTES

    /** A file that is not a bundle this app wrote, or one whose header is damaged. */
    class NotBundle(
        message: String,
    ) : Exception(message)

    /** The file is a bundle, but not one this passphrase opens. */
    class WrongPassphrase : Exception("That passphrase does not open this bundle.")

    /** What a container says about itself, read without a key. */
    data class Header(
        val version: Int,
        val mode: Int,
        val iterations: Int,
        val salt: ByteArray,
        val iv: ByteArray,
    )

    /** Reads the header only, so a wrong file costs nothing to reject. */
    fun inspect(container: ByteArray): Header {
        if (container.size <= HEADER_BYTES || !container.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw NotBundle("That file is not a Phone Diary bundle.")
        }
        val version = container[4].toInt() and 0xFF
        if (version != VERSION) throw NotBundle("That bundle was written by a newer version of the app.")
        val mode = container[5].toInt() and 0xFF
        if (mode != MODE_PASSPHRASE) throw NotBundle("That bundle uses a kind of key this app cannot open.")
        val iterations =
            ((container[6].toInt() and 0xFF) shl 24) or
                ((container[7].toInt() and 0xFF) shl 16) or
                ((container[8].toInt() and 0xFF) shl 8) or
                (container[9].toInt() and 0xFF)
        if (iterations < 1) throw NotBundle("That bundle declares no key derivation.")
        return Header(
            version = version,
            mode = mode,
            iterations = iterations,
            salt = container.copyOfRange(10, 10 + SALT_BYTES),
            iv = container.copyOfRange(10 + SALT_BYTES, 10 + SALT_BYTES + IV_BYTES),
        )
    }

    /**
     * Writes [plaintext] into a container.
     *
     * [salt] and [iv] are parameters only so the cross-platform parity test can pin exact
     * bytes; every production caller leaves them to their defaults, which are random.
     */
    fun seal(
        plaintext: ByteArray,
        passphrase: CharArray,
        salt: ByteArray = randomBytes(SALT_BYTES),
        iv: ByteArray = randomBytes(IV_BYTES),
        iterations: Int = ITERATIONS,
    ): ByteArray {
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "a bundle passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
        }
        // The count is authenticated in the header and clamped in the derivation, so a writer
        // that asked for something outside the band would seal a file it cannot open itself.
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "a bundle declares between $MIN_ITERATIONS and $MAX_ITERATIONS key-stretching rounds"
        }
        require(salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
        require(iv.size == IV_BYTES) { "iv must be $IV_BYTES bytes" }
        val header = headerBytes(iterations, salt, iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        return header + cipher.doFinal(plaintext)
    }

    /**
     * Opens a container, or throws [NotBundle] / [WrongPassphrase].
     *
     * @throws NotBundle when the file's declared key-stretching count is outside
     *   [MIN_ITERATIONS]..[MAX_ITERATIONS] — refused rather than clamped, because a file that
     *   asks for something this build would never write is a file this build did not write.
     */
    fun open(
        container: ByteArray,
        passphrase: CharArray,
    ): ByteArray {
        val header = inspect(container)
        requireAcceptableIterations(header.iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveKey(passphrase, header.salt, header.iterations),
            GCMParameterSpec(TAG_BITS, header.iv),
        )
        cipher.updateAAD(headerBytes(header.iterations, header.salt, header.iv))
        return try {
            cipher.doFinal(container, HEADER_BYTES, container.size - HEADER_BYTES)
        } catch (expected: javax.crypto.AEADBadTagException) {
            // A wrong passphrase and a tampered file are the same failure by design: the
            // tag is the only thing that can tell, and both must look like "cannot open".
            throw WrongPassphrase()
        }
    }

    /**
     * Refuses a declared iteration count this build would never write.
     *
     * Separate from [clampIterations] on purpose: [clampIterations] is the arithmetic guard
     * inside [deriveKey], and this is the answer a person sees. Both exist because a count read
     * from a file is the one input to key derivation that an attacker controls.
     */
    fun requireAcceptableIterations(iterations: Int) {
        if (iterations in MIN_ITERATIONS..MAX_ITERATIONS) return
        throw NotBundle(
            "That bundle asks for $iterations key-stretching rounds, which this app does not " +
                "accept (it writes $ITERATIONS).",
        )
    }

    /**
     * The count actually used to derive a key, whatever the file asked for.
     *
     * The last line of defence rather than the only one: even if a future caller skips
     * [requireAcceptableIterations], derivation cannot be made to cost more than [MAX_ITERATIONS]
     * rounds, and cannot be made trivially cheap either.
     */
    fun clampIterations(iterations: Int): Int = iterations.coerceIn(MIN_ITERATIONS, MAX_ITERATIONS)

    /** The exact header both sides authenticate. */
    fun headerBytes(
        iterations: Int,
        salt: ByteArray,
        iv: ByteArray,
    ): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        MAGIC.copyInto(header, 0)
        header[4] = VERSION.toByte()
        header[5] = MODE_PASSPHRASE.toByte()
        header[6] = (iterations ushr 24).toByte()
        header[7] = (iterations ushr 16).toByte()
        header[8] = (iterations ushr 8).toByte()
        header[9] = iterations.toByte()
        salt.copyInto(header, 10)
        iv.copyInto(header, 10 + SALT_BYTES)
        return header
    }

    private fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int,
    ): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, clampIterations(iterations), KEY_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    fun randomBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        SecureRandom().nextBytes(bytes)
        return bytes
    }
}
