package com.jeffers.phonediary.backup

import java.io.File
import java.nio.file.Files

/**
 * Where a restored backup is allowed to write.
 *
 * A backup payload is a document with paths in it: `prefs` names preference files and
 * `extras` names files under `noBackupFilesDir`, and both arrive as text from a file. The
 * server checks that this device wrote the file and the key only opens a file sealed for
 * this device, which settles *provenance*; it says nothing about the *paths inside*, and a
 * restore is the one operation that deletes local state before it writes.
 *
 * Three escapes, all of them reachable from a payload that is otherwise legitimate:
 *
 *  - a name with `..` in it, or an absolute path, walks out of the directory it is meant to
 *    be written into — `../../databases/diary.db` overwrites the diary, `../shared_prefs/x`
 *    writes a preference store;
 *  - a symlink at the target turns a write into a write somewhere else, which is why the
 *    target is resolved canonically and a symlink is refused rather than followed;
 *  - a name this app never creates — `device.json` above all, and the plaintext JSON files
 *    `LegacyMigration` imports — is content the restore should not be able to inject, so the
 *    exclusions the *export* honours are honoured again on the way in.
 *
 * The preference rule is an allowlist made of the phone's own state: a restore may write a
 * preference file this install already has on disk. `clearLocalState()` clears those files
 * rather than deleting them, so the set survives the wipe that precedes the write, and a
 * name outside it is a name this build never created — which is exactly what a crafted
 * payload is. The cost is stated plainly: a setting whose file the new phone has never
 * written is not restored, and the result counts it as refused rather than pretending it
 * arrived.
 *
 * Everything here is plain `File` arithmetic so a JVM test can drive it with a temporary
 * directory, including the symlink case.
 */
object BackupConfinement {
    /**
     * The preference file a payload entry may address, or null when it may not.
     *
     * @param prefDir the app's `shared_prefs` directory.
     */
    fun prefsName(
        prefDir: File,
        name: String,
    ): String? {
        if (!isBareName(name)) return null
        val existing = guardedPath(prefDir, "$name.xml") ?: return null
        return name.takeIf { existing.isFile && !isSymlink(existing) }
    }

    /**
     * The file a payload extra may be written to, or null when it may not.
     *
     * @param root the app's `noBackupFilesDir`.
     * @param excluded the export's own exclusion rule, applied again on the way in.
     */
    fun extraTarget(
        root: File,
        name: String,
        excluded: (String) -> Boolean,
    ): File? {
        if (!isRelativePath(name)) return null
        // `device.json`, the database key and the legacy queue files never travel, so a
        // payload that names one is not a payload this build wrote.
        if (excluded(name.substringAfterLast('/'))) return null
        return guardedPath(root, name)
    }

    /**
     * Canonicalizes an untrusted relative path before returning it for any filesystem use.
     *
     * The check rejects every symlink in the path, including one that still resolves inside
     * the root. That is intentional: a symlink is mutable redirection and can change between
     * validation and the subsequent read or write. Missing leaf/parent components are allowed
     * for restore targets, but all existing components must be real directories/files under
     * the canonical root.
     */
    private fun guardedPath(
        root: File,
        relativePath: String,
    ): File? {
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val candidate = File(root, relativePath)
        val canonicalCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!inside(canonicalRoot, canonicalCandidate)) return null

        var current: File? = candidate
        while (current != null && current.path != root.path) {
            if (isSymlink(current)) return null
            current = current.parentFile
        }
        return canonicalCandidate
    }

    /** A single file name with no path: what a `SharedPreferences` name must be. */
    private fun isBareName(name: String): Boolean = BARE.matches(name)

    /** A relative path with no traversal, no absolute prefix and no empty segment. */
    private fun isRelativePath(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_PATH_LENGTH) return false
        if (name.startsWith('/') || name.contains('\\')) return false
        if (name.any { it.isISOControl() }) return false
        return name.split('/').all { segment -> segment.isNotEmpty() && segment != "." && segment != ".." }
    }

    /** True when [file] is [root] or sits beneath it. */
    private fun inside(
        root: File,
        file: File,
    ): Boolean = file.path == root.path || file.path.startsWith(root.path + File.separator)

    private fun isSymlink(file: File): Boolean = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private val BARE = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")

    private const val MAX_PATH_LENGTH = 200
}
