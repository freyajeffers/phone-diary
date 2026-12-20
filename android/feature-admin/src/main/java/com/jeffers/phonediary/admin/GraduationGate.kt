package com.jeffers.phonediary.admin

import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.guard.PauseStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The day a managed phone becomes the young adult's own, and the rules that keep it a promise.
 *
 * Two things can go wrong with a graduation date and both are about power. A parent can move
 * it later — "in another year" — which turns an eighteen-year-old's autonomy into a
 * negotiation she loses. Or the date can be read from a clock the phone's owner controls, which
 * makes it reachable early by setting the clock forward.
 *
 * So: the date is bound once, from the first signed policy the phone verifies, and stored in
 * the enrollment. A later policy that names a different date cannot change it; a later date is
 * recorded as a refused extension and the stored promise stands (R10-ADV8-05). Reaching the
 * date allows [DeviceOwnerUnenroller.unenrollSelf] — no parent co-signature, because the whole
 * point is that at eighteen it is not the parent's decision.
 *
 * The time anchor is the enrolment clock in [PauseStore], which advances on `elapsedRealtime`
 * inside one boot. The Rekor-anchored `integratedTime` check that R9-WO/W12-02E adds is a
 * further hardening of the same decision, not a replacement for this rule.
 */
object GraduationGate {
    /** A promise may not reach beyond five years: a phone is not managed into adulthood. */
    const val MAX_YEARS_AHEAD_DAYS = 5L * 366L

    /** What the phone may do about the date right now. */
    sealed interface Decision {
        /** No date has been bound. Nothing happens. */
        data object NotSet : Decision

        /** A date is bound and it has not arrived. */
        data class NotYet(
            val graduationAt: String,
        ) : Decision

        /** The date has arrived: the phone may release itself. */
        data class MayGraduate(
            val graduationAt: String,
        ) : Decision
    }

    /** The stored promise, as epoch days, or null when there is none or it is unreadable. */
    fun storedEpochDay(graduationAt: String?): Long? {
        val value = graduationAt?.trim().orEmpty()
        if (value.isEmpty()) return null
        val day = value.substringBefore('T').substringBefore(' ')
        return runCatching { LocalDate.parse(day).toEpochDay() }.getOrNull()
    }

    fun decision(
        graduationAt: String?,
        nowMillis: Long,
    ): Decision {
        val epochDay = storedEpochDay(graduationAt) ?: return Decision.NotSet
        val nowDay =
            Instant
                .ofEpochMilli(nowMillis)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toEpochDay()
        val text = graduationAt?.trim().orEmpty()
        return if (nowDay >= epochDay) Decision.MayGraduate(text) else Decision.NotYet(text)
    }

    /**
     * Whether a policy's date may become this phone's promise.
     *
     * Only the first one can, and only if it is inside the five-year sunset. Everything else is
     * refused: a phone that has already bound a date has been promised it.
     */
    fun bindingAllowed(
        stored: String?,
        incoming: String?,
        nowMillis: Long,
    ): Binding {
        val proposed = storedEpochDay(incoming)
        if (proposed == null) return Binding.Ignore
        val existing = storedEpochDay(stored)
        if (existing != null) {
            return if (existing == proposed) Binding.AlreadyBound else Binding.RefusedExtension
        }
        val today =
            Instant
                .ofEpochMilli(nowMillis)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toEpochDay()
        if (proposed - today > MAX_YEARS_AHEAD_DAYS) return Binding.RefusedTooFar
        return Binding.Bind
    }

    enum class Binding {
        /** The policy names no usable date. */
        Ignore,

        /** The stored promise is the same date. */
        AlreadyBound,

        /** A different date arrived after one was bound: refused, the first one stands. */
        RefusedExtension,

        /** Further out than the five-year sunset. */
        RefusedTooFar,

        /** First bound. */
        Bind,
    }

    /**
     * Binds the date the first time and records every attempt to move it.
     *
     * Runs on every accepted policy, so a family that publishes weekly produces one receipt at
     * most per change rather than one per sync.
     */
    fun reconcile(
        context: Context,
        graduationAt: String?,
    ): Binding {
        val store = DeviceStore(context)
        val stored = store.load()?.graduationAt
        val bindingNow =
            runCatching { PauseStore(context).clock() }
                .map { it.nowMillis() }
                .getOrDefault(System.currentTimeMillis())
        val binding = bindingAllowed(stored, graduationAt, bindingNow)
        when (binding) {
            Binding.Bind -> {
                if (store.bindGraduationAtOnce(graduationAt.orEmpty())) {
                    CaptureLog.forContext(context).record(
                        "GRADUATION_AT_BOUND",
                        "This phone stops being managed on ${graduationAt.orEmpty()}",
                    )
                }
            }
            Binding.RefusedExtension ->
                CaptureLog.forContext(context).record(
                    "GRADUATION_EXTENSION_REFUSED",
                    "A later policy tried to move this phone's graduation date; the first one stands",
                )
            Binding.RefusedTooFar ->
                CaptureLog.forContext(context).record(
                    "GRADUATION_REFUSED_SUNSET",
                    "A graduation date beyond five years was not bound",
                )
            Binding.AlreadyBound, Binding.Ignore -> Unit
        }
        return binding
    }

    /** The stored promise evaluated against this phone's anchored clock. */
    fun status(context: Context): Decision {
        val stored = DeviceStore(context).load()?.graduationAt
        val now = runCatching { PauseStore(context).clock().nowMillis() }.getOrDefault(System.currentTimeMillis())
        return decision(stored, now)
    }
}
