package com.jeffers.phonediary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The module graph, held as a test rather than as a comment on a dependency block.
 *
 * The split only means something if the arrows keep pointing one way: the guard may not
 * reach back into the app, the kit may not reach into the guard, and nothing below `:app`
 * may name a screen, a worker or a `BuildConfig` that belongs to the application. Gradle
 * will not stop any of that on its own — a single `implementation(project(":app"))` or one
 * import of the application's package compiles perfectly and quietly turns the split into
 * decoration.
 *
 * So there are two halves here. [dependencyDeclarations] reads what each module's build
 * file actually declares, and [foreignImports] reads what its Kotlin files actually import.
 * The first catches a wire that was added, the second catches a wire that was never needed
 * because Kotlin found the class anyway.
 *
 * When a file moves, move its package with it or update [Ownership]; do not weaken the
 * rule. The whole point is that the next move is noticed here instead of at runtime.
 */
class ModuleGraphTest {
    @Test
    fun `settings includes exactly the modules this graph describes`() {
        val declared =
            Regex("""include\("(:[a-z-]+)"\)""")
                .findAll(File("../settings.gradle.kts").readText())
                .map { it.groupValues[1] }
                .toSet()
        assertEquals(MODULES.map { it.path }.toSet(), declared)
    }

    @Test
    fun `each module depends on exactly what the graph allows`() {
        MODULES.forEach { module ->
            assertEquals(
                "wrong dependency block in ${module.path}/build.gradle.kts",
                module.needs.map { ":$it" }.toSet(),
                dependencyDeclarations(module),
            )
        }
    }

    @Test
    fun `only the app module is an application`() {
        MODULES.forEach { module ->
            val buildFile = File("../${module.dir}/build.gradle.kts").readText()
            val application =
                buildFile.contains("id(\"com.android.application\")") ||
                    buildFile.contains("alias(libs.plugins.android.application)")
            val library = buildFile.contains("id(\"com.android.library\")")
            assertTrue(
                "${module.path} must be either an application or a library, not both or neither",
                application != library,
            )
            assertEquals(
                "${module.path} is ${if (module.isApplication) "an application" else "a library"}",
                module.isApplication,
                application,
            )
        }
    }

    @Test
    fun `no module imports a package that belongs above it`() {
        MODULES.forEach { module ->
            val allowed = module.needs.map { it.removePrefix(":") }.toSet() + module.dir
            val offenders =
                moduleMainSources(module).flatMap { file ->
                    foreignImports(file, allowed).map { (segment, line) ->
                        "${file.path}:$line imports $segment"
                    }
                }
            assertTrue(
                "${module.path} may only import ${allowed.sorted()}; found ${offenders.joinToString()}",
                offenders.isEmpty(),
            )
        }
    }

    private fun dependencyDeclarations(module: Module): Set<String> =
        Regex("""implementation\(project\("(:[a-z-]+)"\)\)""")
            .findAll(File("../${module.dir}/build.gradle.kts").readText())
            .map { it.groupValues[1] }
            .toSet()

    /**
     * Every `com.jeffers.phonediary.X` import whose `X` is owned by a module outside
     * [allowed], as `segment to line number`.
     *
     * `com.jeffers.phonediary.ui.R` is the interesting case this exists for: it reads like
     * the app's own `R` and is not, and the two live in different modules.
     */
    private fun foreignImports(
        file: File,
        allowed: Set<String>,
    ): List<Pair<String, Int>> =
        file.readLines().mapIndexedNotNull { index, line ->
            if (!line.startsWith("import com.jeffers.phonediary.")) return@mapIndexedNotNull null
            val segment = line.removePrefix("import com.jeffers.phonediary.").substringBefore('.')
            val holder = Ownership[segment] ?: APP.dir
            if (holder in allowed) null else segment to index + 1
        }

    private fun moduleMainSources(module: Module): List<File> =
        File("../${module.dir}/src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private companion object {
        val MODULES: List<Module> =
            listOf(
                Module(":core-security", "core-security", needs = emptySet(), owns = setOf("security")),
                Module(":core-ui", "core-ui", needs = emptySet(), owns = setOf("ui")),
                Module(":core-data", "core-data", needs = setOf("core-security"), owns = setOf("data", "db", "screen")),
                Module(
                    ":feature-guard",
                    "feature-guard",
                    needs = setOf("core-data", "core-security", "core-ui"),
                    owns = setOf("guard", "limits"),
                ),
                Module(
                    ":feature-admin",
                    "feature-admin",
                    needs = setOf("core-data", "core-security", "feature-guard"),
                    owns = setOf("admin", "network"),
                ),
                Module(
                    ":app",
                    "app",
                    needs = setOf("core-data", "core-security", "core-ui", "feature-admin", "feature-guard"),
                    owns = emptySet(),
                    isApplication = true,
                ),
            )

        /** Top-level package segment → the module that owns it. Anything else is `:app`. */
        val Ownership: Map<String, String> =
            MODULES.flatMap { module -> module.owns.map { it to module.dir } }.toMap()

        val APP: Module = MODULES.last()
    }
}

/**
 * One Gradle module: where it lives, what it may depend on, and which packages it owns.
 *
 * `owns` is expressed as the first segment after `com.jeffers.phonediary`, because that is
 * what an import names and what a misplaced file changes.
 */
private data class Module(
    val path: String,
    val dir: String,
    val needs: Set<String>,
    val owns: Set<String>,
    val isApplication: Boolean = false,
)
