package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.ParentCosignature
import com.jeffers.phonediary.security.PinnedParentKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64

/**
 * W12-02C: the one-way latch and the rule that a key set can only be replaced by the key it
 * replaces. Every case is run against the real store over an in-memory ledger so the rules are
 * tested rather than the storage; the SQLCipher ledger itself is a two-row transaction.
 */
class SplitCustodyStoreTest {
    @Test
    fun `latching is one-way and a second provisioning latch cannot replace the keys`() {
        val store = store()
        val first = listOf(key("parent-a"), key("parent-b"))

        assertNull(store.latch(first))
        assertTrue(store.load().latched)
        assertEquals(first.map { it.parentKeyId }, store.load().pinnedKeys.map { it.parentKeyId })

        assertEquals(SplitCustodyStore.ALREADY_LATCHED, store.latch(listOf(key("parent-c"))))
        assertNull("the same ceremony run twice is idempotent", store.latch(first))
        assertEquals(
            SplitCustodyStore.UNLATCH_REFUSED,
            store.commit(PolicyCustody(latched = false, keys = emptyList()), "canonical", null),
        )
        assertTrue(store.load().latched)
    }

    @Test
    fun `the first latch applied by a policy needs a parent signature over that very body`() {
        val store = store()
        val custody = PolicyCustody(latched = true, keys = listOf(key("parent-a"), key("parent-b")))
        val canonical = """{"device_owner":{"split_custody":{"latched":true}}}"""

        assertEquals(
            "missing_or_invalid_parent_cosignature",
            store.commit(custody, canonical, null),
        )
        assertTrue("a refused first latch must not pin anything", !store.load().latched)

        val signed = cosignature("parent-a", canonical)
        assertNull(store.commit(custody, canonical, signed))
        assertTrue(store.load().latched)
    }

    @Test
    fun `a replacement is authorised by a key that was already pinned, not by the new one`() {
        val store = store()
        val initial = listOf(key("parent-a"), key("parent-b"))
        assertNull(store.latch(initial))
        val rotated = listOf(key("parent-a"), key("parent-c"))
        val canonical = """{"device_owner":{"split_custody":{"latched":true}}}"""

        assertEquals(
            "missing_or_invalid_parent_cosignature",
            store.commit(PolicyCustody(latched = true, keys = rotated), canonical, cosignature("parent-c", canonical)),
        )
        assertNull(store.commit(PolicyCustody(latched = true, keys = rotated), canonical, cosignature("parent-a", canonical)))
        assertEquals(
            setOf("parent-a", "parent-c"),
            store
                .load()
                .pinnedKeys
                .map { it.parentKeyId }
                .toSet(),
        )
    }

    @Test
    fun `an unchanged key list needs no second signature at the store boundary`() {
        val store = store()
        val keys = listOf(key("parent-a"))
        assertNull(store.latch(keys))

        assertNull(store.commit(PolicyCustody(latched = true, keys = keys), "canonical", null))
    }

    @Test
    fun `an unreadable key list is a failure, not an empty phone`() {
        val ledger = MemoryLedger(mutableMapOf(SplitCustodyStore.KEY_KEYS to "{not-json"))

        assertThrows(Exception::class.java) { SplitCustodyStore(ledger).load() }
    }

    @Test
    fun `a malformed or duplicated key list is refused`() {
        val store = store()

        assertEquals(SplitCustodyStore.KEYS_INVALID, store.latch(emptyList()))
        assertEquals(SplitCustodyStore.KEYS_INVALID, store.latch(listOf(key("same"), key("same"))))
        assertEquals(SplitCustodyStore.KEYS_INVALID, store.latch(listOf(key("x", scheme = "rsa_pkcs1"))))
        assertEquals(
            SplitCustodyStore.KEYS_INVALID,
            store.latch(listOf(key("web", scheme = PinnedParentKey.SCHEME_WEBAUTHN_ES256, rpId = ""))),
        )
        assertTrue(!store.load().latched)
    }

    @Test
    fun `clearing custody removes the latch and every pinned key so a new household can latch`() {
        val store = store()
        assertNull(store.latch(listOf(key("parent-a"), key("parent-b"))))
        assertTrue(store.load().latched)

        store.clearCustody()

        assertFalse(
            "the old family's latch must not refuse the new household's exports",
            store.load().latched,
        )
        assertTrue("no old key may remain a co-signer", store.load().pinnedKeys.isEmpty())
        assertNull("the new household can latch its own key", store.latch(listOf(key("parent-c"))))
        assertEquals(listOf("parent-c"), store.load().pinnedKeys.map { it.parentKeyId })
    }

    @Test
    fun `clearing an empty custody store is harmless`() {
        val store = store()
        store.clearCustody()
        assertFalse(store.load().latched)
        assertTrue(store.load().pinnedKeys.isEmpty())
    }

    private fun store(): SplitCustodyStore = SplitCustodyStore(MemoryLedger())

    private val parentKeys = mutableMapOf<String, KeyPair>()

    private fun parentKey(id: String): KeyPair = parentKeys.getOrPut(id) { Ed25519.keyPairGenerator().generateKeyPair() }

    private fun key(
        id: String,
        scheme: String = PinnedParentKey.SCHEME_ED25519,
        rpId: String = "",
    ): PinnedParentKey = PinnedParentKey(id, scheme, pem(parentKey(id).public), rpId)

    private fun cosignature(
        keyId: String,
        canonical: String,
    ): ParentCosignature {
        val parent = parentKey(keyId)
        val signature =
            Ed25519.signature().run {
                initSign(parent.private)
                update(canonical.toByteArray(Charsets.UTF_8))
                sign()
            }
        return ParentCosignature(
            parentKeyId = keyId,
            scheme = PinnedParentKey.SCHEME_ED25519,
            signatureB64 = Base64.getEncoder().encodeToString(signature),
            challengeB64Url =
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())),
        )
    }

    private fun pem(publicKey: PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded) +
            "\n-----END PUBLIC KEY-----"

    private class MemoryLedger(
        private val rows: MutableMap<String, String> = mutableMapOf(),
    ) : CustodyLedger {
        override fun value(name: String): String? = rows[name]

        override fun put(values: Map<String, String>) {
            rows.putAll(values)
        }

        override fun remove(names: Collection<String>) {
            names.forEach { rows.remove(it) }
        }
    }
}
