package com.jeffers.phonediary.files

import android.content.Context
import android.provider.MediaStore
import java.io.File
import java.util.Locale

/**
 * The roots a consented file inventory may read, and how they are named.
 *
 * Who this is for: a parent who turned on `file_system` sharing expects the files that are
 * on the phone, not only the photos and music Android's media grants happen to expose. The
 * inventory used to be limited to whatever the narrow storage grant allowed, so Downloads,
 * Documents and every other folder in shared storage were silently invisible.
 *
 * What it is not: a wider upload. This decides what can be *enumerated*; [FileInventory]
 * still caps every entry, sends metadata only, and emits nothing at all unless the child
 * has consented to the category and the grant is held.
 *
 * The roots are the ones the all-files grant covers:
 *
 *  - shared storage and each of its top-level folders, which is where Downloads, Documents,
 *    Pictures, DCIM, Music, Movies and Android/data live;
 *  - the media collections, as `content://` roots, only on an image without the all-files
 *    grant: there the media index is the supported read, and below API 30 it is the only
 *    one. With all-files access the collections are directories inside shared storage, so
 *    reading them again through MediaStore would report every photo twice.
 *
 * App-specific external directories are deliberately absent: they are this app's own
 * scratch, not the child's files, and enumerating them would report our cache as hers.
 *
 * A root that does not exist or cannot be read is dropped rather than returned and failed
 * on later: the caller asks "what can I read", and a path that is not there is an answer.
 */
object FileRoots {
    /** One directory to walk, with the name its entries are reported under. */
    data class Root(
        val dir: File,
        val label: String,
    )

    /** Shared storage's root, or null on an image that has none mounted. */
    fun sharedStorage(): File? = runCatching { android.os.Environment.getExternalStorageDirectory() }.getOrNull()

    /**
     * The readable directory roots for this phone.
     *
     * @param shared the storage root, injectable so a JVM test can point it at a temp dir
     * @param readable what can be read, injectable for the same reason
     */
    fun readableRoots(
        shared: File? = sharedStorage(),
        extra: List<Root> = emptyList(),
        readable: (File) -> Boolean = { it.isDirectory && it.canRead() },
    ): List<Root> {
        val candidates =
            buildList {
                if (shared != null) {
                    add(Root(shared, "Shared"))
                    // The top-level folders as their own roots: a walk from the top would
                    // reach them anyway, but a labelled root keeps the budget fair when one
                    // folder (a huge DCIM) would exhaust it before Downloads is reached.
                    shared.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { dir ->
                        add(Root(dir, dir.name))
                    }
                }
                extra.forEach(::add)
            }
        // Distinct by canonical path: Android/data is often a symlink into another volume,
        // and walking it once under each name doubles the budget for the same files.
        return candidates
            .filter { root -> readable(root.dir) }
            .distinctBy { root -> runCatching { root.dir.canonicalPath }.getOrDefault(root.dir.absolutePath) }
    }

    /**
     * A path relative to its root, in the shape the server's `relative_path` column expects.
     *
     * The root's label is the first segment (`Download/report.pdf`), which is what makes one
     * inventory of several roots readable: two files called `report.pdf` in different
     * folders must not collapse into the same relative path.
     */
    fun relativePath(
        root: Root,
        file: File,
    ): String {
        val rootPath = root.dir.absolutePath.trimEnd(File.separatorChar)
        val filePath = file.absolutePath
        val inner =
            when {
                filePath == rootPath -> ""
                filePath.startsWith(rootPath + File.separator) -> filePath.removePrefix(rootPath + File.separator)
                else -> file.name
            }
        val segments = listOf(root.label) + inner.split(File.separatorChar).filter { it.isNotEmpty() }
        return segments.joinToString("/")
    }

    /** A stable lowercase extension, without the dot, or the empty string. */
    fun extensionOf(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    /** The media collection a `content://` root belongs to, as a path segment. */
    fun collectionName(uri: android.net.Uri): String = uri.lastPathSegment?.substringBefore('/') ?: "media"

    /** The media collections, as content URIs: the read an image without all-files access has. */
    fun mediaCollections(): List<android.net.Uri> =
        listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
        )

    /**
     * Whether [file] is the app's own data, which is never inventoried.
     *
     * True when the path cannot be resolved at all: an exclusion that fails closed skips a
     * file rather than reporting something it could not identify.
     */
    fun isOwnData(
        context: Context,
        file: File,
    ): Boolean =
        runCatching {
            val own = context.applicationInfo.dataDir
            val canonical = file.canonicalPath
            canonical == own || canonical.startsWith(own + File.separator)
        }.getOrDefault(true)
}
