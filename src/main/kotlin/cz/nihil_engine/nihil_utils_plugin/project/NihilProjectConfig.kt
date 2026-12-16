package cz.nihil_engine.nihil_utils_plugin.project

/** A plugin feature a project opts into through `.idea/nihil_plugin.toml`. */
enum class NihilFeature(val key: String) {
    BUILD_TARGET_SELECTOR("build_target_selector"),
    TOOL_BUTTONS("tool_buttons"),
    ARGS_POPUP("args_popup"),
    ASSERT_MENU("assert_menu"),
    /** Links for assert IDs, files and stack frames in run/debug console output. */
    CONSOLE_LINKS("console_links"),
    /** "Ignore assert" when the debugger stops on a NihilEngine assert break. */
    ASSERT_BREAK_IGNORE("assert_break_ignore"),
    /** Gutter markers and a tool window for asserts listed in the program's ignored_asserts.txt files. */
    IGNORED_ASSERTS("ignored_asserts"),
    /** File | New > Nihil Library, App or Tool, from the templates in .idea/nihil_templates. */
    NEW_MODULE("new_module"),
    /** Commit check: build and run the tests of every library the commit touches. */
    COMMIT_TESTS("commit_tests"),
    /** Commit check: block assert IDs that the commit duplicates. */
    COMMIT_ASSERT_IDS("commit_assert_ids"),
    /** Commit message format: live warnings while typing, and a commit check against the schema file. */
    COMMIT_SCHEMA("commit_schema"),
    /** Inlays at NIHIL_IS_ENABLED(X) with X's value in every build type, and a flag matrix tool window. */
    FEATURE_FLAGS("feature_flags"),
    /** Console variable index and navigation, plus live values from a running app's console control server. */
    CVARS("cvars"),
    /** Excludes engine/ while the selected profile's NIHIL_ENGINE_DIR is a linked checkout, and disabled profiles' build dirs. */
    ENGINE_ROOT_EXCLUSION("engine_root_exclusion"),
    /** Before your build or run, asks whether to go on when an agent holds what it uses (the engine's machine-wide leases). */
    AGENT_LEASES("agent_leases"),
}

/**
 * A Platform combo entry: where the build runs. It picks the CMake profiles built for its OS, and may change what
 * Debug (a CLion debug profile) and Run (a wrapper around the program) do.
 */
data class PlatformConfig(
    /** The `[platforms.<id>]` table name; what workspace.xml remembers. */
    val id: String,
    val label: String = id,
    /** The OS its profiles build for: [HOST] (the IDE's own) or an OS name (`Windows`, `Linux`). */
    val os: String = HOST,
    /** CLion debug profile made current while this platform is selected; null restores the one used before. */
    val debugProfile: String? = null,
    /** Run wraps the program in this command: `${EXE}` is the program, `${PROJECT_DIR}` the project. Empty: unwrapped. */
    val run: List<String> = emptyList(),
    /** Axis -> the values this platform offers; an axis not listed is unrestricted. */
    val only: Map<String, List<String>> = emptyMap(),
) {
    val buildsForHost: Boolean get() = os.equals(HOST, ignoreCase = true)

    fun allows(values: Map<String, String>): Boolean =
        only.all { (axis, allowed) -> values[axis]?.let { v -> allowed.any { it.equals(v, ignoreCase = true) } } ?: true }

    companion object {
        const val HOST = "host"
    }
}

/**
 * The run toolbar's build selector: one combo per axis in front of the run configuration, a Platform combo after it.
 * A CMake profile's axis values come from its configure preset's `vendor.<vendor>` block (inheritance resolved),
 * else from [cacheVariables], else from [defaults].
 */
data class BuildSelectorConfig(
    val axes: List<String> = listOf("variant", "target"),
    /** Vendor key of the preset metadata block. */
    val vendor: String = "nihil-engine.cz",
    /** Preset or profile name globs (`*`, `?`) kept off the grid; they stay selectable under "Other profiles". */
    val exclude: List<String> = emptyList(),
    val labels: Map<String, String> = emptyMap(),
    val defaults: Map<String, String> = mapOf("target" to "Game"),
    /** Axis -> CMake cache variable it is read from when the vendor block doesn't set it. */
    val cacheVariables: Map<String, String> = mapOf("target" to "NIHIL_BUILD_TARGET"),
    /** In combo order; never empty. */
    val platforms: List<PlatformConfig> = listOf(PlatformConfig("PC")),
) {
    fun label(axis: String): String = labels[axis] ?: axis.replaceFirstChar { it.uppercase() }

    fun platform(id: String?): PlatformConfig? = platforms.firstOrNull { it.id == id }

    fun isExcluded(name: String): Boolean = exclude.any { globRegex(it).matches(name) }

    companion object {
        /** The toolbar has this many axis slots. */
        const val MAX_AXES = 4

        private fun globRegex(glob: String): Regex =
            Regex(glob.split("*").joinToString(".*") { part -> part.split("?").joinToString(".") { Regex.escape(it) } })
    }
}

data class CommitTestsConfig(
    /** CMake profile the tests are built and run with: its name, or a preset profile's display name. */
    val profile: String = "Test (release)",
    /** Library name -> test targets, replacing the `NihilTest<Name>` convention for that library. */
    val targets: Map<String, List<String>> = emptyMap(),
)

data class CommitSchemaConfig(
    /** The schema file, relative to the project root. */
    val path: String = "tools/commit-schema/schema.toml",
)

data class CVarsConfig(
    /** TCP port of the app's console control server (`AppConfig::consoleControlPort`). */
    val port: Int = 8344,
    /** How often live values are re-listed while connected and shown; the server doesn't push changes. */
    val pollIntervalMs: Int = 2000,
)

data class NihilProjectConfig(
    /** False when `.idea/nihil_plugin.toml` doesn't exist; every feature is then off. */
    val present: Boolean,
    val features: Set<NihilFeature>,
    val buildSelector: BuildSelectorConfig = BuildSelectorConfig(),
    val commitTests: CommitTestsConfig = CommitTestsConfig(),
    val commitSchema: CommitSchemaConfig = CommitSchemaConfig(),
    val cvars: CVarsConfig = CVarsConfig(),
    /** Problems found while reading the file, shown to the user where the feature is used. */
    val problems: List<String> = emptyList(),
) {
    fun isEnabled(feature: NihilFeature): Boolean = feature in features

    companion object {
        val ABSENT = NihilProjectConfig(present = false, features = emptySet())
    }
}
