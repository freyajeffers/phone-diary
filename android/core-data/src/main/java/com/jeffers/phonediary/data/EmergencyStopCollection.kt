package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * One line of `EMERGENCY_STOP_COLLECTION`: a stop or a resume, and when.
 *
 * [recordedAtMs] is when the phone wrote the line; [activatedAtMs] is when the signal takes
 * effect, which is the ordering key. They differ for a resume: the phone applies it when the
 * command arrives, but it was *issued* earlier, and a resume issued before the stop it is
 * trying to end must not reopen the gate. For a stop the two are the same (the phone applies
 * it the moment it is ordered).
 */
@Serializable
data class StopSignal(
    /** `STOPPED` or `RESUMED`; any other word is not a signal this build wrote. */
    val signal: String,
    /** The command that ordered it, or a local marker such as `local-emergency-stop`. */
    val commandId: String,
    /** Who asked: `parent_remote`, `device_local`, `child_resume`, or `legacy_migration`. */
    val source: String,
    /** When this line was appended, by this phone's clock. */
    val recordedAtMs: Long,
    /** When the signal takes effect; the ordering key of the fold. */
    val activatedAtMs: Long,
    /** When a stop's window ends; `<= 0` means it holds until a resume. */
    val expiresAtMs: Long,
    /** A short, content-free reason, for the parent's timeline and the child's receipt. */
    val reason: String = "",
) {
    val isStop: Boolean get() = signal == EmergencyStopCollection.STOPPED
    val isResume: Boolean get() = signal == EmergencyStopCollection.RESUMED

    /**
     * Whether this stop is still blocking collection at [nowMs].
     *
     * A stop with no window holds until a resume; one with a window lapses on its own. A
     * resume never blocks.
     */
    fun holdsAt(nowMs: Long): Boolean = isStop && (expiresAtMs <= 0L || nowMs < expiresAtMs)
}

/** Everything the record says, folded: what is holding, what ended it, and whether it is readable. */
data class StopVerdict(
    val signals: List<StopSignal> = emptyList(),
    /** Stops no later resume has ended, oldest first. */
    val live: List<StopSignal> = emptyList(),
    val lastResume: StopSignal? = null,
    /** A line that was neither readable nor a torn trailing write. The record cannot be trusted. */
    val corrupt: Boolean = false,
) {
    /** The stop holding collection now, or null when none is: the first live one still in its window. */
    fun holdingAt(nowMs: Long): StopSignal? = live.firstOrNull { it.holdsAt(nowMs) }

    /** True while any stop's window is still open: the wipe block's question. */
    fun windowHolds(nowMs: Long): Boolean = live.any { it.expiresAtMs > 0L && it.holdsAt(nowMs) }

    fun stoppedAt(nowMs: Long): Boolean = holdingAt(nowMs) != null

    /**
     * Whether a stop is in force at [nowMs], whether or not it bought a window.
     *
     * [stoppedAt] answers the question the collectors ask ("is collection halted"), and
     * [windowHolds] the one the wipe path asks ("is the 72 hours still running"). A caller
     * that needs both is really asking this.
     */
    fun blocksAt(nowMs: Long): Boolean = live.any { it.isStop && it.holdsAt(nowMs) }
}

/**
 * The authoritative, append-only record of emergency stops (R9-SM-01).
 *
 * A stop used to be one mutable boolean: enough to halt collection, and not enough to answer
 * the question a stop exists for afterwards — *when did this phone stop, who ordered it, and
 * is it still stopped?* A boolean that is resumed forgets the stop; a boolean read after a
 * crash cannot say whether it was ever written.
 *
 * The record is a log, and it is append-only by construction:
 *
 * - one JSON line per signal, opened only for append (`FileOutputStream(file, true)`) and
 *   fsynced before the call returns, so a stop lost to a power cut is not a stop that was
 *   ever recorded;
 * - nothing rewrites, truncates or deletes a line. A resume is another signal ([RESUMED]),
 *   not the removal of the stop it ends, so the history stays readable after the fact;
 * - a torn trailing line (the crash-in-the-middle-of-a-write case) is ignored on read; a
 *   corrupt line anywhere else marks the record unreadable, and the gate fails closed on it.
 *
 * Two sources publish here and they publish the same way: the remote-action handler after a
 * signed `emergency_stop_collection` command has been verified, and a stop initiated on the
 * phone itself. [CollectionGate] is the reader that matters; [CollectionGateStore] is the
 * narrow interface both sources go through.
 */
object EmergencyStopCollection {
    const val STOPPED: String = "STOPPED"
    const val RESUMED: String = "RESUMED"

    const val SOURCE_PARENT: String = "parent_remote"
    const val SOURCE_LOCAL: String = "device_local"
    const val SOURCE_CHILD_RESUME: String = "child_resume"
    const val SOURCE_LEGACY: String = "legacy_migration"

    /** The command id a local stop uses; it is not a server command and never pretends to be. */
    const val LOCAL_COMMAND: String = "local-emergency-stop"

    /** How long a stop holds when nobody named a window: the plan's 72 hours. */
    const val DEFAULT_WINDOW_MS: Long = 72L * 60L * 60L * 1000L

    /** A stop with no window holds until a resume ends it. */
    const val NO_WINDOW: Long = 0L

    /** The file's name, in `noBackupFilesDir`: excluded from backup, gone only with the app. */
    const val FILE_NAME: String = "emergency_stop_collection.jsonl"

    const val REASON_PARENT: String = "parent_emergency_stop"
    const val REASON_LOCAL: String = "stopped_on_device"
    const val REASON_RESUMED: String = "parent_resumed_collection"

    fun fileFor(context: Context): File = File(context.applicationContext.noBackupFilesDir, FILE_NAME)

    /** ISO-8601 text for an epoch-millisecond instant, as the event payloads use. */
    fun iso(epochMillis: Long): String = Instant.ofEpochMilli(epochMillis).toString()

    /** A stop's line. [windowMs] `<= 0` means it holds until a resume. */
    fun stopSignal(
        commandId: String,
        source: String,
        nowMs: Long,
        windowMs: Long = DEFAULT_WINDOW_MS,
        reason: String = "",
    ): StopSignal =
        StopSignal(
            signal = STOPPED,
            commandId = commandId,
            source = source,
            recordedAtMs = nowMs,
            activatedAtMs = nowMs,
            expiresAtMs = if (windowMs > 0L) nowMs + windowMs else 0L,
            reason = reason,
        )

    /**
     * A resume's line.
     *
     * [issuedAtMs] is the command's own `issued_at` when the server sent one, because that is
     * the moment the parent's decision was made: a resume sent before the stop cannot reopen
     * it merely because it was delivered afterwards.
     */
    fun resumeSignal(
        commandId: String,
        nowMs: Long,
        issuedAtMs: Long = nowMs,
        reason: String = "",
    ): StopSignal =
        StopSignal(
            signal = RESUMED,
            commandId = commandId,
            source = SOURCE_CHILD_RESUME,
            recordedAtMs = nowMs,
            activatedAtMs = issuedAtMs,
            expiresAtMs = 0L,
            reason = reason,
        )

    /**
     * Folds the lines into one answer, in the order the signals took effect.
     *
     * A resume ends every stop that took effect at or before it, and nothing else ends a stop.
     * The first stop that is still live keeps the clock: a second stop cannot move the start
     * backwards onto a moment when collection was still running.
     *
     * A stop's window is the stop's own answer: while it is unexpired the stop is active, and
     * once it lapses the gate may reopen without a resume. A stop with no window
     * ([StopSignal.expiresAtMs] `<= 0`) holds until a resume ends it.
     *
     * The sort is stable, so signals carrying the same instant keep their order in the file,
     * which is the one order the phone actually observed. A duplicated stop line (a command
     * delivered twice) is one stop: identity is the command id, not the line.
     */
    fun fold(
        signals: List<StopSignal>,
        corrupt: Boolean = false,
    ): StopVerdict {
        val live = mutableListOf<StopSignal>()
        var lastResume: StopSignal? = null
        for (signal in signals.sortedBy { it.activatedAtMs }) {
            if (signal.isStop) {
                if (live.none { it.commandId == signal.commandId }) live += signal
            } else if (signal.isResume) {
                val ended = live.filter { it.activatedAtMs <= signal.activatedAtMs }
                if (ended.isNotEmpty()) {
                    live.removeAll(ended)
                    lastResume = signal
                }
            }
        }
        return StopVerdict(signals = signals, live = live, lastResume = lastResume, corrupt = corrupt)
    }

    /**
     * Parses one line, or answers null.
     *
     * Null rather than an exception is what lets the reader tell a torn trailing write (skip
     * it) from a corrupt line in the middle (fail closed) using the same parse.
     */
    fun parse(
        line: String,
        json: Json,
    ): StopSignal? {
        if (line.isBlank()) return null
        val signal = runCatching { json.decodeFromString(StopSignal.serializer(), line) }.getOrNull() ?: return null
        if (!signal.isStop && !signal.isResume) return null
        if (signal.commandId.isBlank()) return null
        return signal
    }
}

/** What a read of the record returned, including what it could not read. */
data class StopRecord(
    val signals: List<StopSignal> = emptyList(),
    /** Lines that were neither blank, nor parseable, nor a torn trailing write. */
    val corruptLines: Int = 0,
)

/**
 * The append-only file the signals live in.
 *
 * Pure JVM (no Android types beyond the file), so the whole record is exercised by unit tests;
 * [forContext] is the only part that knows where it lives on a phone.
 */
class EmergencyStopStore(
    private val file: File,
) {
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

    /**
     * Appends one signal and flushes it to disk before returning.
     *
     * `fd.sync()` rather than `flush()`: a stop the phone can outlive by a power cut is not a
     * stop, and this is the one write where that difference is the whole control.
     */
    @Synchronized
    fun append(signal: StopSignal) {
        val line = json.encodeToString(StopSignal.serializer(), signal) + "\n"
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { output ->
                output.write(line.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } finally {
            invalidateCache()
        }
    }

    /**
     * Every readable signal, oldest first.
     *
     * A missing file is an empty record, not an error: a phone that has never been stopped
     * has nothing to fold. An unreadable file throws, and every caller that decides about
     * collection treats that as closed rather than open.
     *
     * The torn-write rule: the last line of a file that does not end in a newline is a write
     * interrupted by a crash, so it is dropped quietly. An unparseable line anywhere else is
     * corruption, counted in [StopRecord.corruptLines] so the gate can fail closed on it.
     */
    @Synchronized
    fun read(): StopRecord = readCached().record

    /** The record as the gate reads it. Throws when the file cannot be read at all. */
    fun verdict(): StopVerdict = readCached().verdict

    internal fun fileStamp(): FileStamp {
        val exists = file.exists()
        val isFile = exists && file.isFile
        val canRead = isFile && file.canRead()
        val length = if (isFile) file.length() else 0L
        val lastModified = if (isFile) file.lastModified() else 0L
        return FileStamp(
            path = file.absolutePath,
            exists = exists,
            isFile = isFile,
            canRead = canRead,
            length = length,
            lastModified = lastModified,
        )
    }

    private fun readCached(): CachedRecord {
        val stamp = fileStamp()
        if (!stamp.readable) {
            invalidateCache()
            return readUncached(stamp)
        }
        cachedRecord?.let { entry ->
            if (entry.stamp == stamp) return entry
        }
        val startGen = cacheGeneration
        val loaded = readUncached(stamp)
        if (loaded.record.corruptLines > 0) {
            invalidateCache()
        } else {
            synchronized(cacheLock) {
                if (cacheGeneration == startGen) {
                    cachedRecord = loaded
                }
            }
        }
        return loaded
    }

    private fun readUncached(stamp: FileStamp): CachedRecord {
        if (!stamp.exists) {
            return CachedRecord(stamp = stamp, record = StopRecord(), verdict = StopVerdict())
        }
        val record =
            runCatching {
                diskReads.incrementAndGet()
                val text = file.readText(Charsets.UTF_8)
                val terminated = text.endsWith("\n")
                val lines = text.split("\n")
                val signals = mutableListOf<StopSignal>()
                var corrupt = 0
                lines.forEachIndexed { index, line ->
                    if (line.isBlank()) return@forEachIndexed
                    val parsed = EmergencyStopCollection.parse(line, json)
                    if (parsed != null) {
                        signals += parsed
                        return@forEachIndexed
                    }
                    val tornTail = !terminated && index == lines.lastIndex
                    if (tornTail) {
                        Log.w(TAG, "ignoring a torn trailing write in the stop record")
                    } else {
                        corrupt++
                        Log.w(TAG, "unreadable line in the stop record")
                    }
                }
                StopRecord(signals = signals, corruptLines = corrupt)
            }.onFailure {
                invalidateCache()
            }.getOrThrow()
        val verdict = EmergencyStopCollection.fold(record.signals, corrupt = record.corruptLines > 0)
        return CachedRecord(stamp = stamp, record = record, verdict = verdict)
    }

    /** Whether a stop with this command id is anywhere in the record (a duplicate delivery). */
    fun containsStop(commandId: String): Boolean = read().signals.any { it.isStop && it.commandId == commandId }

    /** Appends a stop and answers the record as it stands after it. */
    fun stop(
        commandId: String,
        source: String,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = EmergencyStopCollection.DEFAULT_WINDOW_MS,
        reason: String = "",
    ): StopVerdict {
        append(EmergencyStopCollection.stopSignal(commandId, source, nowMs, windowMs, reason))
        return verdict()
    }

    /** Appends a resume and answers the record as it stands after it. */
    fun resume(
        commandId: String,
        nowMs: Long = System.currentTimeMillis(),
        issuedAtMs: Long = nowMs,
        reason: String = "",
    ): StopVerdict {
        append(EmergencyStopCollection.resumeSignal(commandId, nowMs, issuedAtMs, reason))
        return verdict()
    }

    internal data class FileStamp(
        val path: String,
        val exists: Boolean,
        val isFile: Boolean,
        val canRead: Boolean,
        val length: Long,
        val lastModified: Long,
    ) {
        val readable: Boolean get() = !exists || (isFile && canRead)
    }

    private data class CachedRecord(
        val stamp: FileStamp,
        val record: StopRecord,
        val verdict: StopVerdict,
    )

    companion object {
        private const val TAG = "PD_EMERGENCY_STOP"

        private val cacheLock = Any()

        @Volatile
        private var cachedRecord: CachedRecord? = null

        @Volatile
        private var cacheGeneration: Long = 0L

        private val diskReads = AtomicLong(0L)

        internal fun invalidateCache() {
            synchronized(cacheLock) {
                cacheGeneration++
                cachedRecord = null
            }
            CollectionGateStore.invalidateCache()
        }

        fun forContext(context: Context): EmergencyStopStore {
            val file = EmergencyStopCollection.fileFor(context)
            return EmergencyStopStore(file)
        }
    }
}
