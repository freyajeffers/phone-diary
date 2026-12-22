package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-A1-07: one answer to "may this app be blocked", for the guard and for the screen.
 *
 * Two callers decide it. The accessibility service decides whether to draw a block at all,
 * and the block screen re-checks the same question every twenty seconds so it can leave when
 * a parent lifts the block. Only the first had the exemptions, so a policy that paused
 * everything while a call was connected left the block screen sitting over the in-call UI:
 * the guard had exempted the dialer and the screen had told itself the dialer was blockable.
 *
 * A source contract for the callers, and a plain unit test for the rule itself
 * ([LauncherPackagesTest]) because the launcher answer is a pure function over what the
 * platform returned; what is checked here is that both callers go through the one definition
 * and that neither passes an empty set.
 */
class BlockScreenExemptionContractTest {
    private val blockActivity =
        codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))

    private val guardService =
        codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))

    private val exemptions =
        codeOnly(mainSource("java/com/jeffers/phonediary/guard/GuardExemptions.kt"))

    private val launcher =
        codeOnly(mainSource("java/com/jeffers/phonediary/guard/LauncherPackages.kt"))

    @Test
    fun `the block screen resolves the exemptions instead of passing empty sets`() {
        assertTrue(
            "BlockActivity must ask GuardExemptions",
            blockActivity.contains("GuardExemptions.resolve("),
        )
        assertFalse(
            "no exemption argument may be an empty set: that is the defect this card fixes",
            blockActivity.contains("emptySet()"),
        )
    }

    @Test
    fun `the guard uses the same definition it used to keep to itself`() {
        assertTrue(
            "the accessibility service must ask GuardExemptions",
            guardService.contains("GuardExemptions.resolve("),
        )
        assertFalse(
            "the service may not carry its own launcher or keyboard walk",
            guardService.contains("enabledInputMethodList"),
        )
        assertFalse(
            "the system UI package name lives in one place now",
            guardService.contains("com.android.systemui"),
        )
    }

    @Test
    fun `settings is never exempt, on any image`() {
        // Some images install FallbackHome as a HOME activity, and exempting Settings would
        // make the most useful app to block permanently unblockable. The rule lives in one
        // place now, and the guard asks it instead of repeating it.
        assertTrue(launcher.contains("\"com.android.settings\""))
        assertTrue(launcher.contains("it != SETTINGS"))
        assertTrue(
            "the guard must use the shared launcher rule",
            exemptions.contains("LauncherPackages.resolve("),
        )
        assertTrue(
            "the Device Owner suspension path must use the same rule",
            mainSource("java/com/jeffers/phonediary/admin/DeviceOwnerGovernance.kt")
                .contains("LauncherPackages.resolve("),
        )
    }

    @Test
    fun `both callers pass the dialers as well as the packages`() {
        assertTrue(exemptions.contains("dialers = DialerPackages.resolve("))
        assertTrue(blockActivity.contains("exemptions.dialers"))
        assertTrue(guardService.contains("dialerPackages"))
    }

    @Test
    fun `the debounce is per package, not one scalar for the phone`() {
        assertTrue(guardService.contains("BlockDebounce()"))
        assertFalse(
            "a single last-block timestamp is the bypass R12-A1-07 names",
            guardService.contains("lastBlockAtMillis"),
        )
        assertTrue(guardService.contains("blockDebounce.admit(pkg"))
    }
}
