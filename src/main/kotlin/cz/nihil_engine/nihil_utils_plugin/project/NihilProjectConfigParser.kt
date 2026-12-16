package cz.nihil_engine.nihil_utils_plugin.project

import cz.nihil_engine.nihil_utils_plugin.util.SimpleToml
import java.io.File

/**
 * Reads `.idea/nihil_plugin.toml`:
 *
 * ```
 * [features]
 * build_target_selector = true
 * tool_buttons = true
 * args_popup = true
 * assert_menu = true
 * engine_root_exclusion = true
 *
 * [build_selector]
 * axes = ["variant", "target"]      # combos in front of the run configuration, in order (at most 4)
 * vendor = "nihil-engine.cz"        # vendor key of a configure preset's metadata block
 * exclude = ["test-windows-ext"]    # preset name globs kept off the grid
 *
 * [build_selector.labels]
 * variant = "Configuration"
 *
 * [build_selector.defaults]         # an axis value for presets that don't set it
 * target = "Game"
 *
 * [build_selector.cache_variables]  # an axis read from a CMake cache variable when the vendor block doesn't set it
 * target = "NIHIL_BUILD_TARGET"
 *
 * [platforms.PC]                    # table order = combo order
 * label = "PC"
 * os = "host"
 *
 * [platforms.SteamDeck]
 * label = "Steam Deck"
 * os = "Linux"
 * debug_profile = "Steam Deck"
 * run = ["python3", "${PROJECT_DIR}/.claude/scripts/deck.py", "ide-run", "--exe", "${EXE}", "--"]
 *
 * [platforms.SteamDeck.only]
 * target = ["Game"]
 *
 * [commit_tests]
 * profile = "Test (release)"
 *
 * [commit_tests.targets]   # overrides the NihilTest<Name> convention per library
 * RDG = ["NihilTestRDG_vulkan"]
 *
 * [commit_schema]
 * path = "tools/commit-schema/schema.toml"   # from the project root
 *
 * [cvars]
 * port = 8344                # the app's console control server
 * poll_interval_ms = 2000
 * ```
 */
object NihilProjectConfigParser {

    fun parse(file: File): NihilProjectConfig {
        if (!file.exists()) return NihilProjectConfig.ABSENT
        return fromTables(SimpleToml.parseFile(file))
    }

    fun fromTables(tables: Map<String, Map<String, Any>>): NihilProjectConfig {
        val problems = mutableListOf<String>()

        val featureTable = tables["features"].orEmpty()
        val features = NihilFeature.entries.filter { featureTable[it.key] == true }.toSet()
        val knownKeys = NihilFeature.entries.map { it.key }.toSet()
        for ((key, value) in featureTable) {
            if (key !in knownKeys) problems += "[features] $key: unknown feature"
            else if (value !is Boolean) problems += "[features] $key: expected true or false"
        }

        if ("build_targets" in tables) {
            problems += "[build_targets] is no longer read: the build selector is configured by [build_selector] and " +
                "[platforms.*] (see PLUGIN_FEATURES.md)"
        }
        val buildSelector = parseBuildSelector(tables, problems)

        val ct = tables["commit_tests"].orEmpty()
        val testProfile = (ct["profile"] as? String)?.takeIf { it.isNotBlank() } ?: CommitTestsConfig().profile
        val testTargets = tables["commit_tests.targets"].orEmpty().mapNotNull { (library, value) ->
            val list = value as? List<*>
            if (list == null) {
                problems += "[commit_tests.targets] $library: expected an array of target names"
                null
            } else {
                library to list.map { it.toString() }.filter { it.isNotBlank() }
            }
        }.toMap()

        val schemaPath = (tables["commit_schema"].orEmpty()["path"] as? String)?.takeIf { it.isNotBlank() } ?: CommitSchemaConfig().path

        val cvarDefaults = CVarsConfig()
        val cv = tables["cvars"].orEmpty()
        fun intIn(key: String, range: IntRange, default: Int): Int {
            val raw = cv[key] ?: return default
            val value = raw.toString().replace("_", "").toIntOrNull()
            if (value == null || value !in range) {
                problems += "[cvars] $key: expected a number in ${range.first}..${range.last}; using $default"
                return default
            }
            return value
        }
        val cvars = CVarsConfig(
            port = intIn("port", 1..65535, cvarDefaults.port),
            pollIntervalMs = intIn("poll_interval_ms", 250..60_000, cvarDefaults.pollIntervalMs),
        )

        return NihilProjectConfig(
            present = true,
            features = features,
            buildSelector = buildSelector,
            commitTests = CommitTestsConfig(testProfile, testTargets),
            commitSchema = CommitSchemaConfig(schemaPath),
            cvars = cvars,
            problems = problems,
        )
    }

    private const val SELECTOR = "build_selector"
    private const val PLATFORMS = "platforms"
    private val SELECTOR_KEYS = setOf("axes", "vendor", "exclude")
    private val PLATFORM_KEYS = setOf("label", "os", "debug_profile", "run")

    private fun parseBuildSelector(tables: Map<String, Map<String, Any>>, problems: MutableList<String>): BuildSelectorConfig {
        val defaults = BuildSelectorConfig()
        val selector = tables[SELECTOR].orEmpty()
        for (key in selector.keys - SELECTOR_KEYS) problems += "[$SELECTOR] $key: unknown key"

        fun stringList(table: String, key: String, value: Any?): List<String>? {
            if (value == null) return null
            val list = value as? List<*>
            if (list == null) {
                problems += "[$table] $key: expected an array of strings"
                return null
            }
            return list.map { it.toString().trim() }.filter { it.isNotEmpty() }
        }

        fun stringMap(table: String): Map<String, String>? {
            val raw = tables[table] ?: return null
            return raw.mapNotNull { (key, value) ->
                val text = value as? String
                if (text.isNullOrBlank()) {
                    problems += "[$table] $key: expected a string"
                    null
                } else {
                    key to text.trim()
                }
            }.toMap()
        }

        var axes = stringList(SELECTOR, "axes", selector["axes"])?.distinct()?.takeIf { it.isNotEmpty() } ?: defaults.axes
        if ("os" in axes) {
            problems += "[$SELECTOR] axes: \"os\" is the preset's OS, which the Platform combo picks; not an axis"
            axes = axes - "os"
        }
        if (axes.size > BuildSelectorConfig.MAX_AXES) {
            problems += "[$SELECTOR] axes: at most ${BuildSelectorConfig.MAX_AXES}; using the first ${BuildSelectorConfig.MAX_AXES}"
            axes = axes.take(BuildSelectorConfig.MAX_AXES)
        }
        val vendor = (selector["vendor"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: defaults.vendor

        val platforms = parsePlatforms(tables, problems, ::stringList)

        return BuildSelectorConfig(
            axes = axes,
            vendor = vendor,
            exclude = stringList(SELECTOR, "exclude", selector["exclude"]) ?: defaults.exclude,
            labels = stringMap("$SELECTOR.labels") ?: defaults.labels,
            defaults = stringMap("$SELECTOR.defaults") ?: defaults.defaults,
            cacheVariables = stringMap("$SELECTOR.cache_variables") ?: defaults.cacheVariables,
            platforms = platforms.ifEmpty { defaults.platforms },
        )
    }

    private fun parsePlatforms(
        tables: Map<String, Map<String, Any>>,
        problems: MutableList<String>,
        stringList: (String, String, Any?) -> List<String>?,
    ): List<PlatformConfig> {
        val platforms = mutableListOf<PlatformConfig>()
        for ((name, table) in tables) {
            val parts = name.split('.')
            if (parts.first() != PLATFORMS) continue
            if (parts.size == 3 && parts[2] == "only") {
                if ("$PLATFORMS.${parts[1]}" !in tables) problems += "[$name]: no [$PLATFORMS.${parts[1]}] table"
                continue
            }
            if (parts.size != 2 || parts[1].isBlank()) {
                problems += "[$name]: expected [$PLATFORMS.<id>] or [$PLATFORMS.<id>.only]"
                continue
            }
            val id = parts[1]
            for (key in table.keys - PLATFORM_KEYS) problems += "[$name] $key: unknown key"
            val only = tables["$name.only"].orEmpty().mapNotNull { (axis, value) ->
                stringList("$name.only", axis, value)?.let { axis to it }
            }.toMap()
            platforms += PlatformConfig(
                id = id,
                label = (table["label"] as? String)?.takeIf { it.isNotBlank() } ?: id,
                os = (table["os"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: PlatformConfig.HOST,
                debugProfile = (table["debug_profile"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                run = stringList(name, "run", table["run"]).orEmpty(),
                only = only,
            )
        }
        return platforms
    }
}
