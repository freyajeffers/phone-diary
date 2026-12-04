package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAppPolicyTest {
    @Test
    fun `configured system app targets exclude the controller and blank values`() {
        assertEquals(
            setOf("com.android.camera", "com.android.contacts"),
            SystemAppPolicy.enableTargets(
                configured = setOf("com.android.camera", "", "com.jeffers.phonediary", "com.android.contacts"),
                applicationId = "com.jeffers.phonediary",
            ),
        )
    }
}
