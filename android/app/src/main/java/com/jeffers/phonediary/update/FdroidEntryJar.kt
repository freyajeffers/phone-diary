package com.jeffers.phonediary.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.jar.JarFile

/**
 * The signature that makes the index a statement the repository actually made (R9-UP-01).
 *
 * The phone used to fetch `index-v2.json` and trust it because it arrived over TLS from the
 * right hostname. That is a transport guarantee, not a repository one: any mirror, any
 * mis-issued certificate, any host that answers with a plausible JSON document could name a
 * version and a hash, and the updater would install it. F-Droid's v2 format already answers
 * this — `entry.jar` is a signed JAR whose `entry.json` names the index file and its SHA-256 —
 * and the phone simply never asked for it.
 *
 * The check is in two halves so each is provable on its own:
 *
 * - [verifySignature] proves the JAR was signed by the one certificate the build pins, and that
 *   it carries exactly one signature block (a second signer means somebody else's block sits
 *   alongside the repository's, which is how "the repository signed it" gets stretched);
 * - [accept] proves the index bytes the phone is about to parse are the ones that signature
 *   named — by hash and by length — and that the entry is not older than the last one this
 *   phone accepted.
 */
object FdroidEntryJar {
    const val ENTRY_JAR_NAME: String = "entry.jar"
    const val ENTRY_JSON_NAME: String = "entry.json"
    const val INDEX_NAME: String = "/index-v2.json"
    const val MAX_ENTRY_JAR_BYTES: Long = 1024L * 1024L
    const val MAX_ENTRY_JSON_BYTES: Int = 512 * 1024

    private const val SIGNATURE_SUFFIX = ".SF"

    private val sha256Pattern = Regex("[0-9a-fA-F]{64}")
    private val json = Json { ignoreUnknownKeys = true }

    /** What the signed entry says about the index it vouches for. */
    data class IndexClaim(
        val fileName: String,
        val sha256: String,
        val size: Long,
        val timestamp: Long,
    )

    sealed interface Outcome {
        data class Signed(
            val claim: IndexClaim,
            /** The certificate the JAR was signed with, as a lowercase hex SHA-256. */
            val signerSha256: String,
        ) : Outcome

        data class Refused(
            val reason: String,
            val detail: String? = null,
        ) : Outcome
    }

    /**
     * Verifies the JAR's own signature and reads the index claim out of it.
     *
     * `JarFile(file, true)` verifies each manifest digest as the entry is read, so the
     * `entry.json` bytes this returns are the bytes that were signed. A JAR with no signature
     * block, a broken digest, or a block that does not cover the entry all throw or come back
     * without certificates, and every one of those is a refusal.
     */
    @Suppress("TooGenericExceptionCaught") // a JAR can fail verification in many ways, all refusals
    fun verifySignature(
        entryJar: File,
        pinnedSignerSha256: String,
    ): Outcome {
        if (!entryJar.isFile || entryJar.length() !in 1..MAX_ENTRY_JAR_BYTES) {
            return Outcome.Refused("entry_jar_missing_or_oversized")
        }
        if (!sha256Pattern.matches(pinnedSignerSha256)) {
            return Outcome.Refused("entry_jar_pin_malformed")
        }
        return try {
            JarFile(entryJar, true).use { jar ->
                val entry = jar.getJarEntry(ENTRY_JSON_NAME) ?: return Outcome.Refused("entry_json_absent")
                val bytes =
                    jar.getInputStream(entry).use { input ->
                        boundedRead(input, MAX_ENTRY_JSON_BYTES)
                            ?: return Outcome.Refused("entry_json_oversized")
                    }
                val certificates = entry.certificates.orEmpty().filterIsInstance<X509Certificate>()
                val digests = certificates.map(::certificateDigest)
                val blocks = countSignatureBlocks(jar)
                when {
                    digests.isEmpty() -> Outcome.Refused("entry_jar_unsigned")
                    digests.size != 1 -> Outcome.Refused("entry_jar_multiple_signers")
                    blocks != 1 -> Outcome.Refused("entry_jar_multiple_signature_blocks")
                    !digests[0].equals(pinnedSignerSha256, ignoreCase = true) ->
                        Outcome.Refused("entry_jar_signer_not_pinned")
                    else -> parseClaim(bytes, digests[0])
                }
            }
        } catch (error: SecurityException) {
            Outcome.Refused("entry_jar_signature_invalid", error.javaClass.simpleName)
        } catch (error: IOException) {
            Outcome.Refused("entry_jar_unreadable", error.javaClass.simpleName)
        } catch (error: RuntimeException) {
            Outcome.Refused("entry_jar_malformed", error.javaClass.simpleName)
        }
    }

    /**
     * The index bytes this phone will parse must be the ones the signed entry named.
     *
     * @param highestAcceptedTimestamp the newest entry this phone has already accepted, so an
     *   older index cannot be served as a fresh one — a rollback is the cheap version of an
     *   attack: serve yesterday's signed index, whose APK hashes are all still valid.
     */
    @Suppress("ReturnCount") // one refusal per check; the codes are the diagnostic
    fun accept(
        outcome: Outcome,
        indexBytes: ByteArray,
        highestAcceptedTimestamp: Long,
    ): Outcome {
        val signed = outcome as? Outcome.Signed ?: return outcome
        val claim = signed.claim
        if (!claim.fileName.removePrefix("/").equals(INDEX_NAME.removePrefix("/"), ignoreCase = true)) {
            return Outcome.Refused("entry_jar_names_another_index", claim.fileName)
        }
        if (claim.size != indexBytes.size.toLong()) {
            return Outcome.Refused("index_size_differs_from_entry", "${claim.size} != ${indexBytes.size}")
        }
        val actual = sha256Hex(indexBytes)
        if (!actual.equals(claim.sha256, ignoreCase = true)) {
            return Outcome.Refused("index_sha256_differs_from_entry", actual)
        }
        if (claim.timestamp in 1..highestAcceptedTimestamp) {
            return Outcome.Refused("index_is_older_than_the_last_accepted", claim.timestamp.toString())
        }
        return signed
    }

    /**
     * At most [limit] bytes, or null when the stream holds more.
     *
     * `InputStream.readNBytes` is API 33 and this app still supports API 31, so the loop is the
     * same contract without the version: read into a buffer one byte larger than the ceiling, and
     * treat a filled buffer as oversized rather than as a truncated read.
     */
    internal fun boundedRead(
        input: InputStream,
        limit: Int,
    ): ByteArray? {
        val buffer = ByteArray(limit + 1)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return if (total > limit) null else buffer.copyOf(total)
    }

    private fun countSignatureBlocks(jar: JarFile): Int =
        jar.entries().asSequence().count { entry ->
            val name = entry.name.uppercase()
            name.startsWith("META-INF/") && name.endsWith(SIGNATURE_SUFFIX)
        }

    private fun parseClaim(
        entryJson: ByteArray,
        signerSha256: String,
    ): Outcome =
        runCatching {
            val root = json.parseToJsonElement(String(entryJson, Charsets.UTF_8)).jsonObject
            val index = root["index"]?.jsonObject ?: error("entry.json has no index")
            Outcome.Signed(claimOf(index, root), signerSha256)
        }.getOrElse { error ->
            Outcome.Refused("entry_json_unreadable", error.javaClass.simpleName)
        }

    private fun claimOf(
        index: JsonObject,
        root: JsonObject,
    ): IndexClaim {
        val name = index["name"]?.jsonPrimitive?.contentOrNull ?: error("index name missing")
        val sha256 = index["sha256"]?.jsonPrimitive?.contentOrNull ?: error("index sha256 missing")
        require(sha256Pattern.matches(sha256)) { "index sha256 is malformed" }
        val size = index["size"]?.jsonPrimitive?.longOrNull ?: error("index size missing")
        require(size > 0L) { "index size is not positive" }
        val timestamp = root["timestamp"]?.jsonPrimitive?.longOrNull ?: error("entry timestamp missing")
        require(timestamp > 0L) { "entry timestamp is not positive" }
        return IndexClaim(name, sha256.lowercase(), size, timestamp)
    }

    private fun certificateDigest(certificate: X509Certificate): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(certificate.encoded)
            .joinToString("") { byte -> "%02x".format(byte) }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }
}
