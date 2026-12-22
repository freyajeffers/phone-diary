package com.jeffers.phonediary.update

import java.net.URI

/**
 * Which update channel a staged archive belongs to (R12-AN-04).
 *
 * A channel is the answer to "who publishes the bytes I am about to install": the repository
 * a release was read from. It is one path segment below the package in the updater's scratch
 * path, so an archive downloaded for one channel can never be found by another channel's
 * install attempt even when both advertise the same `versionCode` and the same digest prefix.
 *
 * Only the pinned repository is ever accepted ([SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL]
 * and [FdroidIndexVerifier.REPOSITORY_BASE_URL] are the same string, and
 * `trustedRepositoryBaseUrl` refuses anything else), so today there is exactly one value.
 * The segment is still derived from the URL rather than written as a constant: a second
 * repository, if one is ever pinned, must not silently share the first one's cache.
 */
internal object SelfUpdateChannel {
    /** A channel name no URL can produce, for a base that names no host. */
    const val FALLBACK = "unknown-channel"

    /** One path segment, well inside the filesystem's 255-byte limit. */
    private const val MAX_SEGMENT_LENGTH = 64

    /** Anything a filename segment, a package name or a URL can carry that a path may not. */
    private val UNSAFE_SEGMENT_CHARACTERS = Regex("[^A-Za-z0-9_-]")

    /**
     * The stable directory name for a repository URL: its host, then its path, joined by dots.
     *
     * `https://fdroid.freyajeffers.rocks/repo/` is `fdroid.freyajeffers.rocks.repo`, and a
     * mirror at another host is a different segment by construction. Parsed as a URI so a
     * port or a query cannot smuggle a separator into the name; anything that is not a host
     * is [FALLBACK] rather than a guess.
     */
    fun segment(repositoryBaseUrl: String): String {
        val uri =
            runCatching { URI(repositoryBaseUrl.trim()) }.getOrNull()
                ?: return FALLBACK
        val host = uri.host?.lowercase()?.takeIf(String::isNotBlank) ?: return FALLBACK
        val parts =
            (listOf(host) + uri.path.orEmpty().split('/'))
                .map(::sanitize)
                .filter(String::isNotEmpty)
        return parts
            .joinToString(".")
            .take(MAX_SEGMENT_LENGTH)
            .ifEmpty { FALLBACK }
    }

    /** Keeps the characters a path segment may hold and turns everything else into a dot. */
    private fun sanitize(part: String): String =
        part
            .replace(UNSAFE_SEGMENT_CHARACTERS, ".")
            .split('.')
            .filter(String::isNotEmpty)
            .joinToString(".")
}
