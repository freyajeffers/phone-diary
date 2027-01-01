package com.jeffers.phonediary.data

import android.content.Context

/**
 * Local store for parent-approved website unblock grants delivered by `website_unblock` commands.
 *
 * Stored on-device in private SharedPreferences so grants take effect immediately even before
 * the parent publishes a new signed policy revision, and survive offline periods and restarts.
 */
class DomainAllowanceStore(
    context: Context,
) {
    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun allow(domain: String) {
        val normalized = WebFilterPolicy.normalizeDomain(domain)
        if (!WebFilterPolicy.isValidDomain(normalized)) return
        val updated = approvedDomains().toMutableSet()
        updated.add(normalized)
        prefs.edit().putStringSet(KEY_APPROVED_DOMAINS, updated).apply()
    }

    fun approvedDomains(): Set<String> =
        prefs.getStringSet(KEY_APPROVED_DOMAINS, emptySet())
            ?.map(WebFilterPolicy::normalizeDomain)
            ?.filter(WebFilterPolicy::isValidDomain)
            ?.toSet()
            .orEmpty()

    fun clear() {
        prefs.edit().remove(KEY_APPROVED_DOMAINS).apply()
    }

    private companion object {
        private const val PREFS_NAME = "pd_domain_allowances"
        private const val KEY_APPROVED_DOMAINS = "approved_domains"
    }
}
