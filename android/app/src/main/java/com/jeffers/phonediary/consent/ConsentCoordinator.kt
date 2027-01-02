package com.jeffers.phonediary.consent

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.PhoneDiaryAdmin
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.notifications.ConsentStore
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Local copy of the child-facing app-consent decision. */
class ConsentPreferences(
    context: Context,
) {
    private val prefs =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun globalConsentAccepted(): Boolean = prefs.getBoolean(KEY_GLOBAL, false)

    fun globalDisclosureVersion(): Int = prefs.getInt(KEY_GLOBAL_VERSION, if (globalConsentAccepted()) 1 else 0)

    fun hasCurrentGlobalDisclosure(): Boolean =
        globalConsentAccepted() && globalDisclosureVersion() >= ConsentCoordinator.DISCLOSURE_VERSION

    fun setGlobalConsentAccepted(
        accepted: Boolean,
        disclosureVersion: Int = ConsentCoordinator.DISCLOSURE_VERSION,
    ) {
        prefs
            .edit()
            .putBoolean(KEY_GLOBAL, accepted)
            .apply {
                if (accepted) {
                    putInt(KEY_GLOBAL_VERSION, disclosureVersion)
                }
            }.apply()
    }

    /**
     * Collection categories remain visible but disabled until the child explicitly enables each
     * one. Accepting the global disclosure never acts as category consent.
     */
    fun categoryOptedIn(category: String): Boolean =
        prefs.getBoolean(
            categoryKey(category),
            ConsentDefaults.CATEGORY_OPTED_IN_BY_DEFAULT,
        )

    /** SMS envelope/thread metadata is a separate, default-off local consent decision. */
    fun smsMetadataOptedIn(): Boolean = categoryOptedIn(CATEGORY_SMS_METADATA)

    /** SMS message-body content is a separate, default-off local consent decision. */
    fun smsTextOptedIn(): Boolean = categoryOptedIn(CATEGORY_SMS_TEXT)

    fun setCategoryOptedIn(
        category: String,
        optedIn: Boolean = true,
        source: String = "settings",
        disclosureVersion: Int = ConsentCoordinator.DISCLOSURE_VERSION,
    ) {
        prefs
            .edit()
            .putBoolean(categoryKey(category), optedIn)
            .putString(sourceKey(category), source)
            .apply {
                if (optedIn) {
                    putInt(disclosureVersionKey(category), disclosureVersion)
                }
            }.apply()
    }

    fun setSmsMetadataOptedIn(
        optedIn: Boolean = true,
        source: String = "settings",
        disclosureVersion: Int = ConsentCoordinator.DISCLOSURE_VERSION,
    ) {
        setCategoryOptedIn(CATEGORY_SMS_METADATA, optedIn, source, disclosureVersion)
    }

    fun setSmsTextOptedIn(
        optedIn: Boolean = true,
        source: String = "settings",
        disclosureVersion: Int = ConsentCoordinator.DISCLOSURE_VERSION,
    ) {
        setCategoryOptedIn(CATEGORY_SMS_TEXT, optedIn, source, disclosureVersion)
    }

    fun categoryDisclosureVersion(category: String): Int =
        prefs.getInt(disclosureVersionKey(category), if (categoryOptedIn(category)) 1 else 0)

    /**
     * Low-resolution WebP screenshots require both `screen_text` opt-in and acknowledgment of the
     * v2 disclosure (which explains screenshot capture). Existing v1 installations continue
     * capturing text/schematics without silently enabling screenshots on upgrade.
     */
    fun screenshotsConsented(): Boolean =
        categoryOptedIn("screen_text") &&
            (
                categoryDisclosureVersion("screen_text") >= ConsentCoordinator.SCREENSHOT_DISCLOSURE_VERSION ||
                    globalDisclosureVersion() >= ConsentCoordinator.SCREENSHOT_DISCLOSURE_VERSION
            )

    /**
     * Withdraws a category on this phone.
     *
     * The server's row may still say enabled — a one-way consent record cannot be un-set from
     * here — but the collection stops on the next event, because every Class D collector asks
     * [com.jeffers.phonediary.data.CollectionGate] and this is what that gate reads. The
     * withdrawal is also written into the child's own receipt: a change to what is collected
     * about her is hers to see (R10-ADV8-02).
     */
    fun revoke(
        category: String,
        reason: String = "turned off on this phone",
    ) {
        setCategoryOptedIn(category, optedIn = false, source = "revoked on the phone")
        ConsentEscalation.refresh(
            contextForRevocation,
            PolicyStore(contextForRevocation).requiredCategories(),
            PolicyStore(contextForRevocation).requiredCategories().filterTo(mutableSetOf()) {
                categoryOptedIn(it)
            },
        )
        com.jeffers.phonediary.notifications
            .ConsentStore(contextForRevocation)
            .revoke(category)
        runCatching {
            com.jeffers.phonediary.data.CaptureLog
                .forContext(contextForRevocation)
                .record("CONSENT_REVOKED", "$category: $reason")
        }
        com.jeffers.phonediary.data.CollectionGate
            .revoke(category, reason)
    }

    fun sourceFor(category: String): String = prefs.getString(sourceKey(category), "onboarding") ?: "onboarding"

    private fun categoryKey(category: String) = "category_consent:$category"

    private fun sourceKey(category: String) = "category_source:$category"

    private fun disclosureVersionKey(category: String) = "category_disclosure_version:$category"

    private val contextForRevocation = context.applicationContext

    companion object {
        const val FILE = "consent"
        const val KEY_GLOBAL = "global_consent_accepted"
        const val KEY_GLOBAL_VERSION = "global_consent_version"
        const val CATEGORY_CALL_LOG = "call_log"
        const val CATEGORY_SMS_METADATA = "sms_metadata"
        const val CATEGORY_SMS_TEXT = "sms_text"

        /**
         * The filesystem-metadata category.
         *
         * Its name is the one the server's closed allowlist uses
         * (`policy_category_allowed()`), because the same string is the key a policy
         * requires, the row this phone opts into, and the `consent_category` its
         * `FILE_INVENTORY` events carry. Persistence is the shared preference file above
         * with the same `category_consent:<name>` key as every other category, so it
         * defaults to off exactly like them and is read by the same
         * [categoryOptedIn] every collector asks.
         */
        const val CATEGORY_FILE_SYSTEM = "file_system"
    }
}

data class ConsentSyncResult(
    val recorded: List<String>,
    val pendingPermission: List<String>,
    val skippedOptIn: List<String>,
    val blockedByGlobalConsent: Boolean = false,
)

/**
 * The only path that turns the child's app consent into server consent.
 *
 * A policy requirement alone is never enough. The category must be explicitly opted in,
 * the current Android capability report must be granted, and the server must not already
 * have an enabled row. This makes a stale local preference unable to re-enable collection
 * after an operating-system permission was revoked.
 */
object ConsentCoordinator {
    fun categoriesReadyForRecording(
        requiredCategories: Set<String>,
        optedInCategories: Set<String>,
        grantedCapabilities: Set<String>,
        currentConsents: Map<String, Boolean>,
    ): List<String> =
        requiredCategories
            .toList()
            .sorted()
            .filter { category ->
                val capability = ConsentPermissionPlan.forCategory(category).capability
                category in optedInCategories &&
                    capability in grantedCapabilities &&
                    currentConsents[category] != true
            }

    /** Reports actual native state, then records only categories that satisfy every gate. */
    fun syncRequiredCategories(
        context: Context,
        api: PhoneDiaryApi,
        policyStore: PolicyStore = PolicyStore(context),
    ): ConsentSyncResult {
        val preferences = ConsentPreferences(context)
        if (!preferences.globalConsentAccepted()) {
            return ConsentSyncResult(
                recorded = emptyList(),
                pendingPermission = emptyList(),
                skippedOptIn = emptyList(),
                blockedByGlobalConsent = true,
            )
        }

        val required = policyStore.requiredCategories()
        if (required.isEmpty()) return ConsentSyncResult(emptyList(), emptyList(), emptyList())

        val snapshot = CapabilityReporter.snapshot(context)
        // Through the reporter rather than this file's own RPC call: it sends the base
        // capabilities before any name a server may not know yet, so an older backend
        // still sees a fresh `location` row. The consent gate below reads that row, and a
        // report refused as a whole would have blocked enabling consent for a reason no
        // parent could see.
        CapabilityReporter.report(api, context)
        val current = api.currentConsents()
        val states =
            snapshot
                .mapNotNull { element ->
                    val item = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                    val capability = item["capability"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val state = item["state"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    capability to state
                }.toMap()
        val optedIn = required.filterTo(mutableSetOf()) { preferences.categoryOptedIn(it) }
        val granted = states.filterValues { it == "granted" }.keys
        val ready = categoriesReadyForRecording(required, optedIn, granted, current)
        val pending =
            required
                .filter { it in optedIn }
                .filter { category ->
                    val capability = ConsentPermissionPlan.forCategory(category).capability
                    capability !in granted
                }.sorted()
        val skipped = required.filter { it !in optedIn }.sorted()

        // R10-ADV8-02: the phone says out loud what it is collecting. Raised (or cleared) on
        // every sync so the shade matches the collectors, rather than describing a state that
        // changed three revisions ago.
        ConsentEscalation.refresh(context, required, optedIn)

        val recorded =
            ready.mapNotNull { category ->
                runCatching {
                    api.recordConsent(
                        category = category,
                        enabled = true,
                        disclosureVersion = DISCLOSURE_VERSION,
                        source = preferences.sourceFor(category),
                        nativeState = "granted",
                    )
                    applyLocalCollectionConsent(context, category)
                    category
                }.getOrNull()
            }
        return ConsentSyncResult(recorded, pending, skipped)
    }

    fun applyLocalCollectionConsent(
        context: Context,
        category: String,
    ) {
        when (category) {
            "notification_text" -> ConsentStore(context).enableNotificationText()
            "location_precise" -> ConsentStore(context).enableLocationPrecise()
        }
    }

    const val DISCLOSURE_VERSION = 2
    const val SCREENSHOT_DISCLOSURE_VERSION = 2
}

/** Device-owner automation is limited to Android runtime permissions. */
object ConsentGrantController {
    fun grantRuntimePermissionsIfOwner(
        context: Context,
        categories: Set<String>,
    ): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return emptyList()
        val manager =
            context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                ?: return emptyList()
        val admin = PhoneDiaryAdmin.component(context)
        return ConsentGrantPolicy
            .runtimePermissionsToGrant(
                categories
                    .filter { category ->
                        ConsentPreferences(context).categoryOptedIn(category) &&
                            CollectionGate.allows(category)
                    }.toSet(),
            ).filter { permission ->
                runCatching {
                    manager.setPermissionGrantState(
                        admin,
                        context.packageName,
                        permission,
                        android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                    )
                }.getOrDefault(false)
            }
    }
}
