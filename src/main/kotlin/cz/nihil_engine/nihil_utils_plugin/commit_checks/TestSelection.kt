package cz.nihil_engine.nihil_utils_plugin.commit_checks

import cz.nihil_engine.nihil_utils_plugin.commit_schema.LibraryLocator
import java.io.File

/** A library whose tests a commit has to pass, and the files and directories whose content those tests cover. */
data class LibraryTests(
    /** `NihilEngine::<name>` without the namespace, e.g. Common. */
    val library: String,
    val targets: List<String>,
    val inputs: List<File>,
)

/**
 * Which test targets a commit needs, from the engine tree's layout:
 * - a changed file belongs to the target [LibraryLocator] finds for it: the nearest directory declaring a library,
 *   plugin, tool or app, or the library a platform root's `HAL/`, `PlatformCore/`, `Platform/` or `Tests/Nihil<Name>`
 *   directory belongs to;
 * - its tests live in `src/tests/Nihil<Name>` and build the `NihilTest<Name>` target, or `NihilTest<Name>_<variant>`
 *   when one test directory builds several executables (RDG_vulkan, RDG_d3d12);
 * - a target without tests of its own (MatSys.Slang) is tested by the nearest library enclosing it that has some (MatSys),
 *   unless the toml names its targets, an empty list included;
 * - anything else under `src/tests` (LoggerStartup.cpp, TestUtils) is shared by every test executable.
 */
object TestSelection {

    const val TARGET_PREFIX = "NihilTest"
    private const val TESTS_DIR = "src/tests"

    /**
     * [changedFiles] are absolute paths of files the commit adds, modifies or deletes.
     * [availableTargets] are the test targets the test profile's build tree defines.
     * [overrides] replace the naming convention for a library; an empty list means the library has no tests.
     */
    fun select(
        root: File,
        changedFiles: Collection<File>,
        availableTargets: Collection<String>,
        overrides: Map<String, List<String>>,
    ): List<LibraryTests> {
        val touched = librariesTouched(root, changedFiles)
        val libraries = if (touched.allTests) allTestedLibraries(availableTargets, overrides) else touched.libraries
        val tested = libraries.mapNotNull { library ->
            (listOf(library) + touched.enclosing[library].orEmpty())
                .firstOrNull { it in overrides || targetsFor(it, availableTargets, overrides).isNotEmpty() }
        }.toSortedSet()
        return tested.mapNotNull { library ->
            val targets = targetsFor(library, availableTargets, overrides)
            if (targets.isEmpty()) return@mapNotNull null
            LibraryTests(library, targets, inputs(root, library, touched.libraryDirs[library]))
        }
    }

    /**
     * Each selected target once, in selection order, with the inputs of every library that lists it (sorted, no
     * duplicates): a target two libraries share is built and run once, and its cached pass has to cover both.
     */
    fun inputsByTarget(selection: List<LibraryTests>): Map<String, List<File>> {
        val inputs = LinkedHashMap<String, MutableSet<File>>()
        for (library in selection) {
            for (target in library.targets) inputs.getOrPut(target) { HashSet() } += library.inputs
        }
        return inputs.mapValues { (_, files) -> files.sortedBy { it.path } }
    }

    data class Touched(
        /** The nearest owner of each changed file. */
        val libraries: Set<String>,
        /** The directory each library was found in, from walking up from a changed file. */
        val libraryDirs: Map<String, File>,
        /** The libraries enclosing each of [libraries], nearest first: what tests it when it has no tests of its own. */
        val enclosing: Map<String, List<String>>,
        /** A shared test file changed, so every test executable is affected. */
        val allTests: Boolean,
    )

    fun librariesTouched(root: File, changedFiles: Collection<File>): Touched {
        val top = root.canonicalFile
        val tests = File(top, TESTS_DIR)
        val locator = LibraryLocator(top)
        val libraries = sortedSetOf<String>()
        val dirs = HashMap<String, File>()
        val enclosing = HashMap<String, List<String>>()
        var allTests = false

        for (file in changedFiles.map { it.canonicalFile }) {
            if (!file.startsWith(top)) continue
            if (file.startsWith(tests)) {
                val first = file.relativeTo(tests).invariantSeparatorsPath.substringBefore('/')
                // A file directly in src/tests has no directory part: it's shared, like TestUtils
                val isLibraryTestDir = first != file.name && first.startsWith("Nihil") && first != "Nihil"
                if (isLibraryTestDir) libraries += first.removePrefix("Nihil") else allTests = true
                continue
            }
            val owners = locator.ownersOf(file.relativeTo(top).invariantSeparatorsPath)
            val nearest = owners.firstOrNull() ?: continue
            libraries += nearest.libraries
            for (owner in owners) owner.dir?.let { dir -> owner.libraries.forEach { dirs.putIfAbsent(it, dir) } }
            val outer = owners.drop(1).flatMap { it.libraries.sorted() }
            nearest.libraries.forEach { enclosing.putIfAbsent(it, outer) }
        }
        return Touched(libraries, dirs, enclosing, allTests)
    }

    fun targetsFor(library: String, availableTargets: Collection<String>, overrides: Map<String, List<String>>): List<String> {
        overrides[library]?.let { return it }
        val exact = "$TARGET_PREFIX$library"
        return availableTargets.filter { it == exact || it.startsWith(exact + "_") }.sorted()
    }

    /** Library of a test target by convention, e.g. NihilTestRDG_vulkan -> RDG. */
    fun libraryOf(target: String, overrides: Map<String, List<String>>): String? {
        overrides.entries.firstOrNull { target in it.value }?.let { return it.key }
        if (!target.startsWith(TARGET_PREFIX)) return null
        return target.removePrefix(TARGET_PREFIX).substringBefore('_').takeIf { it.isNotEmpty() }
    }

    private fun allTestedLibraries(availableTargets: Collection<String>, overrides: Map<String, List<String>>): Set<String> =
        (availableTargets.mapNotNull { libraryOf(it, overrides) } + overrides.filterValues { it.isNotEmpty() }.keys).toSet()

    /**
     * What a cached pass depends on: the library's own directory, its test directory, its platform-layer and platform
     * test directories, and the shared test files. [knownDir] comes from the changed files; without it (only tests or
     * platform files changed) the tree is searched for the library.
     */
    private fun inputs(root: File, library: String, knownDir: File?): List<File> {
        val tests = File(root, TESTS_DIR)
        val libraryDir = knownDir ?: findLibraryDir(root, library)
        val shared = tests.listFiles { f -> f.isFile || f.name == "TestUtils" }?.sortedBy { it.name }.orEmpty()
        return (listOfNotNull(libraryDir, File(tests, "Nihil$library").takeIf { it.isDirectory }) +
            LibraryLocator.platformDirsOf(root, library) + shared)
            .map { it.canonicalFile }.distinct()
    }

    private fun findLibraryDir(root: File, library: String): File? =
        File(root, "src").walkTopDown()
            .onEnter { it.name != "tests" && it.name != "third_party" && !it.name.startsWith(".") && !it.name.startsWith("cmake-build") }
            .filter { it.isFile && it.name == "CMakeLists.txt" }
            .firstOrNull { library in LibraryLocator.targetNamesIn(it.readText()) }
            ?.parentFile
}
