package com.jeffers.phonediary.guard

import android.content.Context
import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.ManagedDevicePolicy
import java.time.LocalDate

/**
 * The two runtime facts the guard needs that are not in the signed policy: which place the
 * phone is in, and whether a parent pressed "snow day" this morning.
 *
 * Both are deliberately small and local. A place is stored as the policy's own place id,
 * never as a coordinate — if the policy stops naming that place the stored id simply
 * resolves to nothing, which is the correct answer for a place that was deleted. An
 * override is stored with the date it was pressed, so it cannot survive midnight even if
 * nothing cleans it up.
 */
class ProfileState(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The policy place the platform last reported, or null between places. */
    fun placeId(): String? = prefs.getString(KEY_PLACE, null)

    fun setPlace(id: String?) {
        prefs.edit().putString(KEY_PLACE, id).apply()
    }

    /**
     * Resolve the stored id against the current policy.
     *
     * A stale id (the place was renamed or removed in a policy revision) reads as no
     * place, so the phone falls back to the base schedule rather than to a profile that
     * no longer exists.
     */
    fun placeIn(policy: ManagedDevicePolicy): GeofencePlace? {
        val id = placeId() ?: return null
        return policy.locationProfiles.places.firstOrNull { place -> place.id == id }
    }

    /** Today's override, if one was pressed for today; anything older is discarded. */
    fun override(today: LocalDate = LocalDate.now()): ManualOverride {
        val kind = prefs.getString(KEY_OVERRIDE_KIND, null) ?: return ManualOverride.NONE
        val date = prefs.getString(KEY_OVERRIDE_DATE, null) ?: return ManualOverride.NONE
        val pressed = runCatching { LocalDate.parse(date) }.getOrNull() ?: return ManualOverride.NONE
        val parsed = runCatching { ManualOverride.Kind.valueOf(kind) }.getOrNull() ?: return ManualOverride.NONE
        return ManualOverride(parsed, pressed).takeIf { it.appliesOn(today) } ?: ManualOverride.NONE
    }

    /**
     * Press "snow day" or "sick day" for [date].
     *
     * The override is written as a kind *and* a date together so a half-written preference
     * can never be read as an override for the wrong day.
     */
    fun pressOverride(
        kind: ManualOverride.Kind,
        date: LocalDate = LocalDate.now(),
    ) {
        prefs
            .edit()
            .putString(KEY_OVERRIDE_KIND, kind.name)
            .putString(KEY_OVERRIDE_DATE, date.toString())
            .apply()
    }

    fun clearOverride() {
        val editor = prefs.edit().remove(KEY_OVERRIDE_KIND)
        editor.remove(KEY_OVERRIDE_DATE).apply()
    }

    private companion object {
        const val FILE = "profile_state"
        const val KEY_PLACE = "active_place_id"
        const val KEY_OVERRIDE_KIND = "override_kind"
        const val KEY_OVERRIDE_DATE = "override_date"
    }
}
