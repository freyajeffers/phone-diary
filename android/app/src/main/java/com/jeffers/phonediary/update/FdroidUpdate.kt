package com.jeffers.phonediary.update

import com.jeffers.phonediary.admin.RekorTransparency
import com.jeffers.phonediary.admin.RekorVerifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/** One release advertised by the repository's F-Droid v2 index. */
data class FdroidRelease(
    val versionCode: Int,
    val versionName: String,
    val fileName: String,
    val sha256: String,
    val size: Long,
    val signerDigests: Set<String>,
    /**
     * The exact index bytes this release was parsed from and the `entry.jar` outcome that
     * vouches for them. They travel with the release so the gate can re-bind it to the signed
     * document without re-reading a cache path (R9-UP-01); a release built without them has no
     * verifiable origin and the gate refuses it.
     */
    val indexBytes: ByteArray = ByteArray(0),
    val entryJar: FdroidEntryJar.Outcome? = null,
    /** Transparency claim, when the signed index carries one. Absent means no claim. */
    val proof: PackageReleaseProof? = null,
)

/** A fetched index with the exact bytes and the signed entry jar that vouches for them. */
data class VerifiedIndex(
    val json: String,
    val bytes: ByteArray,
    val entryJar: FdroidEntryJar.Outcome,
    val highestAcceptedTimestamp: Long,
)

/** Parser for the small portion of F-Droid index-v2 needed by the self-updater. */
@Suppress("TooManyFunctions") // parsing, proof decoding, and the index membership check
object FdroidUpdateIndex {
    private val json = Json { ignoreUnknownKeys = true }
    private val sha256Pattern = Regex("[0-9a-fA-F]{64}")

    /** Returns the highest valid release whose version code is newer than the installed one. */
    fun newestAvailable(
        index: VerifiedIndex,
        packageName: String,
        currentVersionCode: Int,
        currentVersionName: String,
    ): FdroidRelease? =
        newestAvailable(
            raw = index.json,
            packageName = packageName,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
            indexBytes = index.bytes,
            entryJar = index.entryJar,
        )

    /**
     * Parses an index that was not fetched through [SelfUpdateRepository.fetchVerifiedIndex].
     *
     * Such an index has no verified `entry.jar`, so the releases carry no origin and the release
     * gate refuses them. Production uses the [VerifiedIndex] overload; this exists so a caller
     * that already holds verified bytes elsewhere can pass them in.
     */
    fun newestAvailable(
        raw: String,
        packageName: String,
        currentVersionCode: Int,
        currentVersionName: String,
    ): FdroidRelease? =
        newestAvailable(
            raw = raw,
            packageName = packageName,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
            indexBytes = ByteArray(0),
            entryJar = null,
        )

    private fun newestAvailable(
        raw: String,
        packageName: String,
        currentVersionCode: Int,
        currentVersionName: String,
        indexBytes: ByteArray,
        entryJar: FdroidEntryJar.Outcome?,
    ): FdroidRelease? =
        runCatching {
            val versions =
                json
                    .parseToJsonElement(raw)
                    .jsonObject["packages"]
                    ?.jsonObject
                    ?.get(packageName)
                    ?.jsonObject
                    ?.get("versions")
                    ?.jsonObject
                    ?: return@runCatching null

            val trustedReleases =
                versions.values
                    .mapNotNull { value ->
                        parseRelease(
                            version = value.jsonObject,
                            currentVersionCode = currentVersionCode,
                            currentVersionName = currentVersionName,
                            packageName = packageName,
                            indexBytes = indexBytes,
                            entryJar = entryJar,
                        )
                    }.filter { release ->
                        FdroidIndexVerifier.verifyIndexEntry(
                            release,
                            packageName,
                            currentVersionCode.toLong(),
                        )
                    }
            trustedReleases.maxByOrNull(FdroidRelease::versionCode)
        }.getOrNull()

    private fun parseRelease(
        version: kotlinx.serialization.json.JsonObject,
        currentVersionCode: Int,
        currentVersionName: String,
        packageName: String,
        indexBytes: ByteArray,
        entryJar: FdroidEntryJar.Outcome?,
    ): FdroidRelease? =
        runCatching {
            val manifest = requireNotNull(version["manifest"]?.jsonObject)
            val file = requireNotNull(version["file"]?.jsonObject)
            val signerDigests =
                requireNotNull(manifest["signer"]?.jsonObject?.get("sha256")?.jsonArray)
                    .mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                    .toSet()
            require(signerDigests.isNotEmpty())
            require(signerDigests.all(sha256Pattern::matches))
            val versionCode = requireNotNull(manifest["versionCode"]?.jsonPrimitive?.longOrNull)
            require(versionCode <= Int.MAX_VALUE)

            val fileName = requireNotNull(safeFileName(requireNotNull(file["name"]?.jsonPrimitive?.content)))
            val sha256 = requireNotNull(file["sha256"]?.jsonPrimitive?.content)
            require(sha256Pattern.matches(sha256))
            val size = requireNotNull(file["size"]?.jsonPrimitive?.longOrNull)
            require(size > 0L)
            val versionName =
                requireNotNull(
                    manifest["versionName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                )
            val codeIsNewer = versionCode > currentVersionCode
            require(codeIsNewer)

            FdroidRelease(
                versionCode = versionCode.toInt(),
                versionName = versionName,
                fileName = fileName,
                sha256 = sha256.lowercase(),
                size = size,
                signerDigests = signerDigests,
                indexBytes = indexBytes,
                entryJar = entryJar,
                proof = parseProof(version, packageName, versionCode.toInt(), sha256.lowercase()),
            )
        }.getOrNull()

    /**
     * Reads the optional transparency claim out of one index version entry.
     *
     * The claim is optional because the repository may not publish one yet; when it is present it
     * must be well formed, and a malformed claim is refused rather than silently treated as
     * absent (the gate would fail closed either way, but a parse error here is a visible
     * configuration problem, not a valid release).
     */
    private fun parseProof(
        version: kotlinx.serialization.json.JsonObject,
        packageName: String,
        versionCode: Int,
        apkSha256: String,
    ): PackageReleaseProof? =
        runCatching {
            val root = version["proof"]?.jsonObject ?: return@runCatching null
            val rekor = root["rekor"]?.jsonObject ?: return@runCatching null
            val treeHead = root["treeHead"]?.jsonObject ?: return@runCatching null
            val body = rekor["body"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val set = rekor["set"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val setSignature = rekor["setSignature"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val logId = rekor["logId"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val logIndex = rekor["logIndex"]?.jsonPrimitive?.longOrNull ?: return@runCatching null
            val treeSize = rekor["treeSize"]?.jsonPrimitive?.longOrNull ?: return@runCatching null
            val integratedTime = rekor["integratedTime"]?.jsonPrimitive?.longOrNull ?: return@runCatching null
            val rootHash = rekor["rootHash"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val inclusionPath =
                rekor["inclusionPath"]
                    ?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    .orEmpty()
            val headPayload =
                treeHead["payload"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val headSignature =
                treeHead["signature"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val headSize = treeHead["treeSize"]?.jsonPrimitive?.longOrNull ?: return@runCatching null
            val headRoot = treeHead["rootHash"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null

            PackageReleaseProof(
                packageName = packageName,
                versionCode = versionCode,
                apkSha256 = apkSha256,
                rekor =
                    RekorVerifier.Proof(
                        logIdHex = logId,
                        logIndex = logIndex,
                        treeSize = treeSize,
                        integratedTime = integratedTime,
                        bodyBase64 = body,
                        setPayload = Base64.getDecoder().decode(set),
                        setSignatureBase64 = setSignature,
                        inclusionHashesHex = inclusionPath,
                        rootHashHex = rootHash,
                    ),
                treeHead =
                    RekorTransparency.SignedTreeHead(
                        treeSize = headSize,
                        rootHashHex = headRoot,
                        signedPayload = Base64.getDecoder().decode(headPayload),
                        signatureBase64 = headSignature,
                    ),
            )
        }.getOrNull()

    /** True when the signed index contains exactly this version, archive, filename and signer. */
    fun containsRelease(
        indexBytes: ByteArray,
        packageName: String,
        release: FdroidRelease,
    ): Boolean =
        runCatching {
            val root = Json.parseToJsonElement(String(indexBytes, Charsets.UTF_8)).jsonObject
            val versions =
                root["packages"]
                    ?.jsonObject
                    ?.get(packageName)
                    ?.jsonObject
                    ?.get("versions")
                    ?.jsonObject
                    ?: return@runCatching false
            versions.values.any { value ->
                val version = value.jsonObject
                val manifest = version["manifest"]?.jsonObject ?: return@any false
                val file = version["file"]?.jsonObject ?: return@any false
                val signers =
                    manifest["signer"]
                        ?.jsonObject
                        ?.get("sha256")
                        ?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                        .orEmpty()
                manifest["versionCode"]?.jsonPrimitive?.longOrNull == release.versionCode.toLong() &&
                    file["sha256"]?.jsonPrimitive?.contentOrNull?.equals(release.sha256, ignoreCase = true) == true &&
                    file["name"]?.jsonPrimitive?.contentOrNull?.equals(release.fileName, ignoreCase = true) == true &&
                    signers.isNotEmpty() &&
                    signers.toSet() == release.signerDigests.map { it.lowercase() }.toSet()
            }
        }.getOrDefault(false)

    private data class ParsedVersionName(
        val core: List<String>,
        val preRelease: List<String>?,
    )

    private fun compareVersionNames(
        left: String,
        right: String,
    ): Int {
        val parsedLeft = parseVersionName(left)
        val parsedRight = parseVersionName(right)
        if (parsedLeft != null && parsedRight != null) {
            val coreCount = maxOf(parsedLeft.core.size, parsedRight.core.size)
            for (index in 0 until coreCount) {
                val coreComparison =
                    compareNumeric(
                        parsedLeft.core.getOrElse(index) { "0" },
                        parsedRight.core.getOrElse(index) { "0" },
                    )
                if (coreComparison != 0) return coreComparison
            }
            return comparePreRelease(parsedLeft.preRelease, parsedRight.preRelease)
        }
        return compareNaturalTokens(left, right)
    }

    private fun parseVersionName(value: String): ParsedVersionName? {
        val match =
            Regex("^([0-9]+(?:\\.[0-9]+)*)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$")
                .matchEntire(value.trim())
                ?: return null
        return ParsedVersionName(
            core = match.groupValues[1].split('.'),
            preRelease = match.groupValues[2].takeIf(String::isNotEmpty)?.split('.'),
        )
    }

    private fun comparePreRelease(
        left: List<String>?,
        right: List<String>?,
    ): Int {
        if (left == null && right == null) return 0
        if (left == null) return 1
        if (right == null) return -1
        val count = maxOf(left.size, right.size)
        for (index in 0 until count) {
            if (index >= left.size) return -1
            if (index >= right.size) return 1
            val leftPart = left[index]
            val rightPart = right[index]
            val leftNumeric = leftPart.all(Char::isDigit)
            val rightNumeric = rightPart.all(Char::isDigit)
            val comparison =
                when {
                    leftNumeric && rightNumeric -> compareNumeric(leftPart, rightPart)
                    leftNumeric -> -1
                    rightNumeric -> 1
                    else -> leftPart.compareTo(rightPart, ignoreCase = true)
                }
            if (comparison != 0) return comparison
        }
        return 0
    }

    private fun compareNumeric(
        left: String,
        right: String,
    ): Int {
        val normalizedLeft = left.trimStart('0').ifEmpty { "0" }
        val normalizedRight = right.trimStart('0').ifEmpty { "0" }
        return normalizedLeft.length.compareTo(normalizedRight.length).takeIf { it != 0 }
            ?: normalizedLeft.compareTo(normalizedRight)
    }

    private fun compareNaturalTokens(
        left: String,
        right: String,
    ): Int {
        val leftTokens = Regex("[0-9]+|[A-Za-z]+").findAll(left).map { it.value }.toList()
        val rightTokens = Regex("[0-9]+|[A-Za-z]+").findAll(right).map { it.value }.toList()
        val count = maxOf(leftTokens.size, rightTokens.size)
        for (index in 0 until count) {
            if (index >= leftTokens.size) return -1
            if (index >= rightTokens.size) return 1
            val leftPart = leftTokens[index]
            val rightPart = rightTokens[index]
            val comparison =
                if (leftPart.all(Char::isDigit) && rightPart.all(Char::isDigit)) {
                    compareNumeric(leftPart, rightPart)
                } else {
                    leftPart.compareTo(rightPart, ignoreCase = true)
                }
            if (comparison != 0) return comparison
        }
        return left.compareTo(right, ignoreCase = true)
    }

    private fun safeFileName(name: String): String? {
        val fileName = name.removePrefix("/")
        if (fileName.isBlank() || fileName == "." || fileName == "..") return null
        if (fileName.contains('/') || fileName.contains('\\')) return null
        if (!fileName.endsWith(".apk", ignoreCase = true)) return null
        if (!fileName.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) return null
        return fileName
    }
}

/** SHA-256 and byte-count checks performed before an APK reaches PackageInstaller. */
object FdroidUpdateVerifier {
    private val sha256Pattern = Regex("[0-9a-fA-F]{64}")

    fun matchesShape(expectedSha256: String): Boolean = sha256Pattern.matches(expectedSha256)

    fun matches(
        file: File,
        expectedSha256: String,
        expectedSize: Long,
    ): Boolean =
        file.isFile &&
            file.length() == expectedSize &&
            sha256Hex(file).equals(expectedSha256, ignoreCase = true)

    fun sha256Hex(file: File): String = FileInputStream(file).use(::sha256Hex)

    private fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }
}
