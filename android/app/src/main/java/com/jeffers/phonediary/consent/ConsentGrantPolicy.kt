package com.jeffers.phonediary.consent

/**
 * Describes what a fully managed device may grant without opening a settings screen.
 *
 * Android's DevicePolicyManager can grant runtime permissions to a device-owner app, but it
 * cannot silently grant Usage Access, Accessibility, or Notification Listener access. Keeping
 * that distinction in a pure policy object prevents an onboarding caller from turning a special
 * access category into an unsafe automatic grant.
 */
object ConsentGrantPolicy {
    enum class GrantResult {
        RuntimePermission,
        UnsupportedSpecialAccess,
    }

    /** Returns only runtime permissions; special-access categories contribute nothing. */
    fun runtimePermissionsToGrant(categories: Set<String>): List<String> =
        categories
            .flatMap { category -> ConsentPermissionPlan.forCategory(category).requiredRuntimePermissions }
            .distinct()

    fun grantResultFor(category: String): GrantResult {
        val permission = ConsentPermissionPlan.forCategory(category)
        return if (permission.runtimePermissions.isNotEmpty()) {
            GrantResult.RuntimePermission
        } else {
            GrantResult.UnsupportedSpecialAccess
        }
    }
}
