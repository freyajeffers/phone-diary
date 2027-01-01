package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log

/**
 * The stop a parent can order: collection halts while a stop is live (R9-SM-01).
 *
 * The phone used to have no way to be told "stop recording everything, now". A parent could
 * narrow a policy, and the device would re-read it on its next sync — which is a different
 * promise: it is slow, it is silent, and it is reversible by whoever can write a policy row.
 * A safety stop is the opposite of all three, so it is its own control:
 *
 * - it is *immediate*: the gate is checked by every collector before it reads a field, and the
 *   command that carries it is applied when the sync that delivered it runs;
 * - it is *loud*: the stop is written to the child's own receipt (`CaptureLog`) and to the
 *   queue as an `EMERGENCY_STOP_COLLECTION` event, so the parent's timeline shows the stop
 *   rather than merely going quiet;
 * - it is *one-way against policy*: no policy push can clear it. Only a later signed
 *   `resume_collection` command does, because a stop that a routine sync could undo is a
 *   suggestion rather than a safety control.
 *
 * The stop itself is not a boolean any more. [EmergencyStopStore] is the append-only record of
 * every stop and resume, and [decide] is this object's answer over it: collection is blocked
 * while any unexpired stop is live, and *blocked* also when the record cannot be read at all.
 * The consent half below is the other interlock the same collectors ask, so [allows] answers
 * both questions rather than one.
 *
 * Like the rest of this package the transitions are pure so they can be tested without a
 * device, and the store is a thin adapter that writes synchronously — a stop that is lost
 * because the process died before the write flushed is not a stop.
 */
data class CollectionGateState(
    val stopped: Boolean = false,
    val since: Long = 0L,
    val commandId: String? = null,
    val reason: String? = null,
)

object CollectionGate {
    /** What a stop is composed of. Only a verified command produces one. */
    data class StopReceipt(
        val commandId: String,
        val stoppedAt: Long,
        val reason: String,
    ) {
        init {
            require(commandId.isNotBlank()) { "a stop must name the command that ordered it" }
        }
    }

    /** What reopens collection. Only a verified, later command produces one. */
    data class ResumeReceipt(
        val commandId: String,
        val issuedAt: Long,
    ) {
        init {
            require(commandId.isNotBlank()) { "a resume must name the command that ordered it" }
        }
    }

    /** What the gate answered. A collector reads this before it reads anything else. */
    sealed interface Verdict {
        data object Open : Verdict

        data class Blocked(
            val reason: String,
        ) : Verdict
    }

    /** A stop is live: inside its window, or holding until a resume when it has none. */
    const val REASON_STOP_ACTIVE: String = "emergency_stop_active"

    /** The record exists but cannot be trusted, so the gate stays closed. */
    const val REASON_UNREADABLE: String = "gate_unreadable"

    const val TAG: String = "PD_COLLECTION_GATE"

    /** Virtual gate requiring v2 screenshot disclosure consent on top of `screen_text`. */
    const val CATEGORY_SCREEN_SCREENSHOT: String = "screen_screenshot"

    fun open(state: CollectionGateState): Boolean = !state.stopped

    /**
     * The first stop wins.
     *
     * A second stop cannot move the clock backwards onto a moment when collection was still
     * running, because the receipt's own start time is what a parent would be shown.
     */
    fun stop(
        state: CollectionGateState,
        receipt: StopReceipt,
    ): CollectionGateState =
        if (state.stopped) {
            state
        } else {
            CollectionGateState(
                stopped = true,
                since = receipt.stoppedAt,
                commandId = receipt.commandId,
                reason = receipt.reason,
            )
        }

    /**
     * A resume only reopens a gate that is already closed, and only when it was issued at or
     * after the stop.
     *
     * The second rule is the replay guard: the resume command that a parent sent *before* the
     * emergency stop is still a valid signature, and applying it afterwards would quietly
     * re-enable collection during the window the stop exists to protect.
     */
    fun resume(
        state: CollectionGateState,
        receipt: ResumeReceipt,
    ): CollectionGateState =
        if (!state.stopped || receipt.issuedAt < state.since) {
            state
        } else {
            CollectionGateState()
        }

    /**
     * The decision over the record.
     *
     * Three answers, and the order matters: a record with an unreadable line is refused before
     * anything in it is believed (a stop that was edited out is worse than one that is still
     * there), then a live stop blocks, and only a record that is readable and clear lets
     * collection run.
     */
    fun decide(
        record: StopVerdict,
        nowMs: Long,
    ): Verdict =
        when {
            record.corrupt -> Verdict.Blocked(REASON_UNREADABLE)
            record.stoppedAt(nowMs) -> Verdict.Blocked(REASON_STOP_ACTIVE)
            else -> Verdict.Open
        }

    /**
     * [decide] over a reader that may fail.
     *
     * This is the fail-closed edge: a record that cannot be read throws, and a gate that
     * cannot be evaluated must stay closed, because collecting through an unreadable gate is
     * the one failure nobody would notice.
     */
    fun evaluate(
        read: () -> StopVerdict,
        nowMs: Long,
    ): Verdict =
        runCatching { decide(read(), nowMs) }
            .onFailure { error -> Log.w(TAG, "the stop record could not be read; collection stays blocked", error) }
            .getOrElse { Verdict.Blocked(REASON_UNREADABLE) }

    /** Categories that only the person holding the phone may turn on. */
    val LOCAL_CONSENT_REQUIRED: Set<String> =
        setOf(
            "screen_text",
            CATEGORY_SCREEN_SCREENSHOT,
            "comms",
            "sms_metadata",
            "call_log",
            "sms_text",
            "call_text",
            "audio",
            "camera",
            "location_precise",
            // Notification words are other people's words and require their own local yes.
            "notification_text",
            // A file inventory is a picture of what she keeps on her phone, which is hers to
            // agree to on the phone itself and not only in a parent's policy.
            "file_system",
        )

    @Volatile
    private var resolver: (String) -> Boolean = { false }

    @Volatile
    private var revoker: (String, String) -> Unit = { _, _ -> }

    /**
     * The stop interlock, as the application installs it: the same question the collectors ask
     * through [CollectionGateStore.isOpen]. Defaults to open so a test or a module that has not
     * installed one is not silently stopped by the absence.
     */
    @Volatile
    private var interlock: () -> Boolean = { true }

    /** Installs the local consent source and the stop interlock. Called once at process start. */
    fun install(
        resolver: (String) -> Boolean,
        revoker: (String, String) -> Unit = { _, _ -> },
        interlock: () -> Boolean = { true },
    ) {
        this.resolver = resolver
        this.revoker = revoker
        this.interlock = interlock
    }

    /**
     * True when the category may be collected: the stop interlock is open and, for Class D,
     * the person holding the phone has said yes.
     *
     * A closed interlock answers no for every category, including the ones that need no local
     * consent: an emergency stop halts collection, not just the consented half of it.
     */
    fun allows(category: String): Boolean {
        // The interlock is asked on every call, not cached: the stop can be recorded between
        // two reads in the same process, and a collector must see it on its next one.
        if (!interlockOpen()) return false
        if (category !in LOCAL_CONSENT_REQUIRED) return true
        return runCatching { resolver(category) }.getOrDefault(false)
    }

    /** Fails closed: an interlock that throws has not said yes. */
    private fun interlockOpen(): Boolean = runCatching { interlock() }.getOrDefault(false)

    fun requiresLocalConsent(category: String): Boolean = category in LOCAL_CONSENT_REQUIRED

    /**
     * Withdraws a local yes and, when the caller supplies one, records why.
     *
     * Revocation is deliberately local and immediate: a child who turns a category off must
     * stop being read on the next event, whether or not the server accepted the change. The
     * revoker only runs so the household can be told.
     */
    fun revoke(
        category: String,
        reason: String = "revoked on the phone",
    ) {
        runCatching { revoker(category, reason) }
    }

    /** A category from the policy that must be reported to the child before it can run. */
    fun escalations(requiredCategories: Collection<String>): Set<String> {
        val required = requiredCategories.filter(::requiresLocalConsent)
        return required.toSet()
    }
}

/**
 * The interlock's storage: the append-only stop record, plus the legacy preferences file an
 * older build wrote.
 *
 * Everything a collector asks goes through [isOpen], and every stop goes through [stop] or
 * [stopLocal], so there is one place that reads the record and one place that writes it.
 *
 * The legacy file is read, never written: a phone that was stopped before this record existed
 * has `stopped = true` in `collection_gate` preferences, and treating that as "no stop" would
 * quietly reopen collection on upgrade. Its stop is folded in as a signal with no window, so it
 * holds until a resume. A preferences file with an unknown schema is corruption, and corruption
 * is closed.
 */
class CollectionGateStore(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val record = EmergencyStopStore.forContext(appContext)

    /** The record, with the legacy stop folded in. Throws when the file cannot be read. */
    fun verdict(nowMs: Long = System.currentTimeMillis()): StopVerdict {
        val stamp = record.fileStamp()
        val legacyState = legacy()
        if (!stamp.readable) {
            invalidateCache()
            val stored = runCatching { record.read() }.onFailure { invalidateCache() }.getOrThrow()
            return EmergencyStopCollection.fold(
                legacyState.signals + stored.signals,
                corrupt = stored.corruptLines > 0 || legacyState.corrupt,
            )
        }
        val key = GateCacheKey(stamp, legacyState)
        cachedVerdict?.let { entry ->
            if (entry.key == key) return entry.verdict
        }
        val startGen = cacheGeneration
        val stored = runCatching { record.read() }.onFailure { invalidateCache() }.getOrThrow()
        val corrupt = stored.corruptLines > 0 || legacyState.corrupt
        val verdict = EmergencyStopCollection.fold(legacyState.signals + stored.signals, corrupt = corrupt)
        if (corrupt) {
            invalidateCache()
        } else {
            synchronized(cacheLock) {
                if (cacheGeneration == startGen) {
                    cachedVerdict = CachedVerdict(key, verdict)
                }
            }
        }
        return verdict
    }

    /** The gate's answer, failing closed when the record cannot be read. */
    fun decision(nowMs: Long = System.currentTimeMillis()): CollectionGate.Verdict {
        val read = { verdict(nowMs) }
        return CollectionGate.evaluate(read, nowMs)
    }

    fun state(nowMs: Long = System.currentTimeMillis()): CollectionGateState {
        val verdict =
            runCatching { verdict(nowMs) }
                .getOrElse { return stoppedUnreadable() }
        if (verdict.corrupt) return stoppedUnreadable()
        val holding = verdict.holdingAt(nowMs) ?: return CollectionGateState()
        return CollectionGateState(
            stopped = true,
            since = holding.activatedAtMs,
            commandId = holding.commandId,
            reason = holding.reason.ifBlank { CollectionGate.REASON_STOP_ACTIVE },
        )
    }

    fun isOpen(nowMs: Long = System.currentTimeMillis()): Boolean = decision(nowMs) is CollectionGate.Verdict.Open

    /**
     * Publishes a stop. The window is the stop's own: the 72 hours a remote action buys, or
     * [EmergencyStopCollection.NO_WINDOW] for a stop that holds until a resume.
     */
    fun stop(
        receipt: CollectionGate.StopReceipt,
        windowMs: Long = EmergencyStopCollection.DEFAULT_WINDOW_MS,
    ): CollectionGateState {
        record.append(
            EmergencyStopCollection.stopSignal(
                commandId = receipt.commandId,
                source = EmergencyStopCollection.SOURCE_PARENT,
                nowMs = receipt.stoppedAt,
                windowMs = windowMs,
                reason = receipt.reason,
            ),
        )
        return state()
    }

    /**
     * Publishes a stop the person holding the phone made. It has no window: a local stop is
     * ended by a local resume or by resetting the phone, not by a clock.
     */
    fun stopLocal(
        nowMs: Long = System.currentTimeMillis(),
        reason: String = EmergencyStopCollection.REASON_LOCAL,
    ): CollectionGateState {
        record.append(
            EmergencyStopCollection.stopSignal(
                commandId = EmergencyStopCollection.LOCAL_COMMAND,
                source = EmergencyStopCollection.SOURCE_LOCAL,
                nowMs = nowMs,
                windowMs = EmergencyStopCollection.NO_WINDOW,
                reason = reason,
            ),
        )
        return state(nowMs)
    }

    fun resume(receipt: CollectionGate.ResumeReceipt): CollectionGateState {
        record.append(
            EmergencyStopCollection.resumeSignal(
                commandId = receipt.commandId,
                nowMs = System.currentTimeMillis(),
                issuedAtMs = receipt.issuedAt,
                reason = EmergencyStopCollection.REASON_RESUMED,
            ),
        )
        return state()
    }

    /** The legacy preferences, folded in as a stop with no window. */
    private fun legacy(): Legacy {
        // A file that does not exist yet is an open gate: nothing has ever stopped.
        if (!prefs.contains(KEY_SCHEMA)) return Legacy()
        if (prefs.getInt(KEY_SCHEMA, 0) != SCHEMA) {
            // Something wrote this file that was not this class. Collecting on an unreadable
            // gate is the one failure that cannot be noticed, so it reads as stopped.
            Log.w(CollectionGate.TAG, "legacy collection gate schema is unreadable; treating collection as stopped")
            return Legacy(corrupt = true)
        }
        if (!prefs.getBoolean(KEY_STOPPED, false)) return Legacy()
        val since = prefs.getLong(KEY_SINCE, 0L)
        return Legacy(
            signals =
                listOf(
                    StopSignal(
                        signal = EmergencyStopCollection.STOPPED,
                        commandId = prefs.getString(KEY_COMMAND_ID, null) ?: LEGACY_COMMAND,
                        source = EmergencyStopCollection.SOURCE_LEGACY,
                        recordedAtMs = since,
                        activatedAtMs = since,
                        expiresAtMs = 0L,
                        reason = prefs.getString(KEY_REASON, null) ?: CollectionGate.REASON_STOP_ACTIVE,
                    ),
                ),
        )
    }

    private fun stoppedUnreadable(): CollectionGateState {
        val reason = CollectionGate.REASON_UNREADABLE
        return CollectionGateState(stopped = true, reason = reason)
    }

    private data class Legacy(
        val signals: List<StopSignal> = emptyList(),
        val corrupt: Boolean = false,
    )

    private data class GateCacheKey(
        val fileStamp: EmergencyStopStore.FileStamp,
        val legacy: Legacy,
    )

    private data class CachedVerdict(
        val key: GateCacheKey,
        val verdict: StopVerdict,
    )

    companion object {
        private const val PREFS = "collection_gate"
        private const val SCHEMA = 1
        private const val KEY_SCHEMA = "schema"
        private const val KEY_STOPPED = "stopped"
        private const val KEY_SINCE = "since"
        private const val KEY_COMMAND_ID = "command_id"
        private const val KEY_REASON = "reason"
        private const val LEGACY_COMMAND = "legacy-pre-record-stop"

        private val cacheLock = Any()

        @Volatile
        private var cachedVerdict: CachedVerdict? = null

        @Volatile
        private var cacheGeneration: Long = 0L

        internal fun invalidateCache() {
            synchronized(cacheLock) {
                cacheGeneration++
                cachedVerdict = null
            }
        }

        /** The one question a collector asks before it reads anything. */
        fun isOpen(context: Context): Boolean = CollectionGateStore(context).isOpen()
    }
}
