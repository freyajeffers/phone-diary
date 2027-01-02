package com.jeffers.phonediary.data

import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.limits.GuardAccess
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Verifies the consolidated usage-access check shared by [UsageCollector],
 * [CellularUsageCollector], [GuardAccess], and [CapabilityReporter].
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UsageAccessCheckTest {
    private fun setUsageMode(
        context: Context,
        mode: Int,
    ) {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            mode,
        )
    }

    @Test
    fun `allowed mode returns true across shared and delegating checks`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        setUsageMode(context, AppOpsManager.MODE_ALLOWED)

        assertTrue(UsageCollector.hasAccess(context))
        assertTrue(UsageCollector(context).hasAccess())
        assertTrue(GuardAccess.usageAccessOn(context))
    }

    @Test
    fun `denied mode returns false across shared and delegating checks`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        setUsageMode(context, AppOpsManager.MODE_IGNORED)

        assertFalse(UsageCollector.hasAccess(context))
        assertFalse(UsageCollector(context).hasAccess())
        assertFalse(GuardAccess.usageAccessOn(context))

        setUsageMode(context, AppOpsManager.MODE_ERRORED)

        assertFalse(UsageCollector.hasAccess(context))
        assertFalse(UsageCollector(context).hasAccess())
        assertFalse(GuardAccess.usageAccessOn(context))
    }

    @Test
    fun `null AppOpsManager fails closed across shared and delegating checks`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val contextWithoutAppOps =
            object : ContextWrapper(base) {
                override fun getSystemService(name: String): Any? =
                    if (name == Context.APP_OPS_SERVICE) null else super.getSystemService(name)
            }

        assertFalse(UsageCollector.hasAccess(contextWithoutAppOps))
        assertFalse(UsageCollector(contextWithoutAppOps).hasAccess())
        assertFalse(GuardAccess.usageAccessOn(contextWithoutAppOps))
    }

    @Test
    fun `thrown exception from service lookup fails closed across shared and delegating checks`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val throwingServiceContext =
            object : ContextWrapper(base) {
                override fun getSystemService(name: String): Any? =
                    if (name == Context.APP_OPS_SERVICE) {
                        throw SecurityException("appops unavailable on OEM build")
                    } else {
                        super.getSystemService(name)
                    }
            }

        assertFalse(UsageCollector.hasAccess(throwingServiceContext))
        assertFalse(UsageCollector(throwingServiceContext).hasAccess())
        assertFalse(GuardAccess.usageAccessOn(throwingServiceContext))
    }

    @Test
    fun `thrown exception during app-op check fails closed across shared and delegating checks`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        setUsageMode(base, AppOpsManager.MODE_ALLOWED)
        val throwingPackageContext =
            object : ContextWrapper(base) {
                override fun getPackageName(): String = throw SecurityException("package lookup failed")
            }

        assertFalse(UsageCollector.hasAccess(throwingPackageContext))
        assertFalse(UsageCollector(throwingPackageContext).hasAccess())
        assertFalse(GuardAccess.usageAccessOn(throwingPackageContext))
    }
}
