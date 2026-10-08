package cz.nihil_engine.nihil_utils_plugin.commit_schema

import cz.nihil_engine.nihil_utils_plugin.root_exclusion.RootExclusionPlan
import cz.nihil_engine.nihil_utils_plugin.scaffold.EngineTree
import java.io.File

/**
 * The rules that need the commit's files, which only the plugin knows: the hook sees the message alone.
 * Paths are relative to the repo root with `/` separators.
 */
object ChangeRules {

    /** [librariesOf] gives the CMake names (`RHI.Vulkan`) of the libraries that own a path. */
    fun check(text: String, schema: CommitSchema, changedPaths: Collection<String>, librariesOf: (String) -> Set<String>): List<SchemaProblem> {
        val message = CommitMessage(text)
        val subject = message.subject ?: return emptyList()
        if (CommitMessage.isGitGenerated(subject.text) || changedPaths.isEmpty()) return emptyList()

        val problems = mutableListOf<SchemaProblem>()
        val tested = message.trailers.filter { it.key == CommitMessage.TESTED }
        val trailerArea = message.trailers.firstOrNull()?.line?.range ?: subject.range

        val needsTest = changedPaths.firstOrNull { path -> schema.requiredFor.any { it.matches(path) } }
        if (needsTest != null && tested.isEmpty()) {
            problems += SchemaProblem("tested-required", "$needsTest changed: add a Tested: line (Tested: none <reason> if it wasn't tested)", trailerArea)
        }

        val touched = touchedBackends(schema, changedPaths, librariesOf)
        for (line in tested) {
            val kind = schema.kinds[line.value.substringBefore(' ').substringBefore('@')] ?: continue
            if (!kind.backendCoverage) continue
            val named = line.value.substringBefore(' ').substringAfter('@', "").split(',').filter { it.isNotEmpty() }.toSet()
            val missing = touched - named
            if (missing.isNotEmpty()) {
                problems += SchemaProblem("backend-coverage", "The commit touches ${missing.sorted().joinToString()}: name every touched backend, e.g. ${line.value.substringBefore(' ').substringBefore('@')}@${touched.sorted().joinToString(",")}", line.valueRange)
            }
        }

        val declared = MessageRules.declaredScopes(message, schema)
        val uncovered = changedPaths.filter { path ->
            val scopes = scopesOf(schema, path, librariesOf)
            scopes.isNotEmpty() && scopes.none { it in declared }
        }
        if (uncovered.isNotEmpty() && declared.isNotEmpty()) {
            val suggested = uncovered.flatMap { scopesOf(schema, it, librariesOf) }.toSortedSet()
            val shown = uncovered.take(3).joinToString() + if (uncovered.size > 3) " and ${uncovered.size - 3} more" else ""
            // A subject has one type: a change of another type goes on an Also: line
            val header = MessageRules.header(subject.text)
            val widened = header?.let { "${it.type}(${(it.scopes + suggested).joinToString(",")}): ${it.text}" }
            val also = "Also: <type>(${suggested.joinToString(",")}): <what changed>"
            problems += SchemaProblem(
                "scope-coverage",
                "The scopes don't cover $shown. Add ${suggested.joinToString()} to the subject" +
                    (widened?.let { " ($it)" } ?: "") + ", or, for a change of another type, add a trailer: $also",
                subject.range,
                SchemaProblem.Severity.WARNING,
            )
        }
        return problems
    }

    /** Backends a change touches: those whose libraries it changes, or all of them when it changes shared GPU code. */
    fun touchedBackends(schema: CommitSchema, changedPaths: Collection<String>, librariesOf: (String) -> Set<String>): Set<String> {
        val shared = schema.sharedGpu.libraries.map { it.lowercase() }.toSet()
        val touched = mutableSetOf<String>()
        for (path in changedPaths) {
            val libraries = librariesOf(path).map { it.lowercase() }.toSet()
            if (libraries.any { it in shared } || schema.sharedGpu.paths.any { it.matches(path) }) return schema.backends.keys
            for ((name, backend) in schema.backends) {
                if (backend.libraries.any { it.lowercase() in libraries }) touched += name
            }
        }
        return touched
    }

    fun scopesOf(schema: CommitSchema, path: String, librariesOf: (String) -> Set<String>): Set<String> =
        librariesOf(path).map { it.lowercase() }.toSet() + schema.pathScopes.filterValues { globs -> globs.any { it.matches(path) } }.keys
}

/**
 * Which `nihil_library` owns a path: the nearest directory up from it whose CMakeLists.txt declares one (several when
 * a CMakeLists.txt declares several), or the library that `src/tests/Nihil<Name>` tests. Unlike the test selection it
 * isn't limited to `src/`, since a game keeps its code elsewhere (`game/`).
 */
class LibraryLocator(private val root: File) {

    private val declaredIn = HashMap<File, List<String>>()

    fun librariesOf(path: String): Set<String> {
        val testDir = path.removePrefix("src/tests/").takeIf { it != path }?.substringBefore('/', "")
        if (testDir != null && testDir.startsWith("Nihil") && testDir.length > "Nihil".length) return setOf(testDir.removePrefix("Nihil"))

        var dir = File(root, path).parentFile
        val top = root.canonicalFile
        while (dir != null) {
            val names = declaredIn.getOrPut(dir) { librariesDeclaredIn(dir) }
            if (names.isNotEmpty()) return names.toSet()
            if (dir.canonicalFile == top) break
            dir = dir.parentFile
        }
        return emptySet()
    }

    companion object {
        private val SKIPPED = Regex("""^(\..*|third_party|node_modules|build.*|cmake-build.*|out|vcpkg.*)$""")

        /** Every library the repo declares, outside the engine submodule of a game and outside build trees. */
        fun allLibraries(root: File): Set<String> =
            root.walkTopDown()
                .onEnter { dir ->
                    dir == root || !(SKIPPED.matches(dir.name) || (dir.parentFile == root && dir.name == RootExclusionPlan.ENGINE_SUBDIR))
                }
                .filter { it.isFile && it.name == "CMakeLists.txt" }
                .flatMap { librariesDeclaredIn(it.parentFile) }
                .toSet()

        private fun librariesDeclaredIn(dir: File): List<String> {
            val cmake = File(dir, "CMakeLists.txt")
            if (!cmake.isFile) return emptyList()
            return try {
                EngineTree.libraryNamesIn(cmake.readText()).toList()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
