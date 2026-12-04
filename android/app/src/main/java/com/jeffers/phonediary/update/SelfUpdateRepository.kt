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

    fun fetchIndex(repositoryBaseUrl: String = SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL): String =
        fetchText(indexUrl(repositoryBaseUrl))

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
private fun fetchText(url: String): String {
    val connection = openHttps(url, "application/json")
    return try {
        readLimited(connection.inputStream, INDEX_MAX_BYTES).toString(StandardCharsets.UTF_8)
    } finally {
        connection.disconnect()
    }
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
