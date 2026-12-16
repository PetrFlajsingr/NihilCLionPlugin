package cz.nihil_engine.nihil_utils_plugin.commit_schema

import cz.nihil_engine.nihil_utils_plugin.root_exclusion.RootExclusionPlan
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
 * Which library, plugin, tool or app owns a path: the library that `src/tests/Nihil<Name>` tests, else the nearest
 * directory up from it whose CMakeLists.txt declares one (several when a CMakeLists.txt declares several), or the
 * platform-layer library a platform root's directory belongs to. It isn't limited to `src/`, since a game keeps its
 * code elsewhere (`game/`).
 */
class LibraryLocator(private val root: File) {

    /** [libraries] declared in [dir], or found by the tree's layout (a test or platform-layer directory) when [dir] is null. */
    data class Owner(val libraries: Set<String>, val dir: File?)

    private val declaredIn = HashMap<File, List<String>>()
    private val platformRoots = HashMap<File, Boolean>()

    fun librariesOf(path: String): Set<String> = ownersOf(path).firstOrNull()?.libraries.orEmpty()

    /**
     * Every owner of a path, nearest first. The ones after the first enclose it: a plugin with no tests of its own is
     * tested by the next one (MatSys.Slang by MatSys).
     */
    fun ownersOf(path: String): List<Owner> {
        testedLibrary(path.removePrefix("$TESTS_DIR/").takeIf { it != path })?.let { return listOf(Owner(setOf(it), null)) }

        val file = File(root, path)
        val owners = mutableListOf<Owner>()
        var dir = file.parentFile
        val top = root.canonicalFile
        while (dir != null) {
            val names = declaredIn.getOrPut(dir) { librariesDeclaredIn(dir) }
            if (names.isNotEmpty()) owners += Owner(names.toSet(), dir)
            if (platformRoots.getOrPut(dir) { isPlatformRoot(dir) }) {
                platformLayerLibrary(file.relativeTo(dir).invariantSeparatorsPath)?.let { owners += Owner(setOf(it), null) }
            }
            if (dir.canonicalFile == top) break
            dir = dir.parentFile
        }
        return owners
    }

    companion object {
        private const val TESTS_DIR = "src/tests"
        private const val PLATFORMS_DIR = "src/platforms"

        /** What a platform root (`src/platforms/<Name>`, or an extension root) may hold besides `Tests/Nihil<Lib>`: one directory per library. */
        private val PLATFORM_LAYER = setOf("HAL", "PlatformCore", "Platform")

        /** `Nihil<Name>/...` under a tests directory: the library it tests. */
        private fun testedLibrary(pathInTests: String?): String? {
            val testDir = pathInTests?.substringBefore('/', "") ?: return null
            return testDir.removePrefix("Nihil").takeIf { testDir.startsWith("Nihil") && it.isNotEmpty() }
        }

        /** A platform root is what CMake reads as one: a directory with its `Platform.cmake`, or a backend root's `Backend.cmake`. */
        private fun isPlatformRoot(dir: File) = File(dir, "Platform.cmake").isFile || File(dir, "Backend.cmake").isFile

        private fun platformLayerLibrary(pathInRoot: String): String? {
            val first = pathInRoot.substringBefore('/', "")
            if (first == "Tests") return testedLibrary(pathInRoot.removePrefix("Tests/"))
            return first.takeIf { it in PLATFORM_LAYER }
        }

        /** [library]'s directories in the repo's platform roots (`src/platforms/<Name>`): its platform layer and its platform tests. */
        fun platformDirsOf(root: File, library: String): List<File> =
            File(root, PLATFORMS_DIR).listFiles { f -> f.isDirectory && isPlatformRoot(f) }.orEmpty().sortedBy { it.name }
                .flatMap { platform ->
                    listOfNotNull(
                        File(platform, library).takeIf { library in PLATFORM_LAYER && it.isDirectory },
                        File(platform, "Tests/Nihil$library").takeIf { it.isDirectory },
                    )
                }
        private val SKIPPED = Regex("""^(\..*|third_party|node_modules|build.*|cmake-build.*|out|vcpkg.*)$""")

        /**
         * Every target kind that owns its directory: a plugin (RHI.Vulkan) or a tool (MeshletConverter) is a scope as
         * much as a library is. `nihil_plugin_module` isn't one: it names a module inside the plugin declared next to it.
         */
        private val TARGET_CALL = Regex("""nihil_(?:library|interface_library|plugin|tool_executable|executable|application)\s*\(([^)]*)\)""")

        /** The name must end at whitespace or the closing parenthesis: `Test.${NAME}` is generated, not a name. */
        private val NAME_ARG = Regex("""\bNAME\s+([\w.]+)(?=\s|$)""")

        /**
         * Every library the repo declares, outside the engine submodule of a game, build trees and `src/tests`: a target
         * declared there (a test plugin) is part of its test executable, and the test directory names the library it tests.
         */
        fun allLibraries(root: File): Set<String> {
            val tests = File(root, TESTS_DIR)
            return root.walkTopDown()
                .onEnter { dir ->
                    dir == root || !(SKIPPED.matches(dir.name) || (dir.parentFile == root && dir.name == RootExclusionPlan.ENGINE_SUBDIR) || dir == tests)
                }
                .filter { it.isFile && it.name == "CMakeLists.txt" }
                .flatMap { librariesDeclaredIn(it.parentFile) }
                .toSet()
        }

        /** Names of every target a CMakeLists.txt declares with one of the [TARGET_CALL] kinds. */
        internal fun targetNamesIn(cmake: String): Sequence<String> =
            TARGET_CALL.findAll(cmake).mapNotNull { NAME_ARG.find(it.groupValues[1])?.groupValues?.get(1) }

        private fun librariesDeclaredIn(dir: File): List<String> {
            val cmake = File(dir, "CMakeLists.txt")
            if (!cmake.isFile) return emptyList()
            return try {
                targetNamesIn(cmake.readText()).toList()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
