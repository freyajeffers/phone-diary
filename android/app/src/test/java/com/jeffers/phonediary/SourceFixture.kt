package com.jeffers.phonediary

import java.io.File

// Source text for the contract tests.
//
// This repository has no Robolectric and no Compose test runtime, so a screen's structure
// is checked where it is written: the composable's own body. That is the same idiom
// `WindowThemeTest` uses for the launch window and `PhoneDiaryThemeTest` for colour
// literals — a guard that runs in the JVM gate instead of an assertion nobody can execute.

/** A file under the app module's `src/main`, relative to it (e.g. `java/.../MainActivity.kt`). */
internal fun mainSource(relativePath: String): String = File("src/main/$relativePath").readText()

/**
 * [source] with its comments removed, for the assertions that are about code.
 *
 * A guard that also read the documentation would fail on a description of the rule it
 * enforces: this card's own KDoc names `surfaceBright`, and the consent code explains
 * which control it refuses to draw. Comments are allowed to talk about what the code may
 * not do; only the code is held to it.
 */
internal fun codeOnly(source: String): String =
    source
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .lines()
        .joinToString("\n") { line -> line.substringBefore("//") }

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
