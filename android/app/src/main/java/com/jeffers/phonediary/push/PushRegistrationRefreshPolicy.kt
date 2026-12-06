package com.jeffers.phonediary.push

/**
 * Describes the work required by an explicit user-requested registration refresh.
 *
 * A distributor can delete a registration while the app's wrapped endpoint still
 * looks healthy. Refresh therefore always creates a new connector generation;
 * existing state is cleaned up only when it is not already pending cleanup.
 */
data class PushRegistrationRefreshPlan(
    val cleanupCurrent: Boolean,
    val connectorInstanceToUnregister: String?,
    val startNewRegistration: Boolean,
)

object PushRegistrationRefreshPolicy {
    fun plan(current: PushRegistration?): PushRegistrationRefreshPlan =
        PushRegistrationRefreshPlan(
            cleanupCurrent = current != null && !current.hasPendingUnregistration,
            connectorInstanceToUnregister = current?.connectorInstance,
            startNewRegistration = true,
        )
}
