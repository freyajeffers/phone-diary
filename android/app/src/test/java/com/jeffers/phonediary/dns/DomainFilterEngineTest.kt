package com.jeffers.phonediary.dns

import com.jeffers.phonediary.data.DomainFilterEngine
import com.jeffers.phonediary.data.WebFilterPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainFilterEngineTest {
    @Test
    fun `disabled policy allows everything`() {
        val policy =
            WebFilterPolicy(
                enabled = false,
                categories = setOf("adult", "gambling"),
                blockDomains = setOf("blocked.example"),
            )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("blocked.example", policy),
        )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("bet365.com", policy),
        )
    }

    @Test
    fun `allow_domains overrides block_domains and bundled categories including subdomains`() {
        val policy =
            WebFilterPolicy(
                enabled = true,
                categories = setOf("social_media", "gambling"),
                allowDomains = setOf("reddit.com", "sub.blocked.example"),
                blockDomains = setOf("blocked.example"),
            )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("old.reddit.com", policy),
        )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("sub.blocked.example", policy),
        )
        val blocked = DomainFilterEngine.evaluate("other.blocked.example", policy)
        assertTrue(blocked is DomainFilterEngine.Decision.Block)
        assertEquals("custom_blocklist", (blocked as DomainFilterEngine.Decision.Block).reason)
    }

    @Test
    fun `bundled category lists block exact and subdomain matches offline`() {
        val policy =
            WebFilterPolicy(
                enabled = true,
                categories = setOf("gambling", "malware"),
            )
        val decision = DomainFilterEngine.evaluate("www.bet365.com", policy)
        assertTrue(decision is DomainFilterEngine.Decision.Block)
        val block = decision as DomainFilterEngine.Decision.Block
        assertEquals("category:gambling", block.reason)
        assertEquals("gambling", block.category)
    }

    @Test
    fun `parent-approved website unblock allowance overrides category and custom blocks`() {
        val policy =
            WebFilterPolicy(
                enabled = true,
                categories = setOf("streaming"),
                blockDomains = setOf("science.example.org"),
            )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate(
                queryDomain = "www.science.example.org",
                policy = policy,
                approvedDomains = setOf("science.example.org"),
            ),
        )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate(
                queryDomain = "m.youtube.com",
                policy = policy,
                approvedDomains = setOf("youtube.com"),
            ),
        )
    }

    @Test
    fun `captive portal checks and local domains are never blocked`() {
        val policy =
            WebFilterPolicy(
                enabled = true,
                blockDomains = setOf("gstatic.com", "home.arpa"),
            )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("connectivitycheck.gstatic.com", policy),
        )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("router.home.arpa", policy),
        )
        assertEquals(
            DomainFilterEngine.Decision.Allow,
            DomainFilterEngine.evaluate("printer.local", policy),
        )
    }

    @Test
    fun `WebFilterPolicy parses canonical rules block and validates domains`() {
        val json =
            """
            {
              "rules": {
                "web_filter": {
                  "enabled": true,
                  "categories": ["adult", "malware", "not_real"],
                  "allow_domains": ["Wikipedia.ORG.", "https://bad.url/path"],
                  "block_domains": ["bad.example", "192.168.1.1"]
                }
              }
            }
            """.trimIndent()
        val parsed = WebFilterPolicy.fromBody(json)
        assertTrue(parsed.enabled)
        assertEquals(setOf("adult", "malware"), parsed.categories)
        assertEquals(setOf("wikipedia.org"), parsed.allowDomains)
        assertEquals(setOf("bad.example"), parsed.blockDomains)
        assertFalse(WebFilterPolicy.isValidDomain("*.example.org"))
    }
}
