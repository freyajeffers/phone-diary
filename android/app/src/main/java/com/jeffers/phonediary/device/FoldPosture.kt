package com.jeffers.phonediary.device

import android.app.Activity
import android.content.Context
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/**
 * What shape the device is in *right now*: folded shut, open flat, propped as a tabletop, or
 * held like a book.
 *
 * This is the one thing about a foldable that a policy cannot ask about and a parent cannot
 * see: the same phone is two screens in one session, and a layout that suits the inner
 * display wastes the outer one. Android reports it as a [FoldingFeature] on the window, and
 * the four postures below are the plan's vocabulary, decided in one pure function so every
 * branch can be tested without a hinge.
 *
 * A slab phone reports [NOT_FOLDABLE] rather than one of the shapes: "folded" on a device
 * that cannot fold is a lie a dashboard would render as a state.
 */
enum class PdPosture(
    val wireValue: String,
) {
    FOLDED("folded"),
    UNFOLDED_FLAT("unfolded_flat"),
    TABLETOP("tabletop"),
    BOOK("book"),
    NOT_FOLDABLE("not_foldable"),
    UNKNOWN("unknown"),
}

/**
 * A fold, reduced to the three facts that decide posture.
 *
 * Reduced rather than passed through as a [FoldingFeature] so the decision is testable:
 * a `FoldingFeature` is an interface with platform implementations, and enough of the
 * posture logic is wrong in the obvious implementation that it needs tests.
 */
data class Fold(
    val horizontal: Boolean,
    val halfOpened: Boolean,
    val separating: Boolean,
)

object FoldPosture {
    /**
     * The posture of a window with [folds] in it.
     *
     * The order matters and is the whole rule:
     *
     * - a half-opened horizontal fold is a tabletop (the bottom half is a stand);
     * - a half-opened vertical fold is a book (one page each side);
     * - any other fold — flat, or a fold this window does not span — is an open display;
     * - no fold at all on a device with a hinge means the hinge is folded shut, so this is
     *   the outer screen;
     * - no fold and no hinge is a slab.
     *
     * A non-separating fold is still a fold: on some panels it is a crease that occludes
     * nothing, and the window is one continuous surface.
     */
    fun classify(
        folds: List<Fold>,
        hingeCapable: Boolean,
    ): PdPosture {
        val fold = folds.firstOrNull { it.separating } ?: folds.firstOrNull()
        return when {
            fold == null && !hingeCapable -> PdPosture.NOT_FOLDABLE
            fold == null -> PdPosture.FOLDED
            fold.halfOpened && fold.horizontal -> PdPosture.TABLETOP
            fold.halfOpened -> PdPosture.BOOK
            else -> PdPosture.UNFOLDED_FLAT
        }
    }

    /** The folds in a layout, as this file's own type. */
    fun folds(layout: WindowLayoutInfo): List<Fold> =
        layout.displayFeatures
            .filterIsInstance<FoldingFeature>()
            .map { feature ->
                Fold(
                    horizontal = feature.orientation == FoldingFeature.Orientation.HORIZONTAL,
                    halfOpened = feature.state == FoldingFeature.State.HALF_OPENED,
                    separating = feature.isSeparating,
                )
            }
}

/**
 * The last posture this phone drew in, kept between launches.
 *
 * The posture can only be observed while the app is on screen, and a sync usually runs
 * afterwards with no window to measure — so the reading is stored when it happens and
 * carried out with the next check-in, rather than reported as a live fact it is not.
 * [observedAtEpochMillis] is what lets a reader tell a posture from this morning from one
 * from last week.
 */
class FoldPostureStore(
    context: Context,
) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun record(
        posture: PdPosture,
        atEpochMillis: Long,
    ) {
        preferences
            .edit()
            .putString(KEY_POSTURE, posture.wireValue)
            .putLong(KEY_OBSERVED_AT, atEpochMillis)
            .apply()
    }

    fun posture(): PdPosture {
        val stored = preferences.getString(KEY_POSTURE, null) ?: return PdPosture.UNKNOWN
        return PdPosture.entries.firstOrNull { it.wireValue == stored } ?: PdPosture.UNKNOWN
    }

    fun observedAtEpochMillis(): Long = preferences.getLong(KEY_OBSERVED_AT, 0L)

    private companion object {
        const val PREFS = "posture"
        const val KEY_POSTURE = "fold_posture"
        const val KEY_OBSERVED_AT = "fold_posture_at"
    }
}

/**
 * Watches the window for folds and records the posture, debounced.
 *
 * 500ms, because a fold is a physical gesture: the hinge reports its angle continuously
 * while a hand opens the phone, and every intermediate angle is a HALF_OPENED state that
 * would otherwise be written to disk several times on the way to being flat. `conflate()`
 * keeps only the newest reading while the collector is settling, so a fast fold records its
 * end state once rather than every angle it passed through.
 *
 * Started from the activity that owns the window and stopped with its scope. Nothing here
 * throws: a device whose window backend refuses is a device with an unknown posture, not a
 * crash on launch.
 */
object FoldPostureReporter {
    private const val SETTLE_MILLIS = 500L

    fun watch(
        activity: Activity,
        scope: CoroutineScope,
    ) {
        val store = FoldPostureStore(activity)
        val hingeCapable = DeviceCapabilities.read(activity).foldable
        scope.launch {
            runCatching {
                WindowInfoTracker
                    .getOrCreate(activity)
                    .windowLayoutInfo(activity)
                    .conflate()
                    .collect { layout ->
                        val posture = FoldPosture.classify(FoldPosture.folds(layout), hingeCapable)
                        delay(SETTLE_MILLIS)
                        store.record(posture, System.currentTimeMillis())
                    }
            }
        }
    }
}
