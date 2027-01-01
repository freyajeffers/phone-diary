package com.jeffers.phonediary.data

/**
 * Pure Kotlin DNS domain evaluation engine.
 *
 * Precedence order (deterministic, offline-first):
 *   1. Filter disabled -> [Decision.Allow]
 *   2. Captive portal probes & local/arpa zones -> [Decision.Allow]
 *   3. Policy `allow_domains` (exact or subdomain) -> [Decision.Allow]
 *   4. Parent-approved website unblock allowances -> [Decision.Allow]
 *   5. Policy `block_domains` (exact or subdomain) -> [Decision.Block] (`custom_blocklist`)
 *   6. Enabled bundled `categories` (exact or subdomain) -> [Decision.Block] (`category:<name>`)
 *   7. Default -> [Decision.Allow]
 */
object DomainFilterEngine {
    sealed interface Decision {
        data object Allow : Decision

        data class Block(
            val domain: String,
            val reason: String,
            val category: String? = null,
        ) : Decision
    }

    /**
     * Standard captive-portal connectivity checks and local network zones that must never be
     * blocked so Wi-Fi sign-in portals and LAN discovery keep working.
     */
    private val CAPTIVE_PORTAL_HOSTS: Set<String> =
        setOf(
            "connectivitycheck.gstatic.com",
            "clients3.google.com",
            "connectivitycheck.android.com",
            "captive.apple.com",
            "detectportal.firefox.com",
            "www.msftconnecttest.com",
            "msftconnecttest.com",
        )

    private val LOCAL_SUFFIXES: Set<String> =
        setOf(
            "local",
            "localhost",
            "arpa",
            "internal",
            "lan",
            "home.arpa",
        )

    fun evaluate(
        queryDomain: String,
        policy: WebFilterPolicy,
        approvedDomains: Set<String> = emptySet(),
    ): Decision {
        if (!policy.enabled) return Decision.Allow
        val domain = WebFilterPolicy.normalizeDomain(queryDomain)
        if (domain.isEmpty()) return Decision.Allow

        if (isCaptivePortalOrLocal(domain)) return Decision.Allow
        if (matchesAny(domain, policy.allowDomains)) return Decision.Allow
        if (matchesAny(domain, approvedDomains)) return Decision.Allow

        if (matchesAny(domain, policy.blockDomains)) {
            return Decision.Block(domain = domain, reason = "custom_blocklist", category = null)
        }

        for (category in policy.categories.sorted()) {
            val categoryDomains = BundledCategoryDomains.domainsFor(category)
            if (matchesAny(domain, categoryDomains)) {
                return Decision.Block(
                    domain = domain,
                    reason = "category:$category",
                    category = category,
                )
            }
        }
        return Decision.Allow
    }

    fun matchesDomain(
        queryDomain: String,
        ruleDomain: String,
    ): Boolean {
        val query = WebFilterPolicy.normalizeDomain(queryDomain)
        val rule = WebFilterPolicy.normalizeDomain(ruleDomain)
        if (query.isEmpty() || rule.isEmpty()) return false
        return query == rule || query.endsWith(".$rule")
    }

    private fun matchesAny(
        domain: String,
        rules: Set<String>,
    ): Boolean = rules.any { rule -> matchesDomain(domain, rule) }

    private fun isCaptivePortalOrLocal(domain: String): Boolean =
        domain in CAPTIVE_PORTAL_HOSTS ||
            LOCAL_SUFFIXES.any { suffix -> domain == suffix || domain.endsWith(".$suffix") }
}
