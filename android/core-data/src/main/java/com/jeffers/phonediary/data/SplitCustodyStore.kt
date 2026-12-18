package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.security.ParentCosignVerifier
import com.jeffers.phonediary.security.ParentCosignature
import com.jeffers.phonediary.security.ParentCustodyCheck
import com.jeffers.phonediary.security.PinnedParentKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Two named rows of the encrypted store, as the ledger needs them. */
interface CustodyLedger {
    fun value(name: String): String?

    fun put(values: Map<String, String>)

    /**
     * Deletes rows by name.
     *
     * A re-pair into another household must drop the previous family's latch and pinned keys,
     * and there is no way to express "unset" as a value: an empty key list would still leave
     * the latch set, and `load()` treats a latch OR keys as latched. Deleting both is the only
     * way back to an unlatched store.
     */
    fun remove(names: Collection<String>)
}

/** The `meta` table of the SQLCipher database; a write is one transaction, not two rows. */
class MetaCustodyLedger(
    private val database: PhoneDiaryDatabase,
) : CustodyLedger {
    override fun value(name: String): String? = database.meta().value(name)

    override fun put(values: Map<String, String>) {
        database.runInTransaction(
            Runnable {
                values.forEach { (name, value) -> database.meta().put(MetaRow(name, value)) }
            },
        )
    }

    override fun remove(names: Collection<String>) {
        if (names.isEmpty()) return
        database.runInTransaction(
            Runnable {
                database.meta().deleteNames(names.toList())
            },
        )
    }
}

/** Resolves the database on first use, so installing this store never opens it on the main thread. */
private class ContextCustodyLedger(
    private val context: Context,
) : CustodyLedger {
    private fun database(): PhoneDiaryDatabase = DiaryDatabase.get(context)

    override fun value(name: String): String? = database().meta().value(name)

    override fun put(values: Map<String, String>) {
        val database = database()
        database.runInTransaction(
            Runnable {
                values.forEach { (name, value) -> database.meta().put(MetaRow(name, value)) }
            },
        )
    }

    override fun remove(names: Collection<String>) {
        if (names.isEmpty()) return
        val database = database()
        database.runInTransaction(
            Runnable {
                database.meta().deleteNames(names.toList())
            },
        )
    }
}

/**
 * The device's half of split custody: one one-way latch and the parent keys allowed to co-sign.
 *
 * Both live in the SQLCipher store's `meta` table, so they are ciphertext on disk under the
 * database key [com.jeffers.phonediary.security.DatabaseKeyVault] wraps in the Keystore — the
 * same protection the queue and the signed policy have. They are deliberately not in
 * `device.json`: a restore or a reset that replaced that file must not be able to move custody,
 * and [BackupService.neverRestoredKeys] refuses both names in any payload.
 *
 * The rules, in the order the threats they close are named:
 *
 *  1. **Latching is one-way.** Nothing here writes `false`; [PolicyCustody] said false is a
 *     refusal ([UNLATCH_REFUSED]) even when a server signature is valid. A policy that could
 *     switch custody off would make the whole contract voluntary.
 *  2. **The first pin needs the parent's own signature.** A policy that latches carries the
 *     keys in its body, and the co-signature it also carries must verify against one of those
 *     keys over that very body. The server's signature is checked by [PolicyAcceptance] before
 *     this commit is called, so the first pin is 2-of-2 as well, not trust-on-first-use.
 *  3. **Replacing a key needs both keys.** Once latched, a different key set is written only
 *     when the co-signature verifies against a key that was *already* pinned — the signal a
 *     server-only rotation cannot produce. The incoming list is never trusted on its own.
 */
class SplitCustodyStore(
    private val ledger: CustodyLedger,
) {
    constructor(context: Context) : this(ContextCustodyLedger(context.applicationContext))

    constructor(database: PhoneDiaryDatabase) : this(MetaCustodyLedger(database))

    data class State(
        val latched: Boolean,
        val pinnedKeys: List<PinnedParentKey>,
    )

    /**
     * The stored facts.
     *
     * An unreadable key list throws rather than reading as "no keys": a store that cannot be
     * read must not answer a question about custody in the permissive direction. [CustodyLatch]
     * turns the throw into "latched", and [PinnedParentKeys] turns it into "no key can co-sign".
     */
    fun load(): State {
        val declared = ledger.value(KEY_LATCHED) == "true"
        val keys = decode(ledger.value(KEY_KEYS))
        return State(latched = declared || keys.isNotEmpty(), pinnedKeys = keys)
    }

    fun latched(): Boolean = load().latched

    fun pinnedKeys(): List<PinnedParentKey> = load().pinnedKeys

    /**
     * Provisioning's entry point: pin keys and latch.
     *
     * Unlatching is impossible, and replacing an already pinned set here is refused — a
     * provisioning ceremony has no existing key to prove itself with, so it is exactly the
     * caller that must not be allowed to rotate one.
     *
     * @return null when the store now holds these keys, otherwise a stable refusal.
     */
    fun latch(keys: List<PinnedParentKey>): String? {
        if (!keysValid(keys)) return KEYS_INVALID
        val state = load()
        if (state.latched) return if (sameKeys(state.pinnedKeys, keys)) null else ALREADY_LATCHED
        write(keys)
        return null
    }

    /**
     * Drops the latch and every pinned key, in one transaction.
     *
     * Called when this phone re-pairs into a different household: the previous family's keys
     * must not be able to co-sign for the new one, and a latch from the old family would refuse
     * the new family's exports until someone manually reset the phone. A same-device,
     * same-family re-pair keeps both — that is continuity, not a leak, and it is why the caller
     * asks only when the household or the device changed.
     */
    fun clearCustody() {
        ledger.remove(listOf(KEY_LATCHED, KEY_KEYS))
    }

    /**
     * Applies the custody block of a policy that has already passed signature verification.
     *
     * @param canonicalText the exact body the server signed and the parent co-signed.
     * @return null when custody is satisfied (unchanged or committed), otherwise a stable reason.
     */
    fun commit(
        custody: PolicyCustody,
        canonicalText: String,
        cosignature: ParentCosignature?,
    ): String? {
        val state = load()
        if (!custody.latched) return if (state.latched) UNLATCH_REFUSED else null
        if (!keysValid(custody.keys)) return KEYS_INVALID
        if (!state.latched) return latchFromPolicy(custody.keys, canonicalText, cosignature)
        if (sameKeys(state.pinnedKeys, custody.keys)) return null
        return replaceKeys(state.pinnedKeys, custody.keys, canonicalText, cosignature)
    }

    private fun latchFromPolicy(
        keys: List<PinnedParentKey>,
        canonicalText: String,
        cosignature: ParentCosignature?,
    ): String? {
        val key = keys.firstOrNull { it.parentKeyId == cosignature?.parentKeyId }
        if (ParentCosignVerifier.verify(cosignature, key, canonicalText) != null) {
            return ParentCustodyCheck.MISSING_OR_INVALID
        }
        write(keys)
        return null
    }

    /** A replacement is authorised by the key it removes, not by the key it adds. */
    private fun replaceKeys(
        existing: List<PinnedParentKey>,
        replacement: List<PinnedParentKey>,
        canonicalText: String,
        cosignature: ParentCosignature?,
    ): String? {
        val authorising = existing.firstOrNull { it.parentKeyId == cosignature?.parentKeyId }
        if (ParentCosignVerifier.verify(cosignature, authorising, canonicalText) != null) {
            return ParentCustodyCheck.MISSING_OR_INVALID
        }
        write(replacement)
        return null
    }

    private fun write(keys: List<PinnedParentKey>) {
        ledger.put(mapOf(KEY_LATCHED to "true", KEY_KEYS to encode(keys)))
    }

    private fun encode(keys: List<PinnedParentKey>): String =
        buildJsonArray {
            keys.forEach { key ->
                add(
                    buildJsonObject {
                        put("parent_key_id", key.parentKeyId)
                        put("scheme", key.scheme)
                        put("public_key_pem", key.publicKeyPem)
                        put("rp_id", key.rpId)
                    },
                )
            }
        }.toString()

    private fun decode(raw: String?): List<PinnedParentKey> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = Json.parseToJsonElement(raw).jsonArray
        return array.map { element ->
            val key = element.jsonObject
            PinnedParentKey(
                parentKeyId = key["parent_key_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                scheme = key["scheme"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                publicKeyPem = key["public_key_pem"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                rpId = key["rp_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
    }

    private fun keysValid(keys: List<PinnedParentKey>): Boolean =
        keys.isNotEmpty() &&
            keys.map { it.parentKeyId }.toSet().size == keys.size &&
            keys.all { key ->
                key.parentKeyId.isNotBlank() &&
                    key.scheme in PinnedParentKey.SCHEMES &&
                    key.publicKeyPem.contains("PUBLIC KEY") &&
                    (key.scheme != PinnedParentKey.SCHEME_WEBAUTHN_ES256 || key.rpId.isNotBlank())
            }

    private fun sameKeys(
        left: List<PinnedParentKey>,
        right: List<PinnedParentKey>,
    ): Boolean {
        val leftIds = left.map { it.parentKeyId }.sorted()
        val rightIds = right.map { it.parentKeyId }.sorted()
        return leftIds == rightIds && left.toSet() == right.toSet()
    }

    companion object {
        const val KEY_LATCHED: String = "split_custody_latched"
        const val KEY_KEYS: String = "pinned_parent_keys"
        const val ALREADY_LATCHED: String = "custody_already_latched"
        const val KEYS_INVALID: String = "custody_keys_invalid"
        const val UNLATCH_REFUSED: String = "custody_unlatch_refused"
        const val STORE_UNAVAILABLE: String = "custody_store_unavailable"

        /**
         * Fills the process-wide seams from the store.
         *
         * Called once from `Application.onCreate`, before any policy can be applied. The
         * readers are lazy, so this call itself does not open the database.
         */
        fun install(context: Context) {
            val store = SplitCustodyStore(context)
            CustodyLatch.install { store.load().latched }
            PinnedParentKeys.install { store.load().pinnedKeys }
            CustodyCommit.install { custody, canonical, cosignature ->
                store.commit(custody, canonical, cosignature)
            }
        }

        /** Back to a fresh, unlatched phone; used by tests. */
        fun reset() {
            CustodyLatch.reset()
            PinnedParentKeys.reset()
            CustodyCommit.reset()
        }
    }
}

/**
 * Where a verified policy's custody block is committed (W12-02C).
 *
 * The same seam pattern as [CustodyLatch] and [PinnedParentKeys], and for the same reason:
 * [PolicyAcceptance] is a pure object that both the network and the sneakernet path call, so
 * the store that needs a `Context` is installed beside it at startup. Until it is installed a
 * policy that asks to latch is refused rather than applied without pinning — the one direction
 * a missing store must never take.
 */
object CustodyCommit {
    @Volatile
    private var handler: ((PolicyCustody, String, ParentCosignature?) -> String?)? = null

    fun install(commit: (PolicyCustody, String, ParentCosignature?) -> String?) {
        handler = commit
    }

    fun reset() {
        handler = null
    }

    fun commit(
        custody: PolicyCustody,
        canonicalText: String,
        cosignature: ParentCosignature?,
    ): String? {
        val commit = handler
        if (commit != null) return commit(custody, canonicalText, cosignature)
        return if (custody.latched) SplitCustodyStore.STORE_UNAVAILABLE else null
    }
}
