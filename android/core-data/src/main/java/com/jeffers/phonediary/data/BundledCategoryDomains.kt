package com.jeffers.phonediary.data

/**
 * Bundled on-device domain lists for offline-first category filtering.
 *
 * Stored locally in the APK so category blocking works without contacting any external
 * DNS filtering service or cloud classifier. Subdomain matching is performed by
 * [DomainFilterEngine], so listing `example.com` also matches `www.example.com`.
 */
object BundledCategoryDomains {
    private val BY_CATEGORY: Map<String, Set<String>> =
        mapOf(
            "adult" to
                setOf(
                    "pornhub.com",
                    "xvideos.com",
                    "xnxx.com",
                    "xhamster.com",
                    "redtube.com",
                    "youporn.com",
                    "onlyfans.com",
                    "chaturbate.com",
                    "adult.example.test",
                ),
            "gambling" to
                setOf(
                    "bet365.com",
                    "draftkings.com",
                    "fanduel.com",
                    "pokerstars.com",
                    "betmgm.com",
                    "williamhill.com",
                    "888casino.com",
                    "gambling.example.test",
                ),
            "malware" to
                setOf(
                    "malware.testing.google.test",
                    "testsafebrowsing.appspot.com",
                    "eicar.org",
                    "phishing.example.test",
                    "malware.example.test",
                ),
            "violence" to
                setOf(
                    "liveleak.com",
                    "kaotic.com",
                    "theync.com",
                    "violence.example.test",
                ),
            "drugs" to
                setOf(
                    "leafly.com",
                    "weedmaps.com",
                    "erowid.org",
                    "drugs.example.test",
                ),
            "social_media" to
                setOf(
                    "tiktok.com",
                    "instagram.com",
                    "snapchat.com",
                    "facebook.com",
                    "x.com",
                    "twitter.com",
                    "reddit.com",
                    "threads.net",
                    "pinterest.com",
                ),
            "gaming" to
                setOf(
                    "roblox.com",
                    "steampowered.com",
                    "store.steampowered.com",
                    "epicgames.com",
                    "twitch.tv",
                    "poki.com",
                    "crazygames.com",
                    "miniclip.com",
                ),
            "streaming" to
                setOf(
                    "youtube.com",
                    "youtu.be",
                    "netflix.com",
                    "hulu.com",
                    "disneyplus.com",
                    "primevideo.com",
                    "spotify.com",
                    "soundcloud.com",
                ),
        )

    fun domainsFor(category: String): Set<String> = BY_CATEGORY[category.trim().lowercase()].orEmpty()

    fun allCategories(): Set<String> = BY_CATEGORY.keys
}
