package com.jeffers.phonediary.guard

import android.content.Context
import android.view.inputmethod.InputMethodManager

/**
 * The packages a pause must never take away, resolved for the phone it is running on.
 *
 * Three surfaces need the same answer — the accessibility service when it decides whether to
 * block, the block screen when it re-checks that its own block is still justified, and the
 * break-glass exit — and until this card only the first had it. `BlockActivity` passed
 * `emptySet()` for both the exemptions and the dialers, so a policy that paused everything
 * while a call was in progress left the block screen standing over the in-call UI: the guard
 * had exempted it, the screen had not, and the screen is what the child can see (R12-A1-07).
 *
 * The rule itself is not repeated here. [PauseScope] owns it, [DialerPackages] resolves the
 * OEM's dialer, and [com.jeffers.phonediary.data.EmergencySafetyFloor] owns the list that no
 * configuration may reach. This object only gathers the device-specific set once so every
 * caller gathers the same one.
 */
object GuardExemptions {
    const val SYSTEM_UI = "com.android.systemui"

    /**
     * @param packages launcher, system UI, keyboards and this app
     * @param dialers the telecom dialer, the `ACTION_DIAL` handlers and the in-call screen
     * @param homeResolved false when no launcher could be named, which is what lets a caller
     *   degrade `scope: all` to `managed` instead of stranding a child with no way home
     */
    data class Exemptions(
        val packages: Set<String>,
        val dialers: Set<String>,
        val homeResolved: Boolean,
    )

    fun resolve(context: Context): Exemptions {
        val app = context.applicationContext
        val packages = mutableSetOf(app.packageName, SYSTEM_UI)

        // The *actual* home app, through the one definition the Device Owner path also uses.
        // A previous version exempted every activity with a HOME intent filter, and on this
        // image that returned Settings — which made the most useful app to block permanently
        // exempt, while the real launcher stayed blockable. [LauncherPackages] discards that
        // placeholder and falls back to a query when the resolver comes back empty, so the
        // guard and the suspension path cannot disagree about which package is home.
        val launcher = LauncherPackages.resolve(app.packageManager)
        val homeResolved = launcher != null
        if (launcher != null) packages.add(launcher)

        // Keyboards too: blocking the IME would make every remaining app unusable, which is
        // not what a pause means.
        runCatching {
            val imm = app.getSystemService(InputMethodManager::class.java)
            imm.enabledInputMethodList.forEach { packages.add(it.packageName) }
        }

        return Exemptions(
            packages = packages.filter { it.isNotBlank() }.toSet(),
            dialers = DialerPackages.resolve(app),
            homeResolved = homeResolved,
        )
    }
}
