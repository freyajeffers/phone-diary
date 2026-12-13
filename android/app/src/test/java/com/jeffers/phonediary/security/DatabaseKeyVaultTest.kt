package com.jeffers.phonediary.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Base64

/**
 * The fail-closed decisions around the database key, without Android Keystore.
 *
 * Keystore does not exist on the JVM, so `wrap`/`unwrap` are injected here. What is being
 * tested is not the wrapping — `DeviceKeyVault`'s test and the device test cover that —
 * but the rule around it: a key is created only when there is no key **and** no database,
 * and every other state answers [DatabaseKeyState.CorruptedOrWiped] instead of minting a
 * fresh key over ciphertext that would then be unreadable forever.
 */
@RunWith(RobolectricTestRunner::class)
class DatabaseKeyVaultTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun keyFile(): File = File(context.noBackupFilesDir, DatabaseKeyVault.FILE_NAME)

    private fun hex(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun `a new key is created once and reused`() {
        val first =
            DatabaseKeyVault.loadOrCreate(
                context,
                databaseExists = false,
                wrap = { hex(it) },
                unwrap = ::decode,
            )
        assertTrue(first is DatabaseKeyState.Ready)
        val key = (first as DatabaseKeyState.Ready).key
        assertEquals(32, key.size)
        assertTrue("the wrapped key must be on disk", keyFile().exists())
        assertEquals("the file must hold what `wrap` produced, not the bare key", hex(key), keyFile().readText())

        val second =
            DatabaseKeyVault.loadOrCreate(
                context,
                databaseExists = true,
                wrap = { error("must not wrap again") },
                unwrap = ::decode,
            )
        assertArrayEquals(key, (second as DatabaseKeyState.Ready).key)
    }

    @Test
    fun `an unwrappable key refuses to start a new database`() {
        keyFile().writeText("not ciphertext from this Keystore")

        val state =
            DatabaseKeyVault.loadOrCreate(
                context,
                databaseExists = false,
                wrap = { error("must not mint a replacement") },
                unwrap = { throw IllegalStateException("Keystore entry is gone") },
            )

        assertEquals(DatabaseKeyState.CorruptedOrWiped, state)
        assertEquals("the unreadable key must be left where it is", "not ciphertext from this Keystore", keyFile().readText())
    }

    @Test
    fun `a database without its key is not opened with a new one`() {
        val state =
            DatabaseKeyVault.loadOrCreate(
                context,
                databaseExists = true,
                wrap = { error("must not mint a key beside a database") },
                unwrap = { error("there is nothing to unwrap") },
            )

        assertEquals(DatabaseKeyState.CorruptedOrWiped, state)
        assertFalse("no key may be created for an existing database", keyFile().exists())
    }

    @Test
    fun `a key of the wrong length is rejected`() {
        keyFile().writeText(hex(ByteArray(16)))

        val state =
            DatabaseKeyVault.loadOrCreate(
                context,
                databaseExists = false,
                wrap = { hex(it) },
                unwrap = ::decode,
            )

        assertEquals(DatabaseKeyState.CorruptedOrWiped, state)
    }

    /** The fake Keystore reports every value as already slot-bound: nothing to re-seal here. */
    private fun decode(text: String): DeviceKeyVault.Opened =
        DeviceKeyVault.Opened(Base64.getDecoder().decode(text), legacy = false)
}
