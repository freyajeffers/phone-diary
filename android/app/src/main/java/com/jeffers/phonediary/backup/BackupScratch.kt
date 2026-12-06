package com.jeffers.phonediary.backup

import java.io.File

/**
 * Where a backup is built before it is handed to a document provider.
 *
 * The chosen document is opened with `"wt"`, which truncates whatever was in it. That
 * makes the write itself the dangerous step: a backup that fails while being sealed —
 * no identity to carry, a key the server would not release, an encoding error — used to
 * fail after the destination had already been emptied, so the person lost the previous
 * copy and gained nothing. Sealing into a scratch file first means only a complete
 * container is ever copied across, and the copy starts from a file rather than from the
 * middle of a computation.
 *
 * A document provider offers no atomic rename, so a process killed mid-copy still leaves
 * a partial destination — the registered hash will not match it and a restore will refuse
 * it. What is fully under this app's control is the scratch file: it is deleted in a
 * `finally`, and [sweep] clears the one left behind by a process that was killed before
 * any `finally` could run.
 */
internal object BackupScratch {
    /**
     * Only files carrying this suffix are ever swept, so a cache directory shared with
     * anything else keeps its contents.
     */
    const val SUFFIX = ".part"

    /**
     * A backup is sealed and copied in one pass, so nothing legitimate stays behind for
     * an hour. Younger files are left alone in case a second export is in flight.
     */
    const val MAX_AGE_MILLIS = 60 * 60 * 1000L

    private const val DIRECTORY = "backup-scratch"

    fun directory(cacheDir: File): File = File(cacheDir, DIRECTORY)

    /**
     * @return the scratch file to build [token] in; its parent is created if needed.
     * @throws IllegalStateException when the directory cannot be made, rather than
     *         failing later halfway through a write.
     */
    fun file(
        dir: File,
        token: String,
        nowMillis: Long,
    ): File {
        check(dir.isDirectory || dir.mkdirs()) { "could not create ${dir.path}" }
        return File(dir, "$token-$nowMillis$SUFFIX")
    }

    /**
     * Deletes every abandoned scratch file older than [maxAgeMillis].
     *
     * @return how many were removed, so an export can say it cleaned up rather than
     *         sweeping silently.
     */
    fun sweep(
        dir: File,
        nowMillis: Long,
        maxAgeMillis: Long = MAX_AGE_MILLIS,
    ): Int {
        val abandoned =
            dir.listFiles { entry ->
                entry.isFile && entry.name.endsWith(SUFFIX) && nowMillis - entry.lastModified() > maxAgeMillis
            } ?: return 0
        return abandoned.count { it.delete() || !it.exists() }
    }

    /**
     * Runs [block] on a fresh scratch file and deletes it whatever happens.
     *
     * The file is not returned: a caller that kept it could hold the only reference to
     * something this object promises to clean up.
     */
    fun <T> withFile(
        dir: File,
        token: String,
        nowMillis: Long,
        block: (File) -> T,
    ): T {
        val scratch = file(dir, token, nowMillis)
        try {
            return block(scratch)
        } finally {
            scratch.delete()
        }
    }
}
