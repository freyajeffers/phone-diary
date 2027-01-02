package com.jeffers.phonediary.i18n

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import com.jeffers.phonediary.ui.LocaleTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.ZoneId
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The internationalization contract, read from the resources and the sources themselves.
 *
 * Three claims are pinned here, and each has a negative control further down so a check that
 * cannot fail does not read like one that passed:
 *
 * 1. **Android can offer the languages.** `android:localeConfig` names a file, that file
 *    names the tags, and every tag it names has a catalog. Android 13+ hides an app from its
 *    per-app language list unless the declaration exists, so a missing attribute is the
 *    difference between "translated" and "translated and unreachable".
 * 1. **The catalogs have not drifted.** Same keys, same format specifiers in the same
 *    positions, no empty sentence, and every plural the source declares has the forms its
 *    translation declares. A `%1$s` that becomes `%s` in translation is not a typo a compiler
 *    catches — it is a crash at the moment a parent un-pauses a phone.
 * 1. **Nothing has slipped back to one language or one direction.** No main source formats a
 *    clock time with a mask ("HH:mm" is a decision about who reads the app), and no layout
 *    call names a physical side. Compose's `start`/`end` are direction-aware; a `paddingLeft`
 *    beside them is the one rule that mirrors the wrong way.
 *
 * The plural *selection* itself is Android's (`Resources.getQuantityString` reads CLDR data
 * the JVM does not have), so what is asserted about it is the data it selects from.
 */
class I18nContractTest {
    private val modules = listOf("app", "core-ui", "feature-admin", "feature-guard")
    private val zone = ZoneId.of("America/Los_Angeles")

    // -----------------------------------------------------------------------
    // Per-app locale (Android 13+)
    // -----------------------------------------------------------------------

    @Test
    fun `the manifest offers a per-app language and a right-to-left layout`() {
        val manifest = mainSource("AndroidManifest.xml")

        assertTrue(
            "without supportsRtl the platform will not mirror the layout at all",
            manifest.contains("android:supportsRtl=\"true\""),
        )
        assertTrue(
            "without localeConfig Android 13+ hides the app from its per-app language list",
            manifest.contains("android:localeConfig=\"@xml/locales_config\""),
        )
        assertTrue(
            "the application label is a string resource, so the launcher can translate it",
            manifest.contains("android:label=\"@string/app_name\""),
        )
    }

    @Test
    fun `every locale the config offers has a catalog`() {
        val declared = declaredLocales()

        assertEquals(listOf("en", "es"), declared)
        for (module in modules) {
            for (tag in declared) {
                assertTrue(
                    "$module is missing a catalog for '$tag' (${catalogFile(module, tag)})",
                    catalogFile(module, tag).isFile,
                )
            }
        }
    }

    @Test
    fun `the locale config lists only well-formed tags`() {
        // BCP-47 in the form Android accepts: a language, optionally a region.
        val wellFormed = Regex("^[a-z]{2,3}(-[A-Z][a-z]{3})?(-[A-Z]{2}|-[0-9]{3})?$")
        for (tag in declaredLocales()) {
            assertTrue("'$tag' is not a language tag this app can offer", wellFormed.matches(tag))
        }
    }

    // -----------------------------------------------------------------------
    // Catalog parity
    // -----------------------------------------------------------------------

    @Test
    fun `every translation has the source's keys and format specifiers`() {
        for (module in modules) {
            val source = stringsOf(catalogFile(module, "en"))
            val translated = stringsOf(catalogFile(module, "es"))
            val translatable = translatableNames(catalogFile(module, "en"))

            assertEquals("$module: Spanish has keys the source does not", emptySet<String>(), translated.keys - source.keys)
            assertEquals(
                "$module: Spanish is missing a sentence",
                emptySet<String>(),
                translatable - translated.keys,
            )
            for (name in translatable) {
                val english = source.getValue(name)
                val spanish = translated.getValue(name)
                assertTrue("$module:$name is empty in Spanish", spanish.isNotBlank())
                assertEquals(
                    "$module:$name: the format specifiers moved or changed",
                    specifiers(english),
                    specifiers(spanish),
                )
            }
        }
    }

    @Test
    fun `a plural keeps the source's forms and always has other`() {
        for (module in modules) {
            val source = pluralsOf(catalogFile(module, "en"))
            val translated = pluralsOf(catalogFile(module, "es"))

            assertEquals("$module: the plural sets differ", source.keys, translated.keys)
            for ((name, forms) in source) {
                assertTrue("$module:$name has no 'other' form", forms.containsKey("other"))
                val spanish = translated.getValue(name)
                assertTrue(
                    "$module:$name: Spanish dropped a form English needs (${forms.keys - spanish.keys})",
                    spanish.keys.containsAll(forms.keys),
                )
                for ((quantity, sentence) in spanish) {
                    assertTrue("$module:$name.$quantity is empty", sentence.isNotBlank())
                    assertEquals(
                        "$module:$name.$quantity: the format specifiers moved",
                        specifiers(forms.values.first()),
                        specifiers(sentence),
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // One language, one direction, in the code
    // -----------------------------------------------------------------------

    @Test
    fun `no main source formats a clock time with a mask`() {
        assertEquals(emptyList<String>(), sourcesMatching(TIME_MASK))
    }

    @Test
    fun `no main source hands a layout a physical direction`() {
        assertEquals(emptyList<String>(), sourcesMatching(PHYSICAL_DIRECTION))
    }

    @Test
    fun `no Compose screen hardcodes Text or contentDescription literals`() {
        val offenders =
            allMainSources()
                .filter { it.extension == "kt" && !it.name.endsWith("Previews.kt") }
                .flatMap { file ->
                    hardcodedComposeStrings(codeOnly(file.readText())).map { hit -> "${file.path}: $hit" }
                }.sorted()
        assertEquals(
            "Compose Text(...) and contentDescription literals must come from stringResource(...)",
            emptyList<String>(),
            offenders,
        )
    }

    @Test
    fun `the same instant reads differently in two languages`() {
        val instant = 1796598900000L // 2026-12-06 15:15 in Pacific

        assertEquals("3:15 PM", LocaleTime.short(instant, zone, Locale.US))
        assertEquals("15:15", LocaleTime.short(instant, zone, Locale.forLanguageTag("es-ES")))
    }

    @Test
    fun `the parent update notice reads its wording and its plural from the catalog`() {
        val messages = codeOnly(mainSource("java/com/jeffers/phonediary/notifications/ParentUpdateMessages.kt"))

        assertTrue("the minute count is selected, not spelled", messages.contains("copy.minutes("))
        assertTrue("the deadline's words come from the catalog", messages.contains("copy.deadlineTomorrow"))
        assertTrue(messages.contains("copy.deadlineDated"))
        assertFalse(
            "a hand-rolled plural is a sentence English can write and Spanish cannot",
            Regex("\"\\d*\\s*(minute|minutes|hour|hours)\"").containsMatchIn(messages),
        )
    }

    @Test
    fun `the lint gate holds these rules in every module`() {
        val lint = File("../lint.xml")
        assertTrue("the shared lint config is missing", lint.isFile)
        val text = lint.readText()
        val linted =
            listOf(
                "HardcodedText",
                "ContentDescription",
                "RtlHardcoded",
                "RtlSymmetry",
                "TouchTargetSizeCheck",
                "MissingTranslation",
                "ExtraTranslation",
            )
        for (id in linted) {
            val raised = Regex("<issue id=\"$id\" severity=\"error\"").containsMatchIn(text)
            assertTrue("lint.xml does not raise $id to an error", raised)
        }
        for (module in modules + listOf("core-data", "core-security")) {
            val build = File("../$module/build.gradle.kts").readText()
            assertTrue("$module does not use the shared lint config", build.contains("lintConfig = rootProject.file(\"lint.xml\")"))
        }
    }

    // -----------------------------------------------------------------------
    // Negative controls: each rule above is proven able to fail
    // -----------------------------------------------------------------------

    @Test
    fun `the source guards can fail`() {
        assertTrue(TIME_MASK.containsMatchIn("val stamp = SimpleDateFormat(\"HH:mm\", Locale.getDefault())"))
        assertTrue(TIME_MASK.containsMatchIn("DateTimeFormatter.ofPattern(\"HH:mm\")"))
        assertFalse(TIME_MASK.containsMatchIn("DateTimeFormatter.ISO_LOCAL_DATE_TIME"))
        assertTrue(PHYSICAL_DIRECTION.containsMatchIn("Modifier.paddingLeft(4.dp)"))
        assertTrue(PHYSICAL_DIRECTION.containsMatchIn("textAlign = TextAlign.Left"))
        assertTrue(PHYSICAL_DIRECTION.containsMatchIn("gravity = Gravity.RIGHT"))
        assertTrue(PHYSICAL_DIRECTION.containsMatchIn("Modifier.padding(left = 4.dp)"))
        assertTrue(PHYSICAL_DIRECTION.containsMatchIn("android:layout_marginRight=\"4dp\""))
        assertFalse(
            "start/end are the direction-aware spelling and must not be flagged",
            PHYSICAL_DIRECTION.containsMatchIn("Modifier.padding(start = 4.dp)"),
        )
        assertFalse(PHYSICAL_DIRECTION.containsMatchIn("textAlign = TextAlign.Start"))
    }

    @Test
    fun `the Compose hardcoded-string guard can fail`() {
        assertTrue(hardcodedComposeStrings("""Text("Save")""").isNotEmpty())
        assertTrue(hardcodedComposeStrings("""Text(text = "Hello world")""").isNotEmpty())
        assertTrue(hardcodedComposeStrings("""contentDescription = "Close"""").isNotEmpty())
        assertEquals(emptyList<String>(), hardcodedComposeStrings("""Text(stringResource(R.string.app_name))"""))
        assertEquals(
            emptyList<String>(),
            hardcodedComposeStrings("""contentDescription = stringResource(R.string.app_name)"""),
        )
        assertEquals(emptyList<String>(), hardcodedComposeStrings("""Text("•")"""))
        assertEquals(
            emptyList<String>(),
            hardcodedComposeStrings(
                """
                @Preview
                @Composable
                private fun SamplePreview() {
                    Text("Preview only")
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `the specifier comparison can fail`() {
        assertEquals(specifiers("A parent added %1\$s to %2\$s today."), specifiers("Tu familia añadió %1\$s a %2\$s hoy."))
        assertTrue(specifiers("A parent added %1\$s.") != specifiers("Tu familia añadió %s."))
        assertEquals(specifiers("%1\$d minutes"), specifiers("%1\$d minutos"))
    }

    // -----------------------------------------------------------------------
    // Reading the resources
    // -----------------------------------------------------------------------

    /** `values/` for the source locale, `values-<tag>/` for the rest. */
    private fun catalogFile(
        module: String,
        tag: String,
    ): File = moduleResFile(module, if (tag == "en") "values/strings.xml" else "values-$tag/strings.xml")

    /**
     * Parse a resource XML file.
     *
     * One helper rather than the same builder chain four times: the chain is four calls, and
     * ktlint wants a chain that long broken one call per line — which, written out at every
     * use, is four copies of four lines.
     */
    private fun documentOf(file: File): org.w3c.dom.Document =
        DocumentBuilderFactory
            .newInstance()
            .apply { isNamespaceAware = false }
            .newDocumentBuilder()
            .parse(file)

    private fun declaredLocales(): List<String> {
        val config = moduleResFile("app", "xml/locales_config.xml")
        assertTrue("app/src/main/res/xml/locales_config.xml is missing", config.isFile)
        val document = documentOf(config)
        val nodes = document.getElementsByTagName("locale")
        val tags = (0 until nodes.length).map { index -> (nodes.item(index) as Element).getAttribute("android:name") }
        assertTrue("the locale config names no locale", tags.isNotEmpty())
        return tags
    }

    private fun stringsOf(file: File): Map<String, String> = simpleElements(file, "string")

    private fun pluralsOf(file: File): Map<String, Map<String, String>> {
        val document = documentOf(file)
        val blocks = document.getElementsByTagName("plurals")
        return (0 until blocks.length).associate { index ->
            val block = blocks.item(index) as Element
            val items = block.getElementsByTagName("item")
            block.getAttribute("name") to
                (0 until items.length).associate { itemIndex ->
                    val item = items.item(itemIndex) as Element
                    item.getAttribute("quantity") to item.textContent.trim()
                }
        }
    }

    private fun simpleElements(
        file: File,
        tag: String,
    ): Map<String, String> {
        val document = documentOf(file)
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).associate { index ->
            val element = nodes.item(index) as Element
            element.getAttribute("name") to element.textContent
        }
    }

    /** The names a translator must supply: everything not marked `translatable="false"`. */
    private fun translatableNames(file: File): Set<String> {
        val document = documentOf(file)
        val nodes = document.getElementsByTagName("string")
        return (0 until nodes.length)
            .map { index -> nodes.item(index) as Element }
            .filter { element -> element.getAttribute("translatable") != "false" }
            .map { element -> element.getAttribute("name") }
            .toSet()
    }

    /**
     * Format specifiers as a multiset: `%1$s` and `%s` are different instructions to the
     * formatter, and a translation that swaps one for the other is the bug this finds.
     */
    private fun specifiers(sentence: String): List<String> =
        Regex("%(\\d+\\$)?[a-zA-Z]")
            .findAll(sentence)
            .map { it.value }
            .sorted()
            .toList()

    private fun sourcesMatching(pattern: Regex): List<String> =
        allMainSources()
            .filter { file -> pattern.containsMatchIn(codeOnly(file.readText())) }
            .map { file -> file.path }
            .sorted()

    /**
     * Finds hardcoded `Text("...")`, `Text(text = "...")`, and `contentDescription = "..."`
     * literals containing words outside `@Preview` functions.
     */
    private fun hardcodedComposeStrings(source: String): List<String> {
        val withoutPreviews = stripPreviewFunctions(source)
        val findings = mutableListOf<String>()
        for (match in COMPOSE_HARDCODED_STRING.findAll(withoutPreviews)) {
            val literal = match.groupValues[1]
            if (HAS_WORD.containsMatchIn(literal)) {
                findings.add(literal.take(80))
            }
        }
        return findings
    }

    /** Strips `@Preview`-annotated functions (including their bodies) from Kotlin source. */
    private fun stripPreviewFunctions(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            if (source.startsWith("@Preview", i)) {
                val brace = source.indexOf('{', i)
                if (brace == -1) break
                var depth = 0
                var j = brace
                while (j < source.length) {
                    when (source[j]) {
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                j++
                                break
                            }
                        }
                    }
                    j++
                }
                i = j
            } else {
                out.append(source[i++])
            }
        }
        return out.toString()
    }

    private companion object {
        /** Hardcoded Compose `Text("...")`, `Text(text = "...")`, or `contentDescription = "..."`. */
        val COMPOSE_HARDCODED_STRING =
            Regex("""(?:\bText\s*\(\s*(?:text\s*=\s*)?|\bcontentDescription\s*=\s*)"([^"\\]*(?:\\.[^"\\]*)*)"""")

        val HAS_WORD = Regex("[A-Za-z]{2,}")

        /** A clock time written with a pattern: the decision this card moved into the locale. */
        val TIME_MASK = Regex("SimpleDateFormat|\"[Hh]{1,2}:mm")

        /**
         * A physical side in a layout call. `start`/`end` are how Compose and CSS say "the
         * side the reader begins at", and they mirror without a second rule; these do not.
         *
         * The named-argument form is matched only inside `padding(`, because `left` and
         * `right` are ordinary local names elsewhere in this codebase (a comparison's two
         * operands, a limit row's remainder) and flagging those would make the guard a
         * spelling rule nobody could satisfy.
         */
        val PHYSICAL_DIRECTION =
            Regex(
                "padding(Left|Right)|setPadding\\(|Gravity\\.(LEFT|RIGHT)|" +
                    "TextAlign\\.(Left|Right)|drawable(Left|Right)|margin(Left|Right)|" +
                    "padding\\(\\s*(left|right)\\s*=",
            )
    }
}
