package com.jeffers.phonediary

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The deep link, as the system sees it (T28).
 *
 * Everything that happens after a link arrives is unit-tested: `PairingCodeTest` pins the
 * parser and `PairingCode.diagnose` pins what the field says about a code it was given. What
 * cannot be is the other half — the manifest decides whether the app is offered the link at
 * all, and a filter written into the wrong element, or without DEFAULT (which makes a browser
 * resolve the URL to nothing), fails silently on a handset after a release, with the app
 * looking like it simply has no link.
 */
class PairingDeepLinkTest {
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    private val mainActivity =
        Regex("""<activity\s+android:name="\.MainActivity".*?</activity>""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)
            ?.value
            .orEmpty()

    /** The `intent-filter` block that carries the scheme, not the launcher entry before it. */
    private val deepLinkFilter =
        mainActivity
            .split("</intent-filter>")
            .firstOrNull { it.contains("""android:scheme="phonediary"""") }
            .orEmpty()

    @Test
    fun `the screen that draws setup is the one that answers the link`() {
        assertTrue("MainActivity is missing from the manifest", mainActivity.isNotEmpty())
        assertTrue(
            "the pair link belongs to MainActivity, not to another screen",
            mainActivity.contains("""android:scheme="phonediary""""),
        )
        assertTrue(mainActivity.contains("""android:host="pair""""))
    }

    @Test
    fun `the filter is one a browser can resolve and offer`() {
        assertTrue("the scheme must be inside an intent-filter", deepLinkFilter.isNotEmpty())
        assertTrue(
            "a VIEW action, not the launcher's MAIN",
            deepLinkFilter.contains("android.intent.action.VIEW"),
        )
        assertTrue(
            "DEFAULT is what lets a browser resolve the URL",
            deepLinkFilter.contains("android.intent.category.DEFAULT"),
        )
        assertTrue(
            "BROWSABLE is what makes the link clickable",
            deepLinkFilter.contains("android.intent.category.BROWSABLE"),
        )
        assertFalse(
            "the launcher entry must stay the only MAIN action",
            deepLinkFilter.contains("android.intent.action.MAIN"),
        )
    }

    @Test
    fun `a second link reaches the running screen instead of stacking another`() {
        // Without singleTop, tapping a link while the setup screen is open puts a second
        // MainActivity on top of it: the parent types into the copy underneath and the code
        // she was handed goes to the one she cannot see.
        assertTrue(
            """MainActivity needs android:launchMode="singleTop"""",
            mainActivity.contains("""android:launchMode="singleTop""""),
        )
    }

    @Test
    fun `the activity receiving the link is still the exported one`() {
        // A browser is another app: a link cannot reach a non-exported activity, and making
        // one exported solely for the link would be a second way in.
        assertTrue(mainActivity.contains("""android:exported="true""""))
    }

    @Test
    fun `the activity reads the link on a cold start and again on every new intent`() {
        // The manifest test proves the link arrives; this pins that the activity actually
        // looks at it both times it can: as the launch intent, and through onNewIntent
        // while the singleTop instance is already running. Without the second read a warm
        // start would leave the field empty and the parent would have to retype the code.
        val source = File("src/main/java/com/jeffers/phonediary/MainActivity.kt").readText()
        val onNewIntent =
            source.substring(
                source.indexOf("override fun onNewIntent"),
                source.indexOf("override fun onCreate"),
            )
        val onCreate = source.substring(source.indexOf("override fun onCreate"))

        assertTrue(
            "a warm start must hand the new intent to the link state",
            onNewIntent.contains("pairLink.onLink("),
        )
        assertTrue(
            "a cold start must read the launch intent's link before the first frame",
            onCreate.contains("savedInstanceState == null") && onCreate.contains("pairLink.onLink("),
        )
        assertFalse(
            "the field's lenient reader must not be what an intent goes through",
            source.contains("PairingCode.fromUri"),
        )
    }
}
