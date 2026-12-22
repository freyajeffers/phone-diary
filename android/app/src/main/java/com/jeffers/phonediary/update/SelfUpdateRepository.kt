package com.jeffers.phonediary.update

import android.content.Context
import com.jeffers.phonediary.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.net.ssl.HttpsURLConnection

private fun checkContentLength(
    actualSize: Long,
    expectedSize: Long,
) {
    require(actualSize <= FdroidIndexVerifier.MAX_APK_BYTES) { "repository APK is too large" }
    require(actualSize < 0L || actualSize == expectedSize) {
        "repository APK length disagrees with its index"
    }
}

private const val INDEX_MAX_BYTES = 10L * 1024 * 1024
private const val APK_MAX_BYTES = FdroidIndexVerifier.MAX_APK_BYTES
private const val NETWORK_TIMEOUT_MS = 20_000

internal object SelfUpdateRepository {
    const val INDEX_URL = SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL + "index-v2.json"

    /**
     * Fetches the index the way F-Droid publishes it: the signed `entry.jar` first, then the
     * index it names, then a check that the bytes are that index (R9-UP-01).
     *
     * A raw `index-v2.json` is never trusted — the document itself carries no signature, so
     * fetching it alone means trusting whoever answered the request. Everything the phone acts
     * on (versions, hashes, sizes) arrives through the JAR's claim.
     */
    fun fetchVerifiedIndex(
        context: Context,
        repositoryBaseUrl: String = SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL,
    ): VerifiedIndex {
        val base = trustedRepositoryBaseUrl(repositoryBaseUrl)
        val entryJarBytes = fetchBytes(base + FdroidEntryJar.ENTRY_JAR_NAME, FdroidEntryJar.MAX_ENTRY_JAR_BYTES)
        val entryJar = spoolEntryJar(context, entryJarBytes)
        return try {
            val signed = FdroidEntryJar.verifySignature(entryJar, FdroidIndexVerifier.PINNED_ENTRY_SIGNER_SHA256)
            val indexBytes = fetchBytes(base + "index-v2.json", INDEX_MAX_BYTES)
            val freshness = IndexFreshness(context)
            when (val verdict = FdroidEntryJar.accept(signed, indexBytes, freshness.highestTimestamp())) {
                is FdroidEntryJar.Outcome.Signed -> {
                    freshness.record(verdict.claim.timestamp)
                    VerifiedIndex(
                        json = String(indexBytes, StandardCharsets.UTF_8),
                        bytes = indexBytes,
                        entryJar = verdict,
                        highestAcceptedTimestamp = verdict.claim.timestamp,
                    )
                }

                is FdroidEntryJar.Outcome.Refused ->
                    throw SecurityException("repository index is not trustworthy: ${verdict.reason}")
            }
        } finally {
            entryJar.delete()
        }
    }

    fun downloadAndVerify(
        context: Context,
        release: FdroidRelease,
        repositoryBaseUrl: String = SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL,
    ): File {
        require(release.size <= APK_MAX_BYTES) { "advertised APK is too large" }
        SelfUpdateCache.clearStalePartialDownloads(context)
        // `<package>/<channel>/<versionCode>/<sha256 prefix>.apk`: a versionCode is not an
        // identity in an F-Droid repository — every app published on a day shares the
        // `YYYYMMDDNN` prefix — and a repository is not the only channel a phone could ever be
        // pointed at. The package, the channel and the version are in the path and the digest
        // is in the name, so an archive staged for another channel or another version can
        // never be the file this attempt reads (R12-AN-04).
        val directory =
            SelfUpdateCache.updateDirectory(
                context,
                context.packageName,
                SelfUpdateChannel.segment(repositoryBaseUrl),
                release.versionCode,
            )
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("could not create update cache")
        }
        // The sweep above and the copy below are the same tree: hold the cache's monitor for
        // both so a cleanup pass cannot delete the source mid-copy (R9-UP-02).
        synchronized(SelfUpdateCache.lock) {
            val connection =
                openHttps(
                    url = apkUrl(repositoryBaseUrl, release.fileName),
                    accept = "application/vnd.android.package-archive",
                    acceptedTypes = SelfUpdateTransport.APK_TYPES,
                )
            try {
                checkContentLength(connection.contentLengthLong, release.size)
                return SelfUpdateArchive.stageVerifiedArchive(
                    directory = directory,
                    input = connection.inputStream,
                    expectedSize = release.size,
                    expectedSha256 = release.sha256,
                )
            } finally {
                connection.disconnect()
            }
        }
    }

    internal fun indexUrl(repositoryBaseUrl: String): String =
        trustedRepositoryBaseUrl(repositoryBaseUrl) +
            "index-v2.json"

    internal fun apkUrl(
        repositoryBaseUrl: String,
        fileName: String,
    ): String = trustedRepositoryBaseUrl(repositoryBaseUrl) + fileName.trimStart('/')
}

private fun trustedRepositoryBaseUrl(repositoryBaseUrl: String): String {
    val normalized = repositoryBaseUrl.trim().trimEnd('/') + "/"
    require(normalized == SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL) {
        "untrusted update repository"
    }
    return normalized
}

/**
 * Fetches a bounded HTTPS response with redirects restricted to the pinned repository origin.
 */
private fun fetchBytes(
    url: String,
    maxBytes: Long,
): ByteArray {
    val acceptedTypes =
        if (url.endsWith(".jar")) SelfUpdateTransport.ARCHIVE_TYPES else SelfUpdateTransport.INDEX_TYPES
    val connection =
        openHttps(
            url = url,
            accept = "application/java-archive, application/json",
            acceptedTypes = acceptedTypes,
        )
    return try {
        readLimited(connection.inputStream, maxBytes)
    } finally {
        connection.disconnect()
    }
}

/**
 * Writes the entry JAR somewhere `JarFile` can verify it.
 *
 * Unique name, owner-only permissions, deleted by the caller: the file exists to be read by the
 * verifier once, and a predictable name would be one more path another process could race.
 */
private fun spoolEntryJar(
    context: Context,
    bytes: ByteArray,
): File {
    val directory = File(context.cacheDir, SelfUpdateCache.INDEX_SPOOL_DIRECTORY)
    if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
        throw IOException("could not create index cache")
    }
    val file = File.createTempFile("entry-", ".jar", directory)
    SelfUpdateArchive.restrictToOwner(file)
    FileOutputStream(file).use { output ->
        output.write(bytes)
        output.fd.sync()
    }
    return file
}

/**
 * Fetches one URL and refuses anything that is not a direct `200` of the expected type.
 *
 * A redirect is not followed at all (R12-AN-05). Following one means the archive arrives
 * from a URL this build never named, and the only thing standing between that and an
 * install is the signature inside the archive — which is a fine last line and a poor first
 * one, because the redirect is decided by whoever answers the request. The pinned repository
 * base is already an exact string, so a `302` is either a misconfiguration or an attempt, and
 * both are answered the same way.
 *
 * "Not followed" is also checked rather than assumed: the final URL is compared to the one
 * asked for, so a platform or proxy that followed a hop anyway is refused as a redirect
 * rather than accepted as a `200`.
 */
private fun openHttps(
    url: String,
    accept: String,
    acceptedTypes: Set<String>,
): HttpsURLConnection {
    val connection =
        (URL(url).openConnection() as? HttpsURLConnection)
            ?: throw IOException("repository URL is not HTTPS")
    connection.instanceFollowRedirects = false
    connection.connectTimeout = NETWORK_TIMEOUT_MS
    connection.readTimeout = NETWORK_TIMEOUT_MS
    connection.requestMethod = "GET"
    connection.useCaches = false
    connection.setRequestProperty("Accept", accept)
    connection.setRequestProperty("User-Agent", "PhoneDiary/${BuildConfig.VERSION_NAME}")
    val status = connection.responseCode
    val redirects = if (connection.url.toString() == url) 0 else 1
    val verdict = SelfUpdateTransport.verdict(status, connection.contentType, acceptedTypes, redirects)
    if (verdict is SelfUpdateTransport.Verdict.Refuse) {
        connection.disconnect()
        throw IOException(verdict.reason)
    }
    return connection
}

private fun readLimited(
    input: InputStream,
    maxBytes: Long,
): ByteArray =
    input.use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maxBytes) { "repository response is too large" }
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
