package com.jeffers.phonediary.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

// The app's motion vocabulary: three lengths, one instant answer, and the platform setting
// that decides which of the two a person gets.
//
// Phone Diary is not an animated product, and that is the design rather than an omission:
// a screen a child opens while a parent is watching should show its answer, not perform
// arriving at it. What motion this app does have is the kind that explains a change —
// a check drawing on a consent card, a flag appearing under a button, a section filling
// in while it is read. Each of those takes one of three lengths and nothing takes a
// fourth, so a reviewer can ask "which length is this and why" rather than judging an
// arbitrary number.
//
// The instant case is not a shorter animation. Android's *Developer options > Animator
// duration scale* is how a motion-sensitive or vestibular-disordered person turns motion
// off system-wide — a scale of zero means "do not animate", and the platform's own
// accessibility shortcut for it zeroes all three scales at once. Reading that scale and
// collapsing the duration to zero is the difference between honouring the choice and
// animating anyway because the composable only ever asked for 200ms. [LocalReducedMotion]
// exists for the decisions that are not a duration at all — a skeleton that should hold
// still instead of breathing, a surface that should appear rather than cross-fade — so a
// reader who asked for stillness does not get a pulse that is technically 0ms long.

/**
 * The three lengths the app's motion is made of, plus the instant answer.
 *
 * The values are the plan's, not a preference: `120` for a direct answer to a press,
 * `200` for a surface that arrives or leaves, `280` for the longest transition the app
 * allows itself. A duration that is not one of these is a decision somebody made alone,
 * and the visual matrix (`PhoneDiaryVisualMatrixTest`) renders all three so a change to
 * one is visible in the diff rather than argued about in review.
 */
internal object MotionTokens {
    /** No motion: what a reader who turned animations off gets, and the ceiling for every
     *  other token when the scale reaches zero. */
    const val INSTANT: Int = 0

    /** A direct answer to a press: a check drawing, a chip changing state. */
    const val FAST: Int = 120

    /** A surface arriving or leaving: an answer appearing under the button that caused it. */
    const val BASE: Int = 200

    /** The longest the app takes: a whole section replacing itself. */
    const val SLOW: Int = 280

    /**
     * One breath of a skeleton, in milliseconds.
     *
     * Deliberately far slower than any transition: a skeleton is not an arrival, it is the
     * shape of something that is still being read, and a placeholder that pulses at the
     * speed of a transition reads as a progress bar that is nearly done. At 1,600ms the
     * pulse is slower than resting breathing, which is the pace this app is willing to
     * show a child who is waiting.
     */
    const val SKELETON_BREATH: Int = 1_600
}

/**
 * Whether the person using this phone has asked for no motion.
 *
 * A scale of zero or below is the platform's own "do not animate": it is what the
 * accessibility shortcut writes, and a negative value is not something Android produces,
 * so reading it as "off" is the safe direction — the failure mode of drawing a change
 * immediately is a change that is there, and the failure mode of ignoring the setting is
 * a control that moves for someone who asked it not to.
 */
internal fun reducedMotion(durationScale: Float): Boolean = durationScale <= 0f

/**
 * The animator duration scale in force, defaulting to normal.
 *
 * Read once per window by [PdMotionProvider] rather than per animation: the setting is a
 * developer option a person chooses deliberately, not something that changes frame to
 * frame, and a composable that reads it itself has to remember to do so on every call
 * site. A settings provider that throws (a device with a restricted content resolver)
 * yields the normal scale, because a missing answer is not permission to skip motion.
 */
internal fun readAnimatorDurationScale(context: Context): Float =
    runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)

/**
 * The scale every animation in the window should multiply its token by.
 *
 * Provided by [PdMotionProvider] alongside [LocalReducedMotion]. A value between zero and
 * one is a person who asked for motion to be faster rather than absent, and the kit
 * honours it by scaling the token instead of snapping to zero.
 */
internal val LocalMotionScale = compositionLocalOf { 1f }

/**
 * True when motion should be replaced by its end state.
 *
 * The duration arithmetic already collapses at a scale of zero ([pdMotionDuration]); this
 * flag is for the composables whose animation is not a duration — a breathing skeleton, a
 * cross-fade — so the same setting reaches them without each one re-reading Settings.
 */
internal val LocalReducedMotion = compositionLocalOf { false }

/**
 * Provides the window's motion settings to everything drawn inside it.
 *
 * `AppSurface` wraps every screen in this, so a composable deep in the tree does not need
 * a Context or a ContentResolver to know whether it may animate. The default values (normal
 * speed, motion allowed) are what a preview or a unit test gets when it renders a card on
 * its own, which is the same default the platform uses.
 */
@Composable
internal fun PdMotionProvider(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scale = remember(context) { readAnimatorDurationScale(context) }
    CompositionLocalProvider(
        LocalMotionScale provides scale,
        LocalReducedMotion provides reducedMotion(scale),
        content = content,
    )
}
