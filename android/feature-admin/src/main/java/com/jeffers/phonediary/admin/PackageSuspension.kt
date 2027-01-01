package com.jeffers.phonediary.admin

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.jeffers.phonediary.data.EmergencySafetyFloor

/** Whether the platform has a package installed for the person holding the phone. */
enum class PackageInstallState {
    INSTALLED,
    NOT_INSTALLED,
    UNREADABLE,
}

/**
 * Installed-for-this-user answers, asked in one place.
 *
 * `getInstalledApplications(MATCH_UNINSTALLED_PACKAGES)` also returns packages that were
 * uninstalled with their data kept — on a retail phone that is dozens of stripped carrier
 * and OEM preloads — and every Device Policy question about one of them throws. An absent
 * package is not an unreadable policy, so the two answers are separate states: only
 * [PackageInstallState.UNREADABLE] may close a control, because it is the only one that
 * says the platform refused to answer.
 */
object InstalledPackage {
    /**
     * Reads a package whether or not its components are disabled, but never the retained
     * data of one that is gone. `MATCH_UNINSTALLED_PACKAGES` is deliberately absent: it is
     * what makes a stripped preload look installed.
     */
    const val READ_FLAGS = PackageManager.MATCH_DISABLED_COMPONENTS

    fun isInstalledForUser(flags: Int): Boolean = (flags and ApplicationInfo.FLAG_INSTALLED) != 0

    fun state(
        packageManager: PackageManager,
        packageName: String,
    ): PackageInstallState =
        state {
            packageManager.getApplicationInfo(
                packageName,
                PackageManager.ApplicationInfoFlags.of(READ_FLAGS.toLong()),
            )
        }

    /**
     * Classifies [read] without turning an absent package into a failure. Any exception
     * other than "no such package" stays [PackageInstallState.UNREADABLE] so a caller keeps
     * failing closed on a platform it could not read.
     */
    fun state(read: () -> ApplicationInfo): PackageInstallState =
        try {
            if (isInstalledForUser(read().flags)) {
                PackageInstallState.INSTALLED
            } else {
                PackageInstallState.NOT_INSTALLED
            }
        } catch (ignored: PackageManager.NameNotFoundException) {
            PackageInstallState.NOT_INSTALLED
        } catch (ignored: Exception) {
            PackageInstallState.UNREADABLE
        }
}

/** Which installed packages are suspended, and which suspension reads genuinely failed. */
data class SuspensionRead(
    val suspended: List<String>,
    val readErrors: List<String>,
)

/**
 * What one reconciliation has to change, computed before anything is applied.
 *
 * `reconcile()` used to clear every suspension and then re-apply the whole set, which left a
 * window — one `setPackagesSuspended` call wide — in which a child could open an app the
 * family had blocked. It also re-suspended every unchanged package on every watchdog tick,
 * so the platform was asked to change state that was already correct hundreds of times a day
 * (R12-A1-04).
 *
 * The plan is therefore a diff, and it is a value so the rule can be pinned by a test:
 * nothing already correct is touched, and nothing the phone must never lose is released even
 * if the policy no longer names it.
 */
data class SuspensionDelta(
    val suspend: Set<String>,
    val release: Set<String>,
) {
    val isEmpty: Boolean get() = suspend.isEmpty() && release.isEmpty()
}

/**
 * One package's suspension state as the platform answered it.
 *
 * Three values, not two: a read the platform refused is not the same fact as "not suspended",
 * and a caller that folds the refusal into `false` releases an app it never managed to look at.
 */
enum class SuspensionState {
    SUSPENDED,
    NOT_SUSPENDED,

    /** The platform would not answer. Neither re-suspend nor release: stay as we are. */
    UNREADABLE,
}

/** What a read of the platform's suspension state said, per package. */
data class AppliedSuspensions(
    val suspended: Set<String> = emptySet(),
    val unreadable: Set<String> = emptySet(),
)

/**
 * Reads suspension state without treating an absent package as an unreadable policy.
 *
 * A phone that shipped with carrier and OEM apps stripped keeps those packages in the
 * inventory, and `isPackageSuspended` throws for every one of them. Counting each throw as
 * a failed check reported sixty-nine `suspended:<package>` errors on the moto g stylus and
 * closed every managed control on a phone whose policy read cleanly end to end (KB-FIX-01).
 */
object PackageSuspension {
    /**
     * What the platform currently holds, for the packages a reconciliation may touch.
     *
     * Reads one package at a time and sorts the answer into [AppliedSuspensions], so the
     * caller acts on what the platform said rather than on what the last pass believes it
     * wrote: a suspension a child or an OEM service lifted behind the guard's back reads as
     * NOT_SUSPENDED here and is re-applied, and one that is already in force reads as
     * SUSPENDED and is left alone.
     */
    fun readApplied(
        packages: Collection<String>,
        isSuspended: (String) -> Boolean,
    ): AppliedSuspensions {
        val suspended = linkedSetOf<String>()
        val unreadable = linkedSetOf<String>()
        packages.forEach { packageName ->
            when (readState(packageName, isSuspended)) {
                true -> suspended += packageName
                false -> Unit
                null -> unreadable += packageName
            }
        }
        return AppliedSuspensions(suspended = suspended, unreadable = unreadable)
    }

    /**
     * The state of one package, as a value rather than a nullable Boolean.
     *
     * [readState] already separates "no such package" (an answer) from a refusal (no answer);
     * this is the same distinction with a name a caller cannot misread.
     */
    fun stateOf(
        packageName: String,
        isSuspended: (String) -> Boolean,
    ): SuspensionState =
        when (readState(packageName, isSuspended)) {
            true -> SuspensionState.SUSPENDED
            false -> SuspensionState.NOT_SUSPENDED
            null -> SuspensionState.UNREADABLE
        }

    fun read(
        packages: List<ApplicationInfo>,
        applicationId: String,
        isSuspended: (String) -> Boolean,
    ): SuspensionRead {
        val suspended = mutableListOf<String>()
        val readErrors = mutableListOf<String>()
        packages.forEach { info ->
            if (info.packageName == applicationId || !InstalledPackage.isInstalledForUser(info.flags)) {
                return@forEach
            }
            val state = readState(info.packageName, isSuspended)
            if (state == true) suspended += info.packageName
            if (state == null) readErrors += "suspended:${info.packageName}"
        }
        return SuspensionRead(suspended.sorted(), readErrors)
    }

    /**
     * True or false when the platform answered, null when the refusal is real. "No such
     * package" means nothing can be suspended and is an answer; anything else means the
     * caller could not read the platform and must stay closed.
     */
    fun readState(
        packageName: String,
        isSuspended: (String) -> Boolean,
    ): Boolean? =
        try {
            isSuspended(packageName)
        } catch (ignored: PackageManager.NameNotFoundException) {
            false
        } catch (ignored: Exception) {
            null
        }

    /**
     * The difference between what the policy wants suspended and what the platform holds.
     *
     * Three rules, and each one is a failure the plan exists to prevent:
     *
     *  - a package that is already suspended and still wanted is in neither set, so the
     *    platform is not asked to redo work it has done (idempotence);
     *  - anything the phone must never lose — the dialer, the in-call screen, the launcher,
     *    a keyboard, the emergency dialer — is in `protected` and can never appear in
     *    [SuspensionDelta.release], even when the policy drops it;
     *  - a desired package that the platform already holds is not released by a stale
     *    baseline, because the two sets are disjoint by construction.
     */
    fun plan(
        desired: Set<String>,
        current: Set<String>,
        protected: Set<String>,
    ): SuspensionDelta {
        val keep = protected + desired
        return SuspensionDelta(
            suspend = desired - current,
            release = current.filterTo(linkedSetOf()) { it !in keep },
        )
    }
}

/**
 * Which packages a "pause everything" or a bedtime window has to cover.
 *
 * The old inventory was "the packages the user installed", which is the wrong definition of
 * an app: the OEM's own Chrome, YouTube and Photos are `FLAG_SYSTEM`, so a phone whose parent
 * chose `PauseScope.ALL` or whose bedtime began went quiet for the apps the child had
 * downloaded and stayed wide open for the browser (R12-A1-04).
 *
 * The rule is now the launcher's own: a package is pausable when it can be opened from the
 * home screen — either because it is not a system package, or because it publishes a launcher
 * (or TV launcher) intent. That keeps services, providers, keyboards and the settings
 * deep-link out of the set while covering every app a person can actually tap.
 */
object PausablePackages {
    /**
     * The intents that put an icon in front of a person.
     *
     * A function rather than a stored list: an `Intent` is mutable, and handing the same
     * instance to a resolver twice invites a caller to add a category to what everyone else is
     * about to ask.
     */
    fun launcherIntents(): List<Intent> =
        listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
        )

    /**
     * The packages the home screen can start.
     *
     * @param query asks the platform for the activities answering one launcher intent.
     */
    fun launchable(query: (Intent) -> List<String>): Set<String> =
        launcherIntents()
            .flatMap { intent -> runCatching { query(intent) }.getOrDefault(emptyList()) }
            .filter(String::isNotBlank)
            .toSet()

    /**
     * The package that is actually the home screen, or null when the platform will not say.
     *
     * `resolveActivity(HOME)` answers with the launcher a person lands on. It can also answer
     * with a placeholder: some images install `FallbackHome` (inside Settings) and resolve
     * HOME to it before the real launcher is ready. Exempting that would exempt Settings,
     * which is the most useful app to block, so it is discarded here rather than trusted.
     *
     * @param resolved the package name the platform resolved, or null.
     * @param excluded packages that are never a launcher answer, e.g. `com.android.settings`.
     */
    fun homePackage(
        resolved: String?,
        excluded: Set<String> = emptySet(),
    ): String? = resolved?.takeIf { it.isNotBlank() && it !in excluded }

    /**
     * The pausable set, from the installed inventory and the launcher's answer.
     *
     * @param installed every application the platform reports for this user.
     */
    fun from(
        installed: List<ApplicationInfo>,
        launchable: Set<String>,
        applicationId: String,
    ): Set<String> =
        installed
            .filter { info ->
                info.packageName != applicationId &&
                    InstalledPackage.isInstalledForUser(info.flags) &&
                    (isUserFacing(info) || info.packageName in launchable)
            }.map { info -> info.packageName }
            .toSet()

    /**
     * The pausable set with the emergency floor held out, for a caller that resolves it.
     *
     * `PauseScope.ALL` is a parent saying "everything", and the one thing it can never mean
     * is the phone call. The accessibility path already consults the floor, but the Device
     * Owner suspension path built its candidate set from this inventory alone and then
     * filtered only the launcher/dialer/IME exemptions it had resolved: on an image whose
     * dialer resolution came back thin, a preload named in the floor (a Samsung Phone app,
     * the in-call UI, the messaging app behind 988) was an ordinary launcher app and went
     * into the suspend request. The floor is a fixed superset, so subtracting it here is the
     * same answer on every image.
     */
    fun pausableTargets(
        installed: List<ApplicationInfo>,
        launchable: Set<String>,
        applicationId: String,
        emergencyPackages: Set<String>,
    ): Set<String> =
        from(installed, launchable, applicationId) -
            EmergencySafetyFloor.unblockablePackages(emergencyPackages)

    /** False only for a system package with no icon: a service, a provider, a keyboard. */
    private fun isUserFacing(info: ApplicationInfo): Boolean = (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0
}
