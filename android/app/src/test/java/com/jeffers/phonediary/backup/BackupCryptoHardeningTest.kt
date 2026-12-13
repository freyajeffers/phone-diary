package com.jeffers.phonediary.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * R10-ADV2-03: version 2 of the backup container.
 *
 * Two changes, and one promise: the passphrase work factor is now 600,000 iterations, the
 * header is authenticated as associated data so the mode and salt cannot be rewritten, and a
 * version 1 file still opens — because a backup is the artifact that has to outlive the phone
 * that wrote it.
 */
class BackupCryptoHardeningTest {
    private val passphrase = "correct horse battery".toCharArray()
    private val plaintext = """{"schema":1,"device":"pd-1"}""".toByteArray()
    private val key = ByteArray(32) { (it * 7).toByte() }

    @Test
    fun `a new container declares version two`() {
        assertEquals(2, BackupCrypto.inspect(BackupCrypto.seal(plaintext, passphrase)).version)
        assertEquals(2, BackupCrypto.inspect(BackupCrypto.sealWithKey(plaintext, key)).version)
    }

    @Test
    fun `rewriting the header breaks the tag`() {
        // The mode byte and the salt are both inside the authenticated data now. Flipping one
        // used to give a different key or a different mode with no way to tell it had happened.
        val sealed = BackupCrypto.seal(plaintext, passphrase)
        val saltStart = 4 + 2
        val tampered = sealed.copyOf()
        tampered[saltStart] = (tampered[saltStart] + 1).toByte()
        try {
            BackupCrypto.open(tampered, passphrase)
            fail("a rewritten salt must not open")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // AEAD refusal, which is the point
        }
    }

    @Test
    fun `a version one backup still opens`() {
        // Built exactly as the previous build wrote them: 210,000 iterations, no associated data.
        val legacy = legacySeal(plaintext, passphrase)
        val envelope = BackupCrypto.inspect(legacy)
        assertEquals(1, envelope.version)
        assertEquals(BackupCrypto.Mode.PASSPHRASE, envelope.mode)
        assertArrayEquals(plaintext, BackupCrypto.open(legacy, passphrase))
    }

    @Test
    fun `the passphrase path charges six hundred thousand iterations`() {
        // A behavioural assertion rather than a reflection on a constant: deriving the key from
        // the container with the documented parameters must be what opens it, and the cheaper
        // 210,000 must not.
        val sealed = BackupCrypto.seal(plaintext, passphrase)
        val saltStart = 4 + 2
        val ivStart = saltStart + 16
        val salt = sealed.copyOfRange(saltStart, ivStart)
        val iv = sealed.copyOfRange(ivStart, ivStart + 12)
        val body = sealed.copyOfRange(ivStart + 12, sealed.size)

        val expensive = derive(passphrase, salt, 600_000)
        val header = sealed.copyOfRange(0, ivStart + 12)
        assertArrayEquals(plaintext, decrypt(expensive, iv, header, body))

        val cheap = derive(passphrase, salt, 210_000)
        try {
            decrypt(cheap, iv, header, body)
            fail("210,000 iterations must not open a version 2 container")
        } catch (expected: Exception) {
            // expected
        }
    }

    private fun legacySeal(
        plaintext: ByteArray,
        passphrase: CharArray,
    ): ByteArray {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val iv = ByteArray(12) { (it + 11).toByte() }
        val header =
            byteArrayOf('P'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), 1, 0) +
                salt + iv
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, derive(passphrase, salt, 210_000), GCMParameterSpec(128, iv))
        return header + cipher.doFinal(plaintext)
    }

    private fun derive(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int,
    ): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(encoded, "AES")
    }

    private fun decrypt(
        key: SecretKeySpec,
        iv: ByteArray,
        header: ByteArray,
        body: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(header)
        return cipher.doFinal(body)
    }

    @Test
    fun `a header claiming an unknown version is refused before any key is used`() {
        val sealed = BackupCrypto.seal(plaintext, passphrase).copyOf()
        sealed[4] = 9
        try {
            BackupCrypto.inspect(sealed)
            fail("format 9 is not a backup this build reads")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.contains("formats"))
        }
    }
}
