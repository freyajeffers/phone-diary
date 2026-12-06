package com.jeffers.phonediary.admin

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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

    private companion object {
        const val APPLICATION_ID = "com.jeffers.phonediary"
    }
}
