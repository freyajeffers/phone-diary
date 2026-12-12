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
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import javax.net.ssl.HttpsURLConnection

private fun effectiveHttpsPort(url: URL): Int =
    url.port.takeIf { it >= 0 } ?: if (url.protocol.equals("https", ignoreCase = true)) 443 else -1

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
private const val MAX_REDIRECTS = 2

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
    ): String {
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
                    String(indexBytes, StandardCharsets.UTF_8)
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
        val directory = File(context.cacheDir, "fdroid_updates")
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("could not create update cache")
        }
        val temporary = File.createTempFile("update-", ".apk.part", directory)
        val target = SelfUpdateCache.verifiedApkFile(directory, release.versionCode)
        var verified = false
        try {
            restrictToOwner(temporary)
            val connection =
                openHttps(
                    url = apkUrl(repositoryBaseUrl, release.fileName),
                    accept = "application/vnd.android.package-archive",
                )
            try {
                checkContentLength(connection.contentLengthLong, release.size)
                copyLimited(connection.inputStream, temporary, release.size)
            } finally {
                connection.disconnect()
            }
            require(FdroidUpdateVerifier.matches(temporary, release.sha256, release.size)) {
                "repository APK SHA-256 or size does not match index"
            }
            val finalApk = SelfUpdateCache.promoteVerifiedApk(temporary, target)
            restrictToOwner(finalApk)
            verified = true
            return finalApk
        } finally {
            if (!verified) {
                temporary.delete()
                target.delete()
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

    internal fun restrictToOwner(file: File): File {
        val ownerPermissions =
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
            )
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), ownerPermissions)
        }.getOrElse {
            check(file.setReadable(false, false)) { "could not clear file read permissions" }
            check(file.setWritable(false, false)) { "could not clear file write permissions" }
            check(file.setExecutable(false, false)) { "could not clear file execute permissions" }
            check(file.setReadable(true, true)) { "could not set owner read permission" }
            check(file.setWritable(true, true)) { "could not set owner write permission" }
        }
        return file
    }

    /**
     * Allows bounded HTTPS redirects strictly within the same repository host, rejecting
     * protocol downgrades and cross-host redirects.
     */
    internal fun resolveSafeRedirect(
        currentUrl: URL,
        location: String?,
    ): URL? {
        val trimmed = location?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val next = runCatching { URL(currentUrl, trimmed) }.getOrNull() ?: return null
        val isHttps = next.protocol.equals("https", ignoreCase = true)
        val sameHost = next.host.equals(currentUrl.host, ignoreCase = true)
        val samePort = effectiveHttpsPort(next) == effectiveHttpsPort(currentUrl)
        return if (isHttps && sameHost && samePort) next else null
    }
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
    val connection = openHttps(url, "application/octet-stream")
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
    val directory = File(context.cacheDir, "fdroid_index")
    if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
        throw IOException("could not create index cache")
    }
    val file = File.createTempFile("entry-", ".jar", directory)
    SelfUpdateRepository.restrictToOwner(file)
    FileOutputStream(file).use { output ->
        output.write(bytes)
        output.fd.sync()
    }
    return file
}

/**
 * Allows bounded HTTPS redirects strictly within the same repository host, rejecting
 * protocol downgrades and cross-host redirects.
 */
private fun openHttps(
    url: String,
    accept: String,
): HttpsURLConnection {
    var current = URL(url)
    repeat(MAX_REDIRECTS + 1) { attempt ->
        val connection =
            (current.openConnection() as? HttpsURLConnection)
                ?: throw IOException("repository URL is not HTTPS")
        connection.instanceFollowRedirects = false
        connection.connectTimeout = NETWORK_TIMEOUT_MS
        connection.readTimeout = NETWORK_TIMEOUT_MS
        connection.requestMethod = "GET"
        connection.useCaches = false
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("User-Agent", "PhoneDiary/${BuildConfig.VERSION_NAME}")
        val status = connection.responseCode
        if (status in 200..299) return connection
        val location = connection.getHeaderField("Location")
        connection.disconnect()
        val isRedirect = status == 301 || status == 302 || status == 307 || status == 308
        if (isRedirect && attempt < MAX_REDIRECTS) {
            current =
                SelfUpdateRepository.resolveSafeRedirect(current, location)
                    ?: throw IOException("repository redirect refused (HTTP $status)")
        } else {
            throw IOException("repository returned HTTP $status")
        }
    }
    throw IOException("repository exceeded maximum redirects")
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

private fun copyLimited(
    input: InputStream,
    target: File,
    expectedSize: Long,
) {
    input.use { source ->
        FileOutputStream(target).use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                total += count
                require(total <= expectedSize && total <= APK_MAX_BYTES) {
                    "downloaded APK exceeds indexed size"
                }
                output.write(buffer, 0, count)
            }
            require(total == expectedSize) { "downloaded APK size is incomplete" }
            output.fd.sync()
        }
    }
}
