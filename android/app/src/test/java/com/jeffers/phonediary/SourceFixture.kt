package com.jeffers.phonediary

import java.io.File

// Source text for the contract tests.
//
// Most of a screen's structure is checked where it is written: the composable's own body.
// That is the same idiom `WindowThemeTest` uses for the launch window and `PhoneDiaryThemeTest`
// for colour literals — a guard that runs in the JVM gate instead of an assertion nobody can
// execute. Since W02-34 the repository *can* render a composable (Robolectric's native
// graphics + Roborazzi, see `PhoneDiaryVisualMatrixTest`), but a screenshot answers "does it
// look right" and not "is the floor 48dp" or "does this call the kit", so the source
// contracts stay as they are.

/**
 * The modules that hold main sources, tried in this order by [mainSourceInAnyModule].
 *
 * A contract test states the file it is about, and the module holding it is an
 * implementation detail of the split: naming the module in every test would mean the
 * next move rewrites tests that are not about the move.
 */
private val mainSourceModules =
    listOf("app", "core-security", "core-data", "core-ui", "feature-guard", "feature-admin")

/** One module's `src/main` directory, as seen from the app module's test working directory. */
internal fun moduleMainDir(module: String): File {
    val root = if (module == "app") "src/main" else "../$module/src/main"
    return File(root)
}

/**
 * A file under any module's `src/main`, relative to it (e.g.
 * `java/com/jeffers/phonediary/pairing/EnrollmentService.kt`).
 *
 * The first module that actually holds the file wins, so a path is enough and a test
 * does not have to be re-pointed when its subject moves between modules.
 */
internal fun mainSourceFile(relativePath: String): File {
    val file = mainSourceModules.map { File(moduleMainDir(it), relativePath) }.firstOrNull(File::isFile)
    requireNotNull(file) {
        "no module holds src/main/$relativePath (searched ${mainSourceModules.joinToString()})"
    }
    return file
}

/** [mainSourceFile] as text. */
internal fun mainSource(relativePath: String): String = mainSourceFile(relativePath).readText()

/** [mainSource] under its older name, kept because most call sites already say this. */
internal fun mainSourceInAnyModule(relativePath: String): String = mainSource(relativePath)

/**
 * Every file the paired home is drawn from, after the tab split.
 *
 * The home used to be one 909-line file, and a contract test that named it stopped seeing
 * the screen the moment a page moved out. Naming the set once keeps those tests about what
 * the home draws rather than about which file it happens to be in. The list is explicit
 * rather than a directory walk so that a file added to the split is a decision, and
 * `PairedTabsContractTest` is what fails when a page is missing from it.
 */
private val pairedHomeFiles =
    listOf(
        "PairedTabs.kt",
        "PairedScreen.kt",
        "PairedHomeTab.kt",
        "PairedDiaryTab.kt",
        "PairedRecordedTab.kt",
        "PairedSettingsTab.kt",
        "PairedAboutTab.kt",
        "ChildReceipt.kt",
        "DeviceNameCard.kt",
        "DiaryCopyCard.kt",
    )

/** The paired home's whole source, as one string. */
internal fun pairedHomeSource(): String =
    pairedHomeFiles.joinToString("\n") { name ->
        mainSource("java/com/jeffers/phonediary/screens/$name")
    }

/** Every main Kotlin file in the app, across every module. */
internal fun allMainSources(): List<File> =
    mainSourceModules
        .map { module -> File(moduleMainDir(module), "java") }
        .flatMap { dir -> dir.walkTopDown().toList() }
        .filter { file -> file.isFile && file.extension == "kt" }

/** Every module's `src/main` directory. */
internal fun moduleMainDirs(): List<File> = mainSourceModules.map(::moduleMainDir)

/** One module's `res` directory, as seen from the app module's test working directory. */
internal fun moduleResDir(module: String): File = File(moduleMainDir(module), "res")

/** A resource inside one named module, e.g. `moduleResFile("core-ui", "values/colors.xml")`. */
internal fun moduleResFile(
    module: String,
    relativePath: String,
): File = File(moduleResDir(module), relativePath)

/**
 * The app's copy, from whichever module owns it.
 *
 * Copy is split by the module that renders it — the kit's sentences belong to :core-ui,
 * the application's own label to :app — so a test asking "does any strings.xml carry this
 * name" has to read all of them, not pick one.
 */
internal fun stringResources(): String =
    mainSourceModules
        .map { module -> moduleResFile(module, "values/strings.xml") }
        .filter(File::isFile)
        .joinToString("\n") { file -> file.readText() }

/**
 * [source] with its comments removed, for the assertions that are about code.
 *
 * A guard that also read the documentation would fail on a description of the rule it
 * enforces: this card's own KDoc names `surfaceBright`, and the consent code explains
 * which control it refuses to draw. Comments are allowed to talk about what the code may
 * not do; only the code is held to it.
 *
 * Strings are read as strings, not as syntax. A regular expression over the whole file
 * looked simpler and was wrong: the import picker's wildcard MIME type is written
 * `arrayOf("` + a star, a slash and a star — which contains a comment opener — so the
 * block-comment pattern opened a comment in the middle of a string literal and closed it at
 * the next real terminator, deleting sixty-odd lines of code from every guard that read
 * that file: silently, and in the direction of passing. The scan below walks the source
 * once, keeps string and character literals verbatim, and replaces each comment with the
 * newlines it contained so line numbers still match what a person sees in an editor.
 */
internal fun codeOnly(source: String): String {
    val kept = StringBuilder(source.length)
    var index = 0
    var inString = false
    var inCharacter = false
    var escaped = false
    while (index < source.length) {
        val character = source[index]
        val next = source.getOrNull(index + 1)
        when {
            inString || inCharacter -> {
                kept.append(character)
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    inString && character == '"' -> inString = false
                    inCharacter && character == '\'' -> inCharacter = false
                }
                index++
            }
            character == '"' -> {
                inString = true
                kept.append(character)
                index++
            }
            character == '\'' -> {
                inCharacter = true
                kept.append(character)
                index++
            }
            character == '/' && next == '/' -> {
                val end = source.indexOf('\n', index).takeIf { it >= 0 } ?: source.length
                index = end
            }
            character == '/' && next == '*' -> {
                var cursor = index + 2
                while (cursor < source.length && !(source[cursor] == '*' && source.getOrNull(cursor + 1) == '/')) {
                    if (source[cursor] == '\n') kept.append('\n')
                    cursor++
                }
                index = (cursor + 2).coerceAtMost(source.length)
            }
            else -> {
                kept.append(character)
                index++
            }
        }
    }
    return kept.toString()
}

/**
 * The body of one function, found by [signature] and closed by brace matching.
 *
 * The body starts after the parameter list's own closing parenthesis, not at the first
 * brace: a default argument can be a lambda (`onPaired: (Enrollment) -> Unit = {}`), and
 * that pair of braces would otherwise be read as a two-character function. String literals
 * and line comments are skipped while counting, because copy on these screens contains
 * apostrophes, braces in templates and `}` far more often than it contains a closing brace
 * that means anything to Kotlin.
 */
internal fun functionBody(
    source: String,
    signature: String,
): String {
    val start = source.indexOf(signature)
    require(start >= 0) { "no `$signature` in the source" }
    val parameters = source.indexOf('(', start)
    require(parameters >= 0) { "`$signature` has no parameter list" }
    var cursor = parameters
    var parens = 0
    var inString = false
    var escaped = false
    var bodyStart = -1
    while (cursor < source.length) {
        val character = source[cursor]
        when {
            inString ->
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
            character == '"' -> inString = true
            character == '(' -> parens++
            character == ')' -> {
                parens--
                if (parens == 0) {
                    bodyStart = source.indexOf('{', cursor)
                    break
                }
            }
        }
        cursor++
    }
    require(bodyStart >= 0) { "`$signature` has no block body" }
    var depth = 0
    var index = bodyStart
    inString = false
    escaped = false
    while (index < source.length) {
        val character = source[index]
        when {
            inString ->
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
            character == '"' -> inString = true
            character == '/' && source.getOrNull(index + 1) == '/' ->
                index =
                    source
                        .indexOf('\n', index)
                        .takeIf { it > 0 }
                        ?.minus(1)
                        ?: source.lastIndex
            character == '{' -> depth++
            character == '}' -> {
                depth--
                if (depth == 0) return source.substring(bodyStart, index + 1)
            }
        }
        index++
    }
    error("`$signature` has no closing brace")
}
