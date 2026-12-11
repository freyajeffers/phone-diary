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
        val existing = File(prefDir, "$name.xml")
        return name.takeIf { existing.isFile }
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
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return null
        return File(root, name).takeIf { candidate ->
            !isSymlink(candidate) && resolvesInside(canonicalRoot, candidate)
        }
    }

    /**
     * Where [candidate] really lives, and whether that is inside [root].
     *
     * Both the parent and the resolved leaf are checked: a parent symlinked into the root
     * would pass a leaf-only check, and a leaf symlinked out of it would pass a parent-only
     * one.
     */
    private fun resolvesInside(
        root: File,
        candidate: File,
    ): Boolean {
        val parent = runCatching { candidate.parentFile?.canonicalFile }.getOrNull() ?: return false
        if (!inside(root, parent)) return false
        val resolved = runCatching { candidate.canonicalFile }.getOrNull() ?: return false
        return inside(root, resolved)
    }

    /** A single file name with no path in it: what a `SharedPreferences` name must be. */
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
