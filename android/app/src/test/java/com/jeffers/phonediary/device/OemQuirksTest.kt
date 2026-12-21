package com.jeffers.phonediary.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The OEM catalogue is data, so the thing worth testing is that the data is usable.
 *
 * `Build.MANUFACTURER` is the only input: a Samsung phone says "samsung", a Pixel says
 * "Google", and a Xiaomi phone says "Xiaomi". Guidance a parent cannot follow is worse than
 * none, so every entry has to carry a name and at least one step, and the vendors the plan
 * names have to be present rather than promised.
 *
 * The file is read from `src/main/assets/`, the same way `NotificationCopyFixture` reads the
 * string resources: the JVM unit tests have no asset manager, and a fixture copy of the
 * catalogue would let the shipped one rot.
 */
class OemQuirksTest {
    private val shipped: OemQuirks =
        requireNotNull(CATALOG) { "assets/oem-quirks.json is missing or unusable" }

    @Test
    fun `the shipped catalogue parses at schema one`() {
        assertEquals(1, shipped.schema)
    }

    @Test
    fun `every manufacturer carries a name and at least one step`() {
        val entries = shipped.manufacturers + ("default" to shipped.default)
        entries.forEach { (key, guidance) ->
            assertTrue("$key has a blank label", guidance.label.isNotBlank())
            assertTrue("$key has no steps", guidance.steps.isNotEmpty())
            assertTrue("$key has a blank step", guidance.steps.none(String::isBlank))
        }
    }

    @Test
    fun `the vendors the handset matrix names are covered`() {
        // W11-03's bench matrix, and the manufacturers actually seen on test handsets here.
        listOf("samsung", "google", "xiaomi", "huawei", "oneplus", "motorola", "oppo", "vivo").forEach { vendor ->
            assertTrue("$vendor is missing from the battery catalogue", vendor in shipped.manufacturers)
        }
    }

    @Test
    fun `OEM container profiles carry the platform restrictions we enforce`() {
        val expected = setOf("no_user_switch", "no_add_clone_profile", "no_add_private_profile")
        listOf("google", "samsung", "xiaomi").forEach { vendor ->
            assertEquals(
                expected,
                shipped.manufacturers
                    .getValue(vendor)
                    .containerRestrictions
                    .toSet(),
            )
        }
    }

    @Test
    fun `a manufacturer is matched without regard to case or padding`() {
        assertEquals("Samsung", shipped.batteryFor("SAMSUNG").label)
        assertEquals("Samsung", shipped.batteryFor("  samsung ").label)
        assertEquals("Samsung", shipped.batteryFor("Samsung Electronics").label)
    }

    @Test
    fun `a brand answers when the manufacturer is not listed`() {
        // Some images report manufacturer "unknown" and a real brand.
        assertEquals("Samsung", shipped.batteryFor(manufacturer = "unknown", brand = "samsung").label)
    }

    @Test
    fun `an unlisted phone falls back to the default advice`() {
        assertEquals(shipped.default, shipped.batteryFor("Fairphone"))
        assertEquals(shipped.default, shipped.batteryFor(null))
    }

    @Test
    fun `a newer schema is refused rather than half-read`() {
        // A file written for a later app may mean something different by the same keys; a
        // silent partial read would show a parent instructions that do not match the phone.
        assertNull(OemQuirkCatalog.parse(JSON_WITH_FUTURE_SCHEMA))
    }

    @Test
    fun `malformed json is refused rather than thrown`() {
        assertNull(OemQuirkCatalog.parse("{"))
        assertNull(OemQuirkCatalog.parse(""))
    }

    @Test
    fun `a catalogue with no default advice is unusable`() {
        assertNull(OemQuirkCatalog.parse("""{"schema":1,"manufacturers":{}}"""))
        assertNull(OemQuirkCatalog.parse("""{"schema":1,"default":{"label":"Any phone","steps":[]}}"""))
    }

    @Test
    fun `the built-in fallback is usable when the asset cannot be read`() {
        val fallback = OemQuirkCatalog.FALLBACK
        assertTrue(fallback.label.isNotBlank())
        assertTrue(fallback.steps.isNotEmpty())
    }

    @Test
    fun `the four bench vendors carry a baseline the matrix can diff`() {
        // W11-03's cross-OEM matrix. A vendor without a baseline, a battery page or a quirk is
        // a vendor the bench would print and assert nothing about, which is the failure the
        // plan asked this card to prevent.
        listOf("google", "samsung", "motorola", "xiaomi").forEach { vendor ->
            val profile = requireNotNull(shipped.manufacturers[vendor]) { "$vendor is missing" }
            assertTrue("$vendor has no protected packages", profile.protectedPackages.isNotEmpty())
            assertNotNull("$vendor has no battery page", profile.batterySettings)
            assertTrue("$vendor has no quirks", profile.quirks.isNotEmpty())
        }
    }

    @Test
    fun `a vendor without a baseline still parses`() {
        // The additive half of the schema: the thirteen vendors that shipped before W11-03
        // keep their steps and simply have nothing for the matrix yet.
        val redmi = requireNotNull(shipped.manufacturers["redmi"])
        assertTrue(redmi.steps.isNotEmpty())
        assertTrue(redmi.protectedPackages.isEmpty())
        assertTrue(redmi.quirks.isEmpty())
    }

    @Test
    fun `quirk ids are unique across the catalogue`() {
        val ids = (shipped.manufacturers.values + shipped.default).flatMap { it.quirks }.map(OemQuirk::id)
        assertEquals("duplicate quirk id in $ids", ids.size.toLong(), ids.toSet().size.toLong())
    }

    @Test
    fun `a package-state quirk names a package and nothing else asserts`() {
        val quirks = shipped.manufacturers.values.flatMap { it.quirks }
        quirks.forEach { quirk ->
            assertTrue("${quirk.id} has a blank note", quirk.note.isNotBlank())
            if (quirk.asserted) {
                assertTrue("${quirk.id} asserts a package state but names no package", quirk.packageName.isNotBlank())
            } else {
                assertEquals(OemQuirk.KIND_NOTE, quirk.kind)
            }
        }
    }

    @Test
    fun `the shipped catalogue keeps the words the phone reads`() {
        // The bench re-reads this same file from JSON; a field renamed on one side of the pair
        // (kotlinx `SerialName` versus the python loader) would leave the phone with generic
        // guidance and the bench diffing an empty profile.
        val samsung = shipped.batteryFor("samsung")
        assertEquals("Samsung", samsung.label)
        assertEquals("Battery and device care → Battery → Background usage limits", samsung.batterySettings?.label)
        assertTrue(samsung.protectedPackages.contains("com.samsung.android.honeyboard"))
        assertTrue(samsung.quirks.any { it.id == "samsung.keyboard" && it.asserted })
    }

    private companion object {
        val CATALOG: OemQuirks? =
            OemQuirkCatalog.parse(File("src/main/assets/oem-quirks.json").readText())

        const val JSON_WITH_FUTURE_SCHEMA =
            """{"schema":2,"default":{"label":"Any phone","steps":["Open settings."]}}"""
    }
}
