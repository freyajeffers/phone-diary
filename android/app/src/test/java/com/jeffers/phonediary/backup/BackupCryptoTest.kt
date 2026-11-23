package com.jeffers.phonediary.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The backup carries a device's private key, so these tests are about the container
 * refusing things: a wrong passphrase, a wrong key, a tampered byte, a foreign file.
 */
class BackupCryptoTest {
    private val passphrase = "correct horse battery".toCharArray()
    private val plaintext = """{"device":"pd-123","history":"months of diary"}""".toByteArray()
    private val key = ByteArray(32) { it.toByte() }

    // --- passphrase mode: for a family that wants a backup the server cannot read

    @Test
    fun `a sealed backup opens with the same passphrase`() {
        val sealed = BackupCrypto.seal(plaintext, passphrase)
        assertArrayEquals(plaintext, BackupCrypto.open(sealed, passphrase))
    }

    @Test
    fun `the same plaintext never produces the same container twice`() {
        val a = BackupCrypto.seal(plaintext, passphrase)
        val b = BackupCrypto.seal(plaintext, passphrase)
        // Fresh salt and IV per seal; identical output would mean a reused nonce.
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `a wrong passphrase is refused without revealing anything`() {
        val sealed = BackupCrypto.seal(plaintext, passphrase)
        try {
            BackupCrypto.open(sealed, "wrong horse battery".toCharArray())
            fail("a wrong passphrase must not decrypt")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }

    @Test
    fun `a short passphrase is rejected rather than silently accepted`() {
        try {
            BackupCrypto.seal(plaintext, "short".toCharArray())
            fail("a five-character passphrase must not be allowed to protect a private key")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("at least"))
        }
    }

    // --- key mode: the default, because the key lives in Supabase

    @Test
    fun `a key-sealed backup opens with the same key`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key)
        assertArrayEquals(plaintext, BackupCrypto.openWithKey(sealed, key))
    }

    @Test
    fun `a different key cannot open it`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key)
        try {
            BackupCrypto.openWithKey(sealed, ByteArray(32) { 99 })
            fail("a different key must not decrypt")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // the same refusal as a wrong passphrase, deliberately
        }
    }

    @Test
    fun `the two modes cannot be mistaken for each other`() {
        // A mode byte, so a key-sealed file never opens as a passphrase-sealed one.
        val keySealed = BackupCrypto.sealWithKey(plaintext, key)
        try {
            BackupCrypto.open(keySealed, passphrase)
            fail("key mode must not open as passphrase mode")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // expected
        }

        val passphraseSealed = BackupCrypto.seal(plaintext, passphrase)
        try {
            BackupCrypto.openWithKey(passphraseSealed, key)
            fail("passphrase mode must not open as key mode")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // expected
        }
    }

    // --- properties shared by both modes

    @Test
    fun `a single flipped byte is refused in both modes`() {
        val keySealed = BackupCrypto.sealWithKey(plaintext, key)
        keySealed[keySealed.size - 1] = (keySealed[keySealed.size - 1] + 1).toByte()
        try {
            BackupCrypto.openWithKey(keySealed, key)
            fail("tampered key-mode ciphertext must not decrypt")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // GCM tag is the point
        }

        val passphraseSealed = BackupCrypto.seal(plaintext, passphrase)
        passphraseSealed[passphraseSealed.size - 1] =
            (passphraseSealed[passphraseSealed.size - 1] + 1).toByte()
        try {
            BackupCrypto.open(passphraseSealed, passphrase)
            fail("tampered passphrase-mode ciphertext must not decrypt")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // expected
        }
    }

    @Test
    fun `a file that is not ours is refused`() {
        try {
            BackupCrypto.open("not a backup at all, just text".toByteArray(), passphrase)
            fail("a foreign file must not decrypt")
        } catch (expected: BackupCrypto.WrongPassphrase) {
            // magic header check
        }
    }

    @Test
    fun `the file names itself, so an import can be checked before decryption`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key)
        val digest = BackupService.sha256Hex(sealed)
        assertTrue(digest.matches(Regex("^[0-9a-f]{64}$")))
        // The same bytes hash the same on the server's side of the comparison.
        assertTrue(digest == BackupService.sha256Hex(sealed.copyOf()))
    }
}

class BackupPrefTest {
    @Test
    fun `every supported preference type survives a round trip`() {
        val values =
            listOf<Any>(
                true,
                42,
                42L,
                1.5f,
                "a string with spaces",
                setOf("one", "two"),
            )

        values.forEach { original ->
            // Thrown rather than fail(): JUnit's fail returns Unit, which defeats
            // the null check's narrowing.
            val pref: BackupPref =
                BackupPref.of(original)
                    ?: throw AssertionError("no encoding for ${original::class}")
            val decoded = BackupPref.decode(pref)
            assertTrue("$original round-tripped as $decoded", original == decoded)
        }
    }

    @Test
    fun `an empty string set survives`() {
        val pref = BackupPref.of(emptySet<String>())!!
        assertTrue(BackupPref.decode(pref) == emptySet<String>())
    }

    @Test
    fun `an unknown type is dropped rather than mistyped`() {
        assertNull(BackupPref.of(StringBuilder("not supported")))
    }

    @Test
    fun `a value that does not parse is dropped`() {
        // A corrupted or hand-edited backup must not crash the import.
        assertNull(BackupPref.decode(BackupPref("i", "not-a-number")))
    }
}
