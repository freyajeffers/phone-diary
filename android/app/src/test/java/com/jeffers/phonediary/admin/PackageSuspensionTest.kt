package com.jeffers.phonediary.admin

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PackageSuspensionTest {
    /**
     * Stands in for a phone's PackageManager. It answers from a fixed inventory and throws
     * exactly what the platform throws: `NameNotFoundException` for a package that is not
     * installed for this user, `SecurityException` when the read itself is refused.
     */
    private class FakePackageManager(
        private val packages: List<ApplicationInfo>,
        private val suspended: Set<String> = emptySet(),
        private val failures: Map<String, Exception> = emptyMap(),
    ) {
        fun getInstalledApplications(): List<ApplicationInfo> = packages

        fun isPackageSuspended(packageName: String): Boolean =
            failures[packageName]?.let { failure -> throw failure } ?: (packageName in suspended)
    }

    private fun application(
        packageName: String,
        installedForUser: Boolean = true,
    ): ApplicationInfo =
        ApplicationInfo().apply {
            this.packageName = packageName
            flags = if (installedForUser) ApplicationInfo.FLAG_INSTALLED else 0
        }

    private fun readFrom(fake: FakePackageManager): SuspensionRead =
        PackageSuspension.read(
            packages = fake.getInstalledApplications(),
            applicationId = APPLICATION_ID,
            isSuspended = fake::isPackageSuspended,
        )

    @Test
    fun `a stripped package that cannot be suspended is not a read error`() {
        val fake =
            FakePackageManager(
                packages =
                    listOf(
                        application("com.example.stripped", installedForUser = false),
                        application("com.example.kept"),
                    ),
                failures = mapOf("com.example.stripped" to PackageManager.NameNotFoundException()),
            )

        val read = readFrom(fake)

        assertEquals(emptyList<String>(), read.readErrors)
        assertEquals(emptyList<String>(), read.suspended)
    }

    @Test
    fun `a package the platform no longer knows is not suspended rather than unreadable`() {
        val fake =
            FakePackageManager(
                packages = listOf(application("com.example.removed")),
                failures = mapOf("com.example.removed" to PackageManager.NameNotFoundException()),
            )

        val read = readFrom(fake)

        assertEquals(emptyList<String>(), read.readErrors)
        assertEquals(emptyList<String>(), read.suspended)
    }

    @Test
    fun `a genuine security failure on an installed package is still recorded`() {
        val fake =
            FakePackageManager(
                packages = listOf(application("com.example.blocked")),
                failures = mapOf("com.example.blocked" to SecurityException("refused")),
            )

        val read = readFrom(fake)

        assertEquals(listOf("suspended:com.example.blocked"), read.readErrors)
        assertEquals(emptyList<String>(), read.suspended)
    }

    @Test
    fun `a suspended installed package still appears in the suspended baseline`() {
        val fake =
            FakePackageManager(
                packages = listOf(application("com.example.game"), application("com.example.keeper")),
                suspended = setOf("com.example.game"),
            )

        val read = readFrom(fake)

        assertEquals(listOf("com.example.game"), read.suspended)
        assertEquals(emptyList<String>(), read.readErrors)
    }

    @Test
    fun `phone diary is never reported as suspended even when the platform says it is`() {
        val fake =
            FakePackageManager(
                packages = listOf(application(APPLICATION_ID)),
                suspended = setOf(APPLICATION_ID),
            )

        assertEquals(emptyList<String>(), readFrom(fake).suspended)
    }

    @Test
    fun `install state separates an absent package from an unreadable one`() {
        assertEquals(
            PackageInstallState.NOT_INSTALLED,
            InstalledPackage.state { throw PackageManager.NameNotFoundException() },
        )
        assertEquals(
            PackageInstallState.UNREADABLE,
            InstalledPackage.state { throw SecurityException("refused") },
        )
        assertEquals(
            PackageInstallState.INSTALLED,
            InstalledPackage.state { application("com.example.kept") },
        )
        assertEquals(
            PackageInstallState.NOT_INSTALLED,
            InstalledPackage.state { application("com.example.stripped", installedForUser = false) },
        )
    }

    @Test
    fun `a suspension read answers true, false and null without throwing`() {
        assertNull(PackageSuspension.readState("com.example.blocked") { throw SecurityException() })
        assertEquals(false, PackageSuspension.readState("com.example.gone") { throw PackageManager.NameNotFoundException() })
        assertEquals(true, PackageSuspension.readState("com.example.game") { true })
    }

    @Test
    fun `a package that is already suspended and still wanted is not touched again`() {
        val delta =
            PackageSuspension.plan(
                desired = setOf("com.example.game", "com.example.video"),
                current = setOf("com.example.game"),
                protected = emptySet(),
            )

        assertEquals(setOf("com.example.video"), delta.suspend)
        assertEquals(emptySet<String>(), delta.release)
    }

    @Test
    fun `a suspension set that already matches the policy is an empty plan`() {
        val delta =
            PackageSuspension.plan(
                desired = setOf("com.example.game"),
                current = setOf("com.example.game"),
                protected = emptySet(),
            )

        assertTrue(delta.isEmpty)
    }

    @Test
    fun `a package the phone must never lose is never released`() {
        val delta =
            PackageSuspension.plan(
                desired = emptySet(),
                current = setOf("com.android.dialer", "com.example.game"),
                protected = setOf("com.android.dialer"),
            )

        assertEquals(setOf("com.example.game"), delta.release)
    }

    @Test
    fun `an unlock is planned as a release and a lock as a suspension, never both`() {
        val delta =
            PackageSuspension.plan(
                desired = setOf("com.example.game"),
                current = setOf("com.example.draw", "com.android.dialer"),
                protected = setOf("com.android.dialer"),
            )

        // Disjoint by construction: a package in both would be suspended and released in the
        // same pass, and the order the platform saw them in would decide the outcome.
        assertEquals(emptySet<String>(), delta.suspend intersect delta.release)
        assertEquals(setOf("com.example.game"), delta.suspend)
        assertEquals(setOf("com.example.draw"), delta.release)
    }

    @Test
    fun `an OEM launcher preload is pausable and a background service is not`() {
        val installed =
            listOf(
                application("com.android.chrome", system = true),
                application("com.samsung.android.service", system = true),
                application("com.example.game"),
                application(APPLICATION_ID),
                application("com.example.stripped", installedForUser = false),
            )

        val pausable =
            PausablePackages.from(
                installed = installed,
                launchable = setOf("com.android.chrome"),
                applicationId = APPLICATION_ID,
            )

        assertTrue("a browser that shipped with the firmware is still an app", "com.android.chrome" in pausable)
        assertTrue("a downloaded app stays pausable", "com.example.game" in pausable)
        assertTrue("a system service with no icon is not an app", "com.samsung.android.service" !in pausable)
        assertTrue("the phone does not pause itself", APPLICATION_ID !in pausable)
        assertTrue("an uninstalled preload is not an app", "com.example.stripped" !in pausable)
    }

    @Test
    fun `the launcher inventory covers both the phone and the television home screen`() {
        val asked = mutableListOf<Intent>()

        val launchable =
            PausablePackages.launchable { intent ->
                asked += intent
                when (asked.size) {
                    1 -> listOf("com.example.phone", "")
                    else -> listOf("com.example.tv")
                }
            }

        assertEquals(setOf("com.example.phone", "com.example.tv"), launchable)
        assertEquals("a phone home screen and a television one", 2, asked.size)
        assertTrue("the two asks are different intents", asked[0] !== asked[1])
    }

    @Test
    fun `a launcher query the platform refuses yields no packages rather than throwing`() {
        assertEquals(
            emptySet<String>(),
            PausablePackages.launchable { throw SecurityException("query refused") },
        )
    }

    /**
     * The diff is against the platform's answer, not against the last pass's memory.
     *
     * A suspension the platform lost (an app update, a child with developer options, an OEM
     * service clearing it) is absent from any local bookkeeping, so a plan computed from
     * "what I wrote last time" would leave the app open for ever. Reading first and diffing
     * second makes that case the same as a first run.
     */
    @Test
    fun `a suspension the platform lost is planned again, and one it holds is not`() {
        val desired = setOf("com.example.game", "com.example.video")
        val platform = mapOf("com.example.game" to true, "com.example.video" to false)

        val applied =
            PackageSuspension.readApplied(packages = desired) { packageName ->
                platform.getValue(packageName)
            }
        val delta = PackageSuspension.plan(desired, applied.suspended, protected = emptySet())

        assertEquals(setOf("com.example.game"), applied.suspended)
        assertEquals(setOf("com.example.video"), delta.suspend)
        assertEquals(emptySet<String>(), delta.release)
    }

    @Test
    fun `a second pass over an already-correct platform plans nothing`() {
        val desired = setOf("com.example.game")
        val applied = PackageSuspension.readApplied(packages = desired) { true }

        val delta = PackageSuspension.plan(desired, applied.suspended, protected = emptySet())

        assertTrue("the platform was already correct", delta.isEmpty)
    }

    @Test
    fun `an unreadable package is neither suspended again nor released`() {
        val applied =
            PackageSuspension.readApplied(packages = listOf("com.example.unreadable", "com.example.gone")) {
                throw SecurityException("refused")
            }
        val delta =
            PackageSuspension.plan(
                desired = setOf("com.example.gone"),
                // The platform would not say whether either is suspended; the caller carries
                // the last known set forward, and the unreadable ones are protected on top.
                current = setOf("com.example.unreadable"),
                protected = applied.unreadable,
            )

        assertEquals(setOf("com.example.unreadable", "com.example.gone"), applied.unreadable)
        assertFalse("a package that could not be read must not be released", "com.example.unreadable" in delta.release)
        assertFalse("nor suspended again on a state that could not be read", "com.example.unreadable" in delta.suspend)
    }

    @Test
    fun `a package the platform no longer knows is readable, not protected`() {
        val applied =
            PackageSuspension.readApplied(packages = listOf("com.example.removed")) {
                throw PackageManager.NameNotFoundException()
            }

        assertEquals(emptySet<String>(), applied.unreadable)
        assertEquals(emptySet<String>(), applied.suspended)
    }

    @Test
    fun `one package's state is answered as a named value, never as a nullable boolean`() {
        assertEquals(SuspensionState.SUSPENDED, PackageSuspension.stateOf("com.example.game") { true })
        assertEquals(SuspensionState.NOT_SUSPENDED, PackageSuspension.stateOf("com.example.game") { false })
        assertEquals(
            SuspensionState.UNREADABLE,
            PackageSuspension.stateOf("com.example.game") { throw SecurityException("refused") },
        )
        assertEquals(
            SuspensionState.NOT_SUSPENDED,
            PackageSuspension.stateOf("com.example.gone") { throw PackageManager.NameNotFoundException() },
        )
    }

    /**
     * A parent's "everything" never includes the way out of the house.
     *
     * The launcher inventory is what makes an OEM preload an app; the emergency floor is
     * what keeps one of those preloads from being suspended when the OEM's dialer happens to
     * also be launchable and the device's dialer resolution came back thin (R10-ADV8-01).
     */
    @Test
    fun `a pause-everything inventory keeps the emergency floor out`() {
        val installed =
            listOf(
                application("com.example.browser", system = true),
                application("com.samsung.android.dialer", system = true),
                application("com.google.android.apps.messaging", system = true),
                application("com.example.game"),
            )
        val launchable =
            setOf(
                "com.example.browser",
                "com.samsung.android.dialer",
                "com.google.android.apps.messaging",
                "com.example.game",
            )

        val targets =
            PausablePackages.pausableTargets(
                installed = installed,
                launchable = launchable,
                applicationId = APPLICATION_ID,
                emergencyPackages = emptySet(),
            )

        assertEquals(setOf("com.example.browser", "com.example.game"), targets)
        assertFalse("the dialer is the phone call", "com.samsung.android.dialer" in targets)
        assertFalse("messaging carries 988 and text-to-911", "com.google.android.apps.messaging" in targets)
    }

    @Test
    fun `a device-resolved dialer is held out as well as the fixed floor`() {
        val targets =
            PausablePackages.pausableTargets(
                installed = listOf(application("com.example.oem.dialer", system = true), application("com.example.game")),
                launchable = setOf("com.example.oem.dialer", "com.example.game"),
                applicationId = APPLICATION_ID,
                emergencyPackages = setOf("com.example.oem.dialer"),
            )

        assertEquals(setOf("com.example.game"), targets)
    }

    @Test
    fun `a launcher answer that is Settings or blank is not the home screen`() {
        assertEquals(null, PausablePackages.homePackage(null))
        assertEquals(null, PausablePackages.homePackage(""))
        assertEquals(
            null,
            PausablePackages.homePackage("com.android.settings", excluded = setOf("com.android.settings")),
        )
        assertEquals(
            "com.example.launcher",
            PausablePackages.homePackage("com.example.launcher", excluded = setOf("com.android.settings")),
        )
    }

    private fun application(
        packageName: String,
        installedForUser: Boolean = true,
        system: Boolean = false,
    ): ApplicationInfo =
        ApplicationInfo().apply {
            this.packageName = packageName
            flags =
                (if (installedForUser) ApplicationInfo.FLAG_INSTALLED else 0) or
                (if (system) ApplicationInfo.FLAG_SYSTEM else 0)
        }

    private companion object {
        const val APPLICATION_ID = "com.jeffers.phonediary"
    }
}
