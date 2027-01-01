package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowDevicePolicyManager

/**
 * What [DeviceOwnerStatusReader.read] makes of a phone whose package inventory still holds
 * packages the user no longer has (KB-FIX-01).
 *
 * The reader talks to the real `ApplicationPackageManager` and `DevicePolicyManager` classes, so
 * the fake is a pair of Robolectric shadows rather than a hand-rolled `PackageManager` subclass:
 * the platform's own methods are what the reader calls, and [FakePhone] answers them. The shadow
 * inventory is served directly because `ShadowPackageManager.addPackage()` forces
 * `ApplicationInfo.FLAG_INSTALLED` on everything it holds, which is exactly the distinction these
 * tests exist to pin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    shadows = [
        DeviceOwnerStatusReaderTest.FakePackageManagerShadow::class,
        DeviceOwnerStatusReaderTest.FakeDevicePolicyManagerShadow::class,
    ],
)
class DeviceOwnerStatusReaderTest {
    private lateinit var context: Context
    private lateinit var manager: DevicePolicyManager
    private lateinit var admin: ComponentName

    @Before
    fun setUp() {
        FakePhone.reset()
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(DevicePolicyManager::class.java)
        admin = PhoneDiaryAdmin.component(context)
        shadowOf(manager).setDeviceOwner(admin)
        DeviceOwnerStateLedger.clear(context)
    }

    /**
     * A stripped preload is in the inventory (with its data kept) but not installed for the user.
     * Its suspension read would throw, and it must not even be asked: an absent package is not
     * an unreadable policy, so no `suspended:<package>` error may reach the screen.
     */
    @Test
    fun `an uninstalled package is never asked about and is not reported suspended`() {
        FakePhone.install("com.example.stripped", installedForUser = false)
        FakePhone.refuseSuspension("com.example.stripped", SecurityException("would be refused"))

        val status = DeviceOwnerStatusReader.read(context)

        assertEquals(emptyList<String>(), status.readErrors)
        assertEquals(emptyList<String>(), status.suspendedPackages)
        assertEquals(DeviceOwnerStatusReadState.CONFIRMED_OWNER, status.readState)
        assertFalse(
            "the platform is never asked to suspend-check a package the user does not have",
            "com.example.stripped" in FakePhone.suspensionAsks,
        )
    }

    /** The other shape of "absent": installed package gone between the inventory and the read. */
    @Test
    fun `a package the platform no longer knows is not a read error`() {
        FakePhone.install("com.example.removed")
        FakePhone.refuseSuspension(
            "com.example.removed",
            PackageManager.NameNotFoundException("com.example.removed"),
        )

        val status = DeviceOwnerStatusReader.read(context)

        assertEquals(emptyList<String>(), status.readErrors)
        assertEquals(emptyList<String>(), status.suspendedPackages)
    }

    /** Fail-closed is preserved: a refusal on a package that is really installed still closes controls. */
    @Test
    fun `a genuine security failure on an installed package is still recorded`() {
        FakePhone.install("com.example.refused")
        FakePhone.refuseSuspension("com.example.refused", SecurityException("refused"))

        val status = DeviceOwnerStatusReader.read(context)

        assertEquals(listOf("suspended:com.example.refused"), status.readErrors)
        assertEquals(DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL, status.readState)
        assertEquals(emptyList<String>(), status.suspendedPackages)
    }

    /** A real suspension on an installed package survives both the status read and the ledger. */
    @Test
    fun `a genuinely suspended installed package still appears in the suspended baseline`() {
        FakePhone.install("com.example.game")
        FakePhone.suspend("com.example.game")

        val status = DeviceOwnerStatusReader.read(context)

        assertEquals(listOf("com.example.game"), status.suspendedPackages)
        assertEquals(emptyList<String>(), status.readErrors)

        assertTrue(
            DeviceOwnerStateLedger.capturePackageBaselines(
                context = context,
                manager = manager,
                admin = admin,
                packageNames = setOf("com.example.game"),
            ),
        )
        val baseline = DeviceOwnerStateLedger.read(context).packageBaselines.single()
        assertEquals("com.example.game", baseline.packageName)
        assertTrue(baseline.suspended)
    }

    /**
     * The ledger is what offboarding replays from, so a package that is not installed must never
     * be written into it: there would be no suspension to restore and no read-back that matches.
     */
    @Test
    fun `an uninstalled package never enters the suspended baseline ledger`() {
        FakePhone.install("com.example.stripped", installedForUser = false)
        FakePhone.install("com.example.game")
        FakePhone.suspend("com.example.game")

        assertTrue(
            DeviceOwnerStateLedger.capturePackageBaselines(
                context = context,
                manager = manager,
                admin = admin,
                packageNames = setOf("com.example.game", "com.example.stripped"),
            ),
        )

        val baselines = DeviceOwnerStateLedger.read(context).packageBaselines
        assertEquals(listOf("com.example.game"), baselines.map { it.packageName })
        // And the restorer would skip it even if it were there, so offboarding can never
        // attempt to restore a suspension for a package the phone does not have.
        assertEquals(
            BaselineRestore.SKIP,
            baselineRestoreAction(InstalledPackage.state(context.packageManager, "com.example.stripped")),
        )
    }

    /**
     * The phone the fake platform describes: a package inventory, which packages the user has,
     * which are suspended, and which suspension reads are refused.
     */
    private object FakePhone {
        private val infos = linkedMapOf<String, ApplicationInfo>()
        private val suspended = mutableSetOf<String>()
        private val refusals = mutableMapOf<String, Exception>()
        val suspensionAsks = mutableListOf<String>()

        fun reset() {
            infos.clear()
            suspended.clear()
            refusals.clear()
            suspensionAsks.clear()
        }

        fun install(
            packageName: String,
            installedForUser: Boolean = true,
        ) {
            infos[packageName] =
                ApplicationInfo().apply {
                    this.packageName = packageName
                    flags = if (installedForUser) ApplicationInfo.FLAG_INSTALLED else 0
                }
        }

        fun suspend(packageName: String) {
            suspended += packageName
        }

        fun refuseSuspension(
            packageName: String,
            failure: Exception,
        ) {
            refusals[packageName] = failure
        }

        fun inventory(): List<ApplicationInfo> = infos.values.toList()

        /** What `getApplicationInfo` answers: the package, or "no such package" for a stripped one. */
        fun application(packageName: String): ApplicationInfo =
            infos[packageName]?.takeIf { InstalledPackage.isInstalledForUser(it.flags) }
                ?: throw PackageManager.NameNotFoundException(packageName)

        /** What `isPackageSuspended` answers, including the two ways it fails on a real phone. */
        fun suspension(packageName: String): Boolean {
            suspensionAsks += packageName
            refusals[packageName]?.let { throw it }
            application(packageName)
            return packageName in suspended
        }
    }

    /** Answers the package-manager calls [DeviceOwnerStatusReader] makes from [FakePhone]. */
    @Implements(className = "android.app.ApplicationPackageManager")
    class FakePackageManagerShadow : ShadowApplicationPackageManager() {
        @Implementation
        protected fun getInstalledApplications(flags: PackageManager.ApplicationInfoFlags): List<ApplicationInfo> = FakePhone.inventory()

        @Implementation
        protected fun getApplicationInfo(
            packageName: String,
            flags: PackageManager.ApplicationInfoFlags,
        ): ApplicationInfo = FakePhone.application(packageName)

        @Implementation
        protected override fun isPackageSuspended(packageName: String): Boolean = FakePhone.suspension(packageName)
    }

    /**
     * Robolectric's DevicePolicyManager shadow has no `getUserControlDisabledPackages`, and the
     * reader would record a `user_control` error for the null it returns. This test is about
     * suspension errors, so the method answers "none disabled" instead.
     */
    @Implements(DevicePolicyManager::class)
    class FakeDevicePolicyManagerShadow : ShadowDevicePolicyManager() {
        @Implementation
        protected fun getUserControlDisabledPackages(admin: ComponentName): List<String> = emptyList()
    }
}
