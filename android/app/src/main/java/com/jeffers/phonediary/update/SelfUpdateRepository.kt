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

internal object SelfUpdateRepository {
    const val INDEX_URL = "https://fdroid.freyajeffers.rocks/repo/index-v2.json"
    private const val APK_BASE_URL = "https://fdroid.freyajeffers.rocks/repo/"
    private const val INDEX_MAX_BYTES = 10L * 1024 * 1024
    private const val APK_MAX_BYTES = FdroidIndexVerifier.MAX_APK_BYTES
    private const val NETWORK_TIMEOUT_MS = 20_000

    fun fetchIndex(): String = fetchText(INDEX_URL)

    fun downloadAndVerify(
        context: Context,
        release: FdroidRelease,
    ): File {
        require(release.size <= APK_MAX_BYTES) { "advertised APK is too large" }
        val directory = File(context.cacheDir, "fdroid_updates")
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("could not create update cache")
        }
        val temporary = File.createTempFile("update-", ".apk.part", directory)
        var verified = false
        try {
            val connection =
                openHttps(
                    url = APK_BASE_URL + release.fileName,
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
            verified = true
            return temporary
        } finally {
            if (!verified) temporary.delete()
        }
    }

    private fun fetchText(url: String): String {
        val connection = openHttps(url, "application/json")
        return try {
            readLimited(connection.inputStream, INDEX_MAX_BYTES).toString(StandardCharsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    private fun checkContentLength(
        actualSize: Long,
        expectedSize: Long,
    ) {
        require(actualSize <= APK_MAX_BYTES) { "repository APK is too large" }
        require(actualSize < 0L || actualSize == expectedSize) {
            "repository APK length disagrees with its index"
        }
    }

    private fun openHttps(
        url: String,
        accept: String,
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
        if (status !in 200..299) {
            connection.disconnect()
            throw IOException("repository returned HTTP $status")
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

    private fun copyLimited(
        input: InputStream,
        target: File,
        expectedSize: Long,
    ) {
        input.use { source ->
            FileOutputStream(target).use { output ->
                copyExpectedSize(source, output, expectedSize)
                output.fd.sync()
            }
        }
    }

    private fun copyExpectedSize(
        source: InputStream,
        output: FileOutputStream,
        expectedSize: Long,
    ) {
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
    }
}
