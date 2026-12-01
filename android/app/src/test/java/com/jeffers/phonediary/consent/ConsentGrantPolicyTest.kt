package com.jeffers.phonediary.consent

import org.junit.Assert.assertEquals
import org.junit.Test

class ConsentGrantPolicyTest {
    @Test
    fun `only runtime permissions are eligible for device owner grants`() {
        assertEquals(
            listOf("android.permission.ACCESS_COARSE_LOCATION"),
            ConsentGrantPolicy.runtimePermissionsToGrant(setOf("location")),
        )
        assertEquals(emptyList<String>(), ConsentGrantPolicy.runtimePermissionsToGrant(setOf("usage", "screen")))
    }

    @Test
    fun `special access is reported unsupported rather than silently granted`() {
        assertEquals(
            ConsentGrantPolicy.GrantResult.UnsupportedSpecialAccess,
            ConsentGrantPolicy.grantResultFor("usage"),
        )
        assertEquals(
            ConsentGrantPolicy.GrantResult.UnsupportedSpecialAccess,
            ConsentGrantPolicy.grantResultFor("notification_text"),
        )
    }
}
