package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Which package is the home screen, decided the same way for the guard and for the Device
 * Owner suspension path.
 *
 * The two surfaces used to disagree. The guard discarded a `FallbackHome` answer (Settings
 * pretending to be HOME before the launcher is ready) and fell back to a query; the Device
 * Owner path trusted `resolveActivity` outright. So on an image where HOME resolves to
 * Settings, the suspension path exempted Settings and could suspend the real launcher during
 * a pause; on an image where the resolver returns nothing, it had no launcher exemption at
 * all. One definition, tested here, is the fix.
 */
class LauncherPackagesTest {
    @Test
    fun `a resolved launcher is the answer`() {
        assertEquals(
            "com.example.launcher",
            LauncherPackages.resolve("com.example.launcher") { emptyList() },
        )
    }

    @Test
    fun `settings is never the home screen, even when the platform says it is`() {
        // FallbackHome lives in Settings on some images; exempting it would exempt the most
        // useful app to block.
        assertNull(LauncherPackages.resolve("com.android.settings") { emptyList() })
        assertEquals(
            "com.example.launcher",
            LauncherPackages.resolve("com.android.settings") { listOf("com.example.launcher") },
        )
    }

    @Test
    fun `an empty resolver falls back to the first acceptable home activity`() {
        assertEquals(
            "com.example.launcher",
            LauncherPackages.resolve(null) { listOf("", "com.android.settings", "com.example.launcher") },
        )
    }

    @Test
    fun `a blank answer is not a package`() {
        assertNull(LauncherPackages.resolve("") { emptyList() })
        assertNull(LauncherPackages.resolve("   ") { emptyList() })
        assertNull(LauncherPackages.resolve(null) { listOf("", "  ") })
    }

    @Test
    fun `a platform that refuses the query yields no launcher rather than throwing`() {
        assertNull(
            LauncherPackages.resolve(null) { throw SecurityException("query refused") },
        )
    }

    @Test
    fun `no answer at all is null, which callers read as no launcher known`() {
        assertNull(LauncherPackages.resolve(null) { emptyList() })
    }
}
