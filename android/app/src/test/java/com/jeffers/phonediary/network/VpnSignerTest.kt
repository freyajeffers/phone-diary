package com.jeffers.phonediary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-AN-03: a package name is not a publisher.
 *
 * Lockdown hands the phone's entire network path to whatever app owns the configured name.
 * The coordinator checked only that such a package was installed, so the moment the real VPN
 * went missing the next app to claim its name became the phone's only route to the network —
 * selected by whoever installed it.
 *
 * These are the decisions, without a package manager: what a digest is allowed to look like,
 * and what the phone does with one that is absent, wrong, or ambiguous.
 */
class VpnSignerTest {
    private val key = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"

    @Test
    fun `a digest is compared without the punctuation tools print`() {
        // apksigner, keytool and the portal each print the same key differently; a colon
        // must not be the reason a phone loses its VPN.
        val colonHex = key.uppercase().chunked(2).joinToString(":")
        assertEquals(key, VpnSigner.normalise(colonHex))
        assertEquals(key, VpnSigner.normalise(key.uppercase()))
        assertEquals(key, VpnSigner.normalise("  $key  "))
        assertEquals(key, VpnSigner.normalise(key.chunked(2).joinToString(" ")))
    }

    @Test
    fun `anything that is not a digest is refused rather than repaired`() {
        assertNull(VpnSigner.normalise(null))
        assertNull(VpnSigner.normalise(""))
        assertNull(VpnSigner.normalise("not-a-digest"))
        assertNull(VpnSigner.normalise(key.dropLast(1)))
        assertNull(VpnSigner.normalise(key + "00"))
        assertNull(VpnSigner.normalise("z".repeat(64)))
    }

    @Test
    fun `the pinned signer is accepted`() {
        assertTrue(VpnSigner.verdict(key, listOf(key.uppercase())).accepted)
        assertTrue(VpnSigner.verdict(key.uppercase(), listOf(key)).accepted)
    }

    @Test
    fun `an unpinned VPN is refused`() {
        val verdict = VpnSigner.verdict(null, listOf(key))
        assertFalse(verdict.accepted)
        assertEquals(VpnSigner.REASON_NOT_PINNED, verdict.reason)
        assertEquals(VpnSigner.REASON_NOT_PINNED, VpnSigner.verdict("", listOf(key)).reason)
        assertEquals(VpnSigner.REASON_NOT_PINNED, VpnSigner.verdict("nonsense", listOf(key)).reason)
    }

    @Test
    fun `a different key is refused`() {
        val other = "0".repeat(64)
        val verdict = VpnSigner.verdict(key, listOf(other))
        assertFalse(verdict.accepted)
        assertEquals(VpnSigner.REASON_MISMATCH, verdict.reason)
    }

    @Test
    fun `a package with two signers is refused, because the answer is ambiguous`() {
        val verdict = VpnSigner.verdict(key, listOf(key, key))
        assertFalse(verdict.accepted)
        assertEquals(VpnSigner.REASON_NOT_SINGLE, verdict.reason)
    }

    @Test
    fun `an unreadable signer list is a refusal, not a pass`() {
        assertEquals(VpnSigner.REASON_NOT_INSTALLED, VpnSigner.verdict(key, emptyList()).reason)
        // A digest the platform returned in a shape this build does not understand must not
        // silently drop out of the comparison and leave one 'matching' signer behind.
        assertEquals(VpnSigner.REASON_MISMATCH, VpnSigner.verdict(key, listOf("garbage")).reason)
    }

    @Test
    fun `the sha of known bytes is stable`() {
        // The empty-string digest, so a change in the hashing itself fails here.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            VpnSigner.sha256(ByteArray(0)),
        )
    }
}
