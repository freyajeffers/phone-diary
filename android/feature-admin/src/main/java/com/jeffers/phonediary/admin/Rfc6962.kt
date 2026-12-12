package com.jeffers.phonediary.admin

import java.security.MessageDigest

/**
 * RFC 6962 / RFC 9162 Merkle inclusion proofs.
 *
 * A Rekor entry is only worth as much as the proof that it is *in* the log, and that proof is a
 * list of sibling hashes plus a tree head the log signed. The verification is small enough to do
 * exactly — and it has to be exact, because the alternative (trusting the entry's own claim that
 * it was logged) is the same as not having a log.
 *
 * Interior nodes are `SHA-256(0x01 || left || right)` and leaves are `SHA-256(0x00 || leaf)`, with
 * the two prefixes making a second-preimage between a leaf and a node impossible.
 */
object Rfc6962 {
    private const val LEAF_PREFIX = 0x00
    private const val NODE_PREFIX = 0x01

    fun leafHash(leaf: ByteArray): ByteArray = sha256(byteArrayOf(LEAF_PREFIX.toByte()) + leaf)

    fun nodeHash(
        left: ByteArray,
        right: ByteArray,
    ): ByteArray = sha256(byteArrayOf(NODE_PREFIX.toByte()) + left + right)

    /**
     * The root that [auditPath] implies for the leaf at [leafIndex] in a tree of [treeSize].
     *
     * Following RFC 9162 §2.1.3.2: walk the path, hashing the sibling on the left when the index
     * is odd or the node is the last in its level, then halve index and size. A path that is too
     * long, too short, or describes a position outside the tree produces a root that does not
     * match, so the caller compares against the signed tree head rather than trusting this.
     */
    @Suppress("ReturnCount") // a malformed path is a refusal at each point it is visible
    fun rootFromAuditPath(
        leaf: ByteArray,
        leafIndex: Long,
        treeSize: Long,
        auditPath: List<ByteArray>,
    ): ByteArray? {
        if (leafIndex < 0 || treeSize <= 0 || leafIndex >= treeSize) return null
        var hash = leafHash(leaf)
        var index = leafIndex
        var size = treeSize - 1
        for (sibling in auditPath) {
            if (sibling.isEmpty() || size == 0L) return null
            if ((index and 1L) == 1L || index == size) {
                hash = nodeHash(sibling, hash)
                // The last leaf on a level is not paired with a sibling: the path continues
                // upwards from the parent it shares with the empty side of the tree, which is
                // what these extra shifts walk past (RFC 9162 §2.1.3.2 step 3.b.ii).
                if ((index and 1L) == 0L) {
                    while (index != 0L && (index and 1L) == 0L) {
                        index = index shr 1
                        size = size shr 1
                    }
                }
            } else {
                hash = nodeHash(hash, sibling)
            }
            index = index shr 1
            size = size shr 1
        }
        // A path that ends with levels still to climb cannot describe this leaf.
        return if (size == 0L) hash else null
    }

    fun verifyInclusion(
        leaf: ByteArray,
        leafIndex: Long,
        treeSize: Long,
        auditPath: List<ByteArray>,
        rootHash: ByteArray,
    ): Boolean {
        val computed = rootFromAuditPath(leaf, leafIndex, treeSize, auditPath) ?: return false
        return MessageDigest.isEqual(computed, rootHash)
    }

    fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0 || hex.isEmpty() || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            return null
        }
        return ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { byte -> "%02x".format(byte) }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
