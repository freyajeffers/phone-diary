package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log

/**
 * The stop a parent can order: collection halts until a later signed resume opens it again
 * (R9-SM-01).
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

    /** Categories that only the person holding the phone may turn on. */
    val LOCAL_CONSENT_REQUIRED: Set<String> =
        setOf(
            "screen_text",
            "comms",
            "sms_text",
            "call_text",
            "audio",
            "camera",
            "location_precise",
            // Notification words are other people's words. The collector kept its own switch for
            // this one, which meant a category could read as "off" on the phone while the
            // collector still read it; it asks this gate as well now, so the answer is one.
            "notification_text",
            // A file inventory is a picture of what she keeps on her phone, which is hers to
            // agree to on the phone itself and not only in a parent's policy.
            "file_system",
        )

    @Volatile
    private var resolver: (String) -> Boolean = { false }

    @Volatile
    private var revoker: (String, String) -> Unit = { _, _ -> }

    /** Installs the local consent source. Called once at process start. */
    fun install(
        resolver: (String) -> Boolean,
        revoker: (String, String) -> Unit = { _, _ -> },
    ) {
        this.resolver = resolver
        this.revoker = revoker
    }

    /** True when the category may be collected: not Class D, or locally consented. */
    fun allows(category: String): Boolean {
        if (category !in LOCAL_CONSENT_REQUIRED) return true
        return runCatching { resolver(category) }.getOrDefault(false)
    }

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

/** SharedPreferences adapter for [CollectionGate]; never stores captured content. */
class CollectionGateStore(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun state(): CollectionGateState {
        // A file that does not exist yet is an open gate: nothing has ever stopped.
        if (!prefs.contains(KEY_SCHEMA)) return CollectionGateState()
        if (prefs.getInt(KEY_SCHEMA, 0) != SCHEMA) {
            // Something wrote this file that was not this class. Collecting on an unreadable
            // gate is the one failure that cannot be noticed, so it reads as stopped.
            Log.w(TAG, "collection gate schema is unreadable; treating collection as stopped")
            return CollectionGateState(stopped = true, reason = "gate_unreadable")
        }
        return CollectionGateState(
            stopped = prefs.getBoolean(KEY_STOPPED, false),
            since = prefs.getLong(KEY_SINCE, 0L),
            commandId = prefs.getString(KEY_COMMAND_ID, null),
            reason = prefs.getString(KEY_REASON, null),
        )
    }

    fun isOpen(): Boolean = CollectionGate.open(state())

    fun stop(receipt: CollectionGate.StopReceipt): CollectionGateState {
        val next = CollectionGate.stop(state(), receipt)
        write(next)
        return next
    }

    fun resume(receipt: CollectionGate.ResumeReceipt): CollectionGateState {
        val next = CollectionGate.resume(state(), receipt)
        write(next)
        return next
    }

    private fun write(state: CollectionGateState) {
        // commit(), not apply(): a stop the process can outlive is not a stop.
        prefs
            .edit()
            .putInt(KEY_SCHEMA, SCHEMA)
            .putBoolean(KEY_STOPPED, state.stopped)
            .putLong(KEY_SINCE, state.since)
            .putString(KEY_COMMAND_ID, state.commandId)
            .putString(KEY_REASON, state.reason)
            .commit()
    }

    companion object {
        private const val TAG = "PD_COLLECTION_GATE"
        private const val PREFS = "collection_gate"
        private const val SCHEMA = 1
        private const val KEY_SCHEMA = "schema"
        private const val KEY_STOPPED = "stopped"
        private const val KEY_SINCE = "since"
        private const val KEY_COMMAND_ID = "command_id"
        private const val KEY_REASON = "reason"

        /** The one question a collector asks before it reads anything. */
        fun isOpen(context: Context): Boolean = CollectionGateStore(context).isOpen()
    }
}
