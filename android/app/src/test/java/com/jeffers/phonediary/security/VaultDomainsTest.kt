package com.jeffers.phonediary.security

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * One slot per secret, read from the code rather than from a convention (R12-A2-04).
 *
 * The phone keeps a single hardware-backed wrapping key, so without a slot name every
 * ciphertext it holds opens in every other field: the session token pasted into the field
 * that holds the signing key, the break-glass seed pasted into the push endpoint. The three
 * rules that make a transplant impossible are therefore pinned here, and each one is checked
 * where it would actually break:
 *
 *  - [VaultDomains] names a distinct label per store, so two secrets can never share a slot;
 *  - `openTagged` refuses a value that names another slot **before** it decodes or decrypts
 *    anything, so the refusal is a fact about the value rather than a failed tag that reads
 *    like a wrong key;
 *  - no `src/main` file outside [DeviceKeyVault] spells `wrapWithAad`/`unwrapWithAad`, and no
 *    `seal`/`openTagged` call site passes a label literal — an unlabelled write is the hole,
 *    and a second way to write one would reopen it one call site at a time.
 */
class VaultDomainsTest {
    @Test
    fun `every store has its own slot label`() {
        assertEquals("a duplicated label is one slot shared by two secrets", VaultDomains.ALL.size, VaultDomains.ALL.toSet().size)
        VaultDomains.ALL.forEach { label ->
            assertTrue("a blank label binds nothing", label.isNotBlank())
            assertTrue("a label is a name, not a sentence about the value: $label", label.length <= 64)
            assertFalse("a label must not carry a separator that splits the value it prefixes: $label", label.contains(':'))
        }
    }

    @Test
    fun `a value written for another slot is refused before any key work`() {
        // The body after the slot name is deliberately not base64: if the refusal happened after
        // decoding (or after the Keystore was asked for a key) this would fail differently.
        val foreign = "pdkv1:${VaultDomains.PUSH_ENDPOINT}:not-base64-at-all"

        try {
            DeviceKeyVault.openTagged(foreign, VaultDomains.DEVICE_PRIVATE_KEY)
            fail("a transplanted ciphertext must not open in another slot")
        } catch (refused: DeviceKeyVault.WrongDomain) {
            assertEquals(VaultDomains.PUSH_ENDPOINT, refused.bound)
            assertEquals(VaultDomains.DEVICE_PRIVATE_KEY, refused.expected)
        }
    }

    @Test
    fun `an unlabelled value is reported as legacy rather than as this slot`() {
        assertFalse(
            "a value with no slot marker predates domains and must be re-sealed on read",
            DeviceKeyVault.isDomainBound("QUJDREVGRw=="),
        )
        assertTrue(DeviceKeyVault.isDomainBound("pdkv1:${VaultDomains.DATABASE_KEY}:QUJDREVGRw=="))
    }

    @Test
    fun `no store can write or read an unlabelled secret`() {
        val offenders =
            allMainSources()
                .filter { file -> file.name != "DeviceKeyVault.kt" }
                .filter { file ->
                    val code = codeOnly(file.readText())
                    code.contains("wrapWithAad") || code.contains("unwrapWithAad")
                }.map { file -> file.name }
        assertTrue("only DeviceKeyVault may reach the unlabelled wrap: $offenders", offenders.isEmpty())
    }

    @Test
    fun `every seal and every open names a slot constant`() {
        // A label in the value position is a slot nobody declared: the first argument is the
        // secret, so the second one starting with a quote is a literal label.
        val literalLabel = Regex("""DeviceKeyVault\.(seal|openTagged)\(\s*[^,()]+,\s*"""")
        val offenders =
            allMainSources().flatMap { file ->
                val code = codeOnly(file.readText())
                literalLabel.findAll(code).map { match -> file.name }.toList()
            }
        assertTrue("a literal slot label is a slot VaultDomains does not own: $offenders", offenders.isEmpty())

        val callSites =
            allMainSources().count { file ->
                codeOnly(file.readText()).contains("DeviceKeyVault.seal(") ||
                    codeOnly(file.readText()).contains("DeviceKeyVault.openTagged(")
            }
        assertTrue("the scan must see the stores it is about (found $callSites)", callSites >= 2)
    }
}
