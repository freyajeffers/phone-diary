package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Reads the parent's pinned binaries out of a policy document (R9-UP-03).
 *
 * It lives beside [ManagedDevicePolicy] rather than inside it because the companion object there
 * is already at the file's function budget, and because parsing a gate is a small rule that can be
 * read on its own: a gate is `(package, version code, one or more hashes)`, and anything that does
 * not read as exactly that is dropped.
 *
 * Dropping is the important half. A gate that cannot be parsed must never widen what the phone
 * will install, so a missing package name, an unreadable version code, or a hash that is not
 * SHA-256-shaped removes the gate — it does not fall back to "no gate", which for the phone's own
 * package would mean "the repository's word is enough".
 */
internal object PackageReleaseGates {
    private const val KEY = "package_release_gates"
    private val sha256Pattern = Regex("[0-9a-fA-F]{64}")

    /**
     * Both shapes a policy may carry: an array of gate objects (the documented form) and an object
     * keyed by package name (which reads better hand-written). A gate named twice keeps the last
     * one, because a policy is a document and the later entry is the newer statement.
     */
    fun parse(update: JsonObject?): Map<String, ManagedDevicePolicy.ReleaseGate> {
        val raw = update?.get(KEY) ?: return emptyMap()
        val gates =
            when (raw) {
                is JsonArray -> raw.mapNotNull { element -> (element as? JsonObject)?.toGate(null) }
                is JsonObject -> raw.entries.mapNotNull { (name, value) -> (value as? JsonObject)?.toGate(name) }
                else -> emptyList()
            }
        return gates.associateBy(ManagedDevicePolicy.ReleaseGate::packageName)
    }

    private fun JsonObject.toGate(keyedName: String?): ManagedDevicePolicy.ReleaseGate? =
        runCatching {
            val name = requireNotNull(string("package") ?: string("package_name") ?: keyedName).trim()
            require(ManagedDevicePolicy.validPackage(name))
            val versionCode =
                requireNotNull((this["version_code"] ?: this["versionCode"])?.jsonPrimitive?.longOrNull)
            require(versionCode in 1L..Int.MAX_VALUE.toLong())
            val hashes = approvedHashes()
            require(hashes.isNotEmpty())
            ManagedDevicePolicy.ReleaseGate(
                packageName = name,
                versionCode = versionCode.toInt(),
                apkSha256s = hashes,
                expiresAt = string("expires_at")?.takeIf(String::isNotBlank),
            )
        }.getOrNull()

    /**
     * Every hash the parent approved for this package at this version.
     *
     * `apk_sha256` names one archive; `allowed_apk_sha256` names several, which is what a parent
     * needs when a build was published twice under the same version code (a reproducible rebuild,
     * a mirror that re-signed nothing). Either or both may appear; anything else shape-wise is
     * ignored rather than throwing away a gate that also carries a readable hash.
     */
    private fun JsonObject.approvedHashes(): Set<String> {
        val single = string("apk_sha256")?.lowercase()?.takeIf(sha256Pattern::matches)
        val many =
            (this["allowed_apk_sha256"] as? JsonArray)
                .orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
                .filter(sha256Pattern::matches)
        return (listOfNotNull(single) + many).toSet()
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
