package com.jeffers.phonediary.admin

import android.content.Context
import com.jeffers.phonediary.data.Enrollment

/**
 * The push unregistration an unenroll needs, installed by the app.
 *
 * The work lives in `:app` (it talks to the distributor and to WorkManager), and this module
 * is below it, so the function arrives through a seam exactly as [ZeroTouchHandoff] and
 * [PhoneDiaryAdmin]'s other bridges do. Uninstalled, the answer is false: an endpoint that
 * could not be marked for cleanup is an error the caller reports, not one it ignores.
 */
fun interface IdentityPushClear {
    /** Binds cleanup to [enrollment] and clears the local endpoint; false when it could not. */
    fun prepareIdentityClear(
        context: Context,
        enrollment: Enrollment,
    ): Boolean
}

/** The installed [IdentityPushClear]. */
object PushEndpointHandoff {
    @Volatile
    private var installed: IdentityPushClear? = null

    fun install(clear: IdentityPushClear) {
        installed = clear
    }

    fun prepareIdentityClear(
        context: Context,
        enrollment: Enrollment,
    ): Boolean = installed?.prepareIdentityClear(context, enrollment) ?: false
}
