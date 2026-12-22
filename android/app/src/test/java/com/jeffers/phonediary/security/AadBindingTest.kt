package com.jeffers.phonediary.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AAD is what makes a ciphertext valid in one slot only (R12-A2-04).
 *
 * The slot name is both written into the value and bound as the AEAD's associated data, and the
 * second half is the one that actually stops a transplant: a value whose slot name was edited to
 * match its new home still fails the tag, because the label the decryptor derives is not the
 * label it was encrypted under.
 *
 * Android Keystore does not exist on the JVM, so this test supplies its own real AES-GCM key
 * through [DeviceKeyVault.Aead] rather than mocking the cipher. Everything above the key is the
 * production code: [DeviceKeyVault.seal] builds the value, [DeviceKeyVault.openTagged] parses it
 * and chooses the label. What is *not* proven here is the Keystore half of the wrap (that the key
 * is non-exportable and hardware-backed); that needs a device, and the instrumented test is
 * where it belongs.
 */
class AadBindingTest {
    /** A real AES-GCM key, in software, with the production framing `iv || ciphertext`. */
    private class SoftwareAead : DeviceKeyVault.Aead {
        val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        override fun encrypt(
            plaintext: ByteArray,
            aad: ByteArray,
        ): ByteArray =
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD(aad)
                iv + doFinal(plaintext)
            }

        override fun decrypt(
            sealed: ByteArray,
            aad: ByteArray,
        ): ByteArray =
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed.copyOfRange(0, IV_BYTES)))
                updateAAD(aad)
                doFinal(sealed.copyOfRange(IV_BYTES, sealed.size))
            }

        /** What a build before domains wrote: the same key, no AAD, no slot marker. */
        fun legacyValue(plaintext: ByteArray): String =
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.ENCRYPT_MODE, key)
                Base64.getEncoder().encodeToString(iv + doFinal(plaintext))
            }
    }

    private val aead = SoftwareAead()
    private val secret = "private-key-bytes".toByteArray()

    @Test
    fun `a value round-trips within its own domain`() {
        val sealed = DeviceKeyVault.seal(secret, VaultDomains.DEVICE_PRIVATE_KEY, aead)

        val opened = DeviceKeyVault.openTagged(sealed, VaultDomains.DEVICE_PRIVATE_KEY, aead)

        assertArrayEquals(secret, opened.plaintext)
        assertFalse("a freshly sealed value is not legacy", opened.legacy)
    }

    @Test
    fun `every domain round-trips and no two produce the same ciphertext`() {
        val sealed = VaultDomains.ALL.map { domain -> domain to DeviceKeyVault.seal(secret, domain, aead) }

        sealed.forEach { (domain, value) ->
            assertArrayEquals(
                "the value written for $domain must open as $domain",
                secret,
                DeviceKeyVault.openTagged(value, domain, aead).plaintext,
            )
        }
        // Same plaintext, same key, different labels: the ciphertexts must all differ. If two
        // were equal the label would not be reaching the AEAD at all.
        assertEquals("each domain must bind its own label", sealed.size, sealed.map { it.second }.toSet().size)
    }

    @Test
    fun `a ciphertext from another domain cannot be decrypted even when its slot name is rewritten`() {
        // The interesting attack: the value's own slot marker is edited to say the target
        // domain, so the parse-time refusal is bypassed and only the AEAD stands in the way.
        val forPush = DeviceKeyVault.seal(secret, VaultDomains.PUSH_ENDPOINT, aead)
        val body = forPush.substringAfter("pdkv1:${VaultDomains.PUSH_ENDPOINT}:")
        val rewritten = "pdkv1:${VaultDomains.DATABASE_KEY}:$body"

        try {
            DeviceKeyVault.openTagged(rewritten, VaultDomains.DATABASE_KEY, aead)
            fail("a ciphertext bound to another domain must not decrypt")
        } catch (expected: AEADBadTagException) {
            // The tag is the refusal: the AAD was different, so the plaintext is not released.
        }
    }

    @Test
    fun `a value naming another domain is refused before any decryption`() {
        // The body is not base64: if the refusal happened after decoding this would fail as a
        // decode error instead of a domain error.
        val foreign = "pdkv1:${VaultDomains.PUSH_ENDPOINT}:not-base64-at-all"

        try {
            DeviceKeyVault.openTagged(foreign, VaultDomains.DATABASE_KEY, aead)
            fail("a transplanted value must be refused")
        } catch (refused: DeviceKeyVault.WrongDomain) {
            assertEquals(VaultDomains.PUSH_ENDPOINT, refused.bound)
            assertEquals(VaultDomains.DATABASE_KEY, refused.expected)
        }
    }

    @Test
    fun `a legacy value opens only under the empty label and is reported as legacy`() {
        val legacy = aead.legacyValue(secret)

        val opened = DeviceKeyVault.openTagged(legacy, VaultDomains.ACCESS_TOKEN, aead)

        assertArrayEquals(secret, opened.plaintext)
        assertTrue("an unlabelled value must be reported so it can be re-sealed", opened.legacy)
        try {
            // The same value, after a caller re-seals it under a slot: the label is now bound,
            // so a later attempt to read it as a legacy value fails instead of silently
            // accepting a labelled ciphertext with no label checked.
            val resealed = DeviceKeyVault.seal(secret, VaultDomains.ACCESS_TOKEN, aead)
            DeviceKeyVault.openTagged(resealed.substringAfter("pdkv1:${VaultDomains.ACCESS_TOKEN}:"), VaultDomains.ACCESS_TOKEN, aead)
            fail("a labelled value must not open as a legacy one")
        } catch (expected: AEADBadTagException) {
            // Empty label against a value sealed under the domain label: refused by the tag.
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
