package com.jeffers.phonediary.files

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.StoragePermissions
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLConnection
import java.time.Instant
import java.util.UUID

/**
 * The file inventory: what is on the phone, as metadata, bounded.
 *
 * Who this is for: the `file_system` consent is a parent asking to see which files are on
 * the phone and the child agreeing. The inventory is the answer, and it reads every root
 * the grant allows (shared storage, Downloads, Documents, the media collections) rather
 * than only the folders a narrow media grant exposed.
 *
 * What it is not: a reader of contents. Each entry is a name, a relative path, a size, a
 * MIME type, a modified time and whether it is a directory. Nothing opens a file, so no
 * hash of its head is produced either -- that would be a content read, and it needs its own
 * consent. There is no field in [Entry] that could carry bytes.
 *
 * The walk is the pure half: it takes roots, a lister and an exclusion, so the JVM gate can
 * prove root coverage, the cap and unreadable-directory behaviour without a device.
 * [FileInventoryCollector] is the Android half that decides whether anything may be read
 * at all and appends the events.
 */
object FileInventory {
    /**
     * Entries one scan may report.
     *
     * The server's envelope holds at most 500 events and a sync carries other collectors'
     * rows too, and a phone with a hundred thousand files must not turn one scan into an
     * unbounded upload. A scan that hits the cap reports the first [MAX_ENTRIES] in walk
     * order (sorted, so the same set on every run) and the collector logs the truncation.
     */
    const val MAX_ENTRIES = 200

    /** Longest file name and relative path kept per entry: the server stores text, not a page of it. */
    const val MAX_NAME_CHARS = 200
    const val MAX_PATH_CHARS = 512

    /**
     * One inventory row, exactly the metadata the server's `file_inventory` view exposes.
     *
     * `sha256` is deliberately absent: the view accepts one, but producing it means reading
     * the file, and a content read is a separate consent. A null in the payload is the
     * server's own "not reported".
     */
    data class Entry(
        val fileName: String,
        val relativePath: String,
        val sizeBytes: Long?,
        val mimeType: String?,
        val modifiedAt: Long?,
        val isDirectory: Boolean,
    ) {
        /** The payload shape `FILE_INVENTORY` events carry to `device_events.payload`. */
        fun payload(): JsonObject =
            buildJsonObject {
                put("file_name", fileName)
                put("relative_path", relativePath)
                sizeBytes?.let { put("size_bytes", it.toString()) }
                mimeType?.let { put("mime_type", it) }
                modifiedAt?.let { put("modified_at", Instant.ofEpochMilli(it).toString()) }
                put("is_directory", isDirectory)
            }
    }

    /**
     * Every readable entry under [roots], depth-first, sorted by name, at most [maxEntries].
     *
     * @param exclude a path that must never be reported (the app's own data directory)
     * @param list how a directory is read; injectable so a test can simulate a refusal
     */
    fun walk(
        roots: List<FileRoots.Root>,
        maxEntries: Int = MAX_ENTRIES,
        exclude: (File) -> Boolean = { false },
        list: (File) -> Array<File>? = { it.listFiles() },
    ): List<Entry> {
        val entries = ArrayList<Entry>(minOf(maxEntries, 64))
        // Canonical paths already walked: two roots overlap by construction (shared storage
        // and each of its top-level folders), and a symlink can point back up the tree.
        val visited = HashSet<String>()

        fun visit(
            root: FileRoots.Root,
            file: File,
        ) {
            if (entries.size >= maxEntries) return
            if (exclude(file)) return
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return
            if (!visited.add(canonical)) return
            if (file.isDirectory) {
                entries += entryOf(root, file, isDirectory = true)
                if (entries.size >= maxEntries) return
                // A directory the platform refuses (a null from listFiles) is reported as
                // itself and not walked: the refusal is a fact about that folder, and
                // skipping the whole root would hide everything beside it.
                list(file)?.sortedBy { it.name }?.forEach { child -> visit(root, child) }
                return
            }
            entries += entryOf(root, file, isDirectory = false)
        }

        roots.forEach { root -> visit(root, root.dir) }
        return entries
    }

    /** One row, with every text field bounded and no content touched. */
    fun entryOf(
        root: FileRoots.Root,
        file: File,
        isDirectory: Boolean,
    ): Entry =
        Entry(
            fileName = file.name.take(MAX_NAME_CHARS),
            relativePath = FileRoots.relativePath(root, file).take(MAX_PATH_CHARS),
            sizeBytes = if (isDirectory) null else runCatching { file.length() }.getOrNull(),
            mimeType =
                if (isDirectory) {
                    null
                } else {
                    runCatching { URLConnection.guessContentTypeFromName(file.name) }.getOrNull()
                },
            modifiedAt = runCatching { file.lastModified() }.getOrNull()?.takeIf { it > 0L },
            isDirectory = isDirectory,
        )

    /** The event one entry becomes, carrying the category its consent is recorded under. */
    fun event(
        entry: Entry,
        observedAt: String = Instant.now().toString(),
        eventId: String = UUID.randomUUID().toString(),
    ): DeviceEvent =
        DeviceEvent(
            eventId = eventId,
            eventType = EVENT_TYPE,
            observedAt = observedAt,
            source = "file_inventory",
            consentCategory = ConsentPreferences.CATEGORY_FILE_SYSTEM,
            payload = entry.payload(),
        )

    /** The server's closed vocabulary name for a scan row. */
    const val EVENT_TYPE = "FILE_INVENTORY"
}

/**
 * Decides whether the inventory may run, and appends what it found.
 *
 * Fail-closed, in the same order every Class D collector uses: the stop interlock and the
 * child's local consent through [CollectionGate], the policy actually requiring the
 * category, and the Android grant. Any of them missing returns zero entries rather than a
 * partial inventory, and nothing is written.
 *
 * The grant is [StoragePermissions.isGranted], which is the all-files access on API 30+ and
 * the media read below it: with the media grants alone the walk sees only the media
 * collections, and the card's promise ("every file") would be a claim the phone cannot keep.
 */
object FileInventoryCollector {
    private const val TAG = "PD_FILES"

    /** One scan per day: a full walk is the most expensive thing a sync does. */
    const val SCAN_INTERVAL_MS = 24L * 60 * 60 * 1000

    private const val PREFS = "file_inventory"
    private const val KEY_LAST_SCAN_MS = "last_scan_ms"

    /**
     * Collects and queues a scan when one is due, and returns the number of entries.
     *
     * @param now injectable so the throttle is testable without waiting a day
     */
    fun sync(
        context: Context,
        events: EventStore,
        now: Long = System.currentTimeMillis(),
    ): Int {
        if (!mayCollect(context)) return 0
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_SCAN_MS, 0L)
        if (last > 0L && now - last < SCAN_INTERVAL_MS) return 0
        // Marked before the walk: a scan that fails half-way must not be retried in a loop
        // by every subsequent sync, and the next day's scan is unchanged by it.
        prefs.edit().putLong(KEY_LAST_SCAN_MS, now).apply()

        val roots = FileRoots.readableRoots()
        if (roots.isEmpty()) {
            Log.i(TAG, "no readable storage root; nothing to inventory")
            return 0
        }
        val entries =
            buildList {
                addAll(
                    FileInventory.walk(
                        roots = roots,
                        exclude = { file -> FileRoots.isOwnData(context, file) },
                    ),
                )
                // Without the all-files grant the walk cannot see the media collections by
                // path, so the media index is read as well. With it they are ordinary
                // directories already, and reading them twice would duplicate every photo.
                if (!StoragePermissions.allFilesSupported() || !StoragePermissions.hasAllFilesAccess()) {
                    addAll(
                        mediaEntries(
                            context,
                            maxEntries = FileInventory.MAX_ENTRIES - size,
                        ),
                    )
                }
            }
        val at = Instant.ofEpochMilli(now).toString()
        entries.forEach { entry -> events.append(FileInventory.event(entry, observedAt = at)) }
        if (entries.size >= FileInventory.MAX_ENTRIES) {
            Log.i(TAG, "scan truncated at the ${FileInventory.MAX_ENTRIES}-entry cap")
        }
        Log.i(TAG, "inventoried ${entries.size} entries from ${roots.size} roots")
        return entries.size
    }

    /**
     * Entries from the media collections, for an image without the all-files grant.
     *
     * Kept separate from [sync] on purpose: a `content://` query is a second Android surface
     * (a cursor, a projection, a column that may not exist on an older image) while the walk
     * above is plain `File` arithmetic a JVM test can drive. The projection is three
     * metadata columns and no `DATA` path: that column is deprecated and filtered, and the
     * display name plus the collection is the same fact in a form the platform still
     * supports.
     */
    fun mediaEntries(
        context: Context,
        collections: List<android.net.Uri> = FileRoots.mediaCollections(),
        maxEntries: Int = FileInventory.MAX_ENTRIES,
    ): List<FileInventory.Entry> {
        val projection =
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
            )
        val entries = ArrayList<FileInventory.Entry>()
        for (collection in collections) {
            if (entries.size >= maxEntries) break
            runCatching {
                context.contentResolver
                    .query(collection, projection, null, null, "${MediaStore.MediaColumns.DISPLAY_NAME} ASC")
                    ?.use { cursor ->
                        val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                        val modifiedIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                        val collectionName = FileRoots.collectionName(collection)
                        while (cursor.moveToNext() && entries.size < maxEntries) {
                            val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                            if (name.isNullOrBlank()) continue
                            entries +=
                                FileInventory.Entry(
                                    fileName = name.take(FileInventory.MAX_NAME_CHARS),
                                    relativePath = "Media/$collectionName/$name".take(FileInventory.MAX_PATH_CHARS),
                                    sizeBytes = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else null,
                                    mimeType = runCatching { URLConnection.guessContentTypeFromName(name) }.getOrNull(),
                                    // MediaStore reports seconds since the epoch in this column.
                                    modifiedAt =
                                        if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) {
                                            cursor.getLong(modifiedIndex) * 1000L
                                        } else {
                                            null
                                        },
                                    isDirectory = false,
                                )
                        }
                    }
            }.onFailure { error -> Log.i(TAG, "media collection $collection unreadable: ${error.message}") }
        }
        return entries
    }

    /**
     * Whether this phone may read anything at all.
     *
     * The same questions in the same order as the SMS and call-log collectors, so a parent
     * enabling the category sees one consistent explanation of the gap: interlock/stop,
     * local consent, policy requirement, Android grant.
     */
    fun mayCollect(context: Context): Boolean {
        if (!CollectionGateStore.isOpen(context)) return false
        if (!CollectionGate.allows(ConsentPreferences.CATEGORY_FILE_SYSTEM)) return false
        if (ConsentPreferences.CATEGORY_FILE_SYSTEM !in PolicyStore(context).requiredCategories()) return false
        if (!StoragePermissions.isGranted(context)) return false
        // Below API 30 the media index also needs the legacy read; the walk needs nothing
        // extra, because all-files access is what covers it on API 30+.
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }
}
