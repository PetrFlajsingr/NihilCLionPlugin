package cz.nihil_engine.nihil_utils_plugin.commit_schema

import cz.nihil_engine.nihil_utils_plugin.util.TomlTree
import java.io.File

/**
 * The vocabulary commit messages are checked against: `tools/commit-schema/schema.toml`, which the plugin, the
 * `commit-msg` hook and the changelog generator all read. The grammar itself is fixed in code ([MessageRules]);
 * [version] names that grammar and is what every message's `Commit-Schema:` trailer must say.
 */
data class CommitSchema(
    val version: Int,
    val types: Map<String, CommitType>,
    /** Lowercased library scopes listed in the schema, or null when they come from the repo's `nihil_library` declarations. */
    val listedLibraries: List<String>?,
    /** Old scope name -> the scope it was renamed to; old names stay valid so history keeps its attribution. */
    val aliases: Map<String, String>,
    /** Scope -> gitignore-style patterns, for files no library owns (tools, docs, a game's data). */
    val pathScopes: Map<String, List<PathGlob>>,
    val backends: Map<String, Backend>,
    val sharedGpu: SharedGpu,
    val kinds: Map<String, TestedKind>,
    /** A commit that changes a file matching one of these needs a `Tested:` line. */
    val requiredFor: List<PathGlob>,
) {
    /** Every scope a message may name, given the repo's library scopes when the schema doesn't list them. */
    fun knownScopes(cmakeLibraries: Collection<String>): Set<String> =
        (listedLibraries ?: cmakeLibraries.map { it.lowercase() }).toSet() + pathScopes.keys + aliases.keys

    /** The current name of [scope]: itself, or what an alias renamed it to. */
    fun canonicalScope(scope: String): String = aliases[scope] ?: scope
}

data class CommitType(val title: String, val changelog: Boolean)

data class Backend(
    /** CMake library names (`RHI.Vulkan`) whose changes touch this backend. */
    val libraries: List<String>,
    /** Suffix of this backend's test executables, e.g. `_vulkan` in `NihilTestRDG_vulkan`. */
    val testSuffix: String?,
)

/** Code shared by every backend: a change here touches all of them. */
data class SharedGpu(val libraries: List<String>, val paths: List<PathGlob>)

data class TestedKind(
    /** Lines of this kind must name every backend the commit touches. */
    val backendCoverage: Boolean = false,
    /** Lines of this kind must say why, e.g. `Tested: none docs only`. */
    val requiresReason: Boolean = false,
    /** A trailer that must accompany lines of this kind, e.g. `Perf` for `perf`. */
    val requiresTrailer: String? = null,
)

/**
 * Reads a schema file. `extends = "<path from the repo root>"` names a base schema whose tables this one merges into
 * key by key; arrays and plain values replace the base's. A game extends `engine/tools/commit-schema/schema.toml`.
 */
object CommitSchemaLoader {

    const val DEFAULT_PATH = "tools/commit-schema/schema.toml"
    private const val MAX_EXTENDS = 8

    class Result(
        val schema: CommitSchema?,
        val problems: List<String>,
        /** Every file read, the extended ones included: the schema is stale once one of them changes. */
        val files: List<File>,
    )

    fun load(file: File, repoRoot: File): Result {
        val problems = mutableListOf<String>()
        val files = mutableListOf<File>()
        val tree = readWithBases(file, repoRoot, files, problems) ?: return Result(null, problems, files)
        return Result(fromTree(tree, problems), problems, files)
    }

    /** A schema without `extends`, e.g. the test corpus's; throws with every problem when it isn't valid. */
    fun parse(text: String): CommitSchema {
        val problems = mutableListOf<String>()
        return fromTree(readToml(text), problems) ?: throw IllegalArgumentException(problems.joinToString("; "))
    }

    private fun readWithBases(file: File, repoRoot: File, files: MutableList<File>, problems: MutableList<String>): Map<String, Any?>? {
        val chain = mutableListOf<Map<String, Any?>>()
        var current = file
        while (true) {
            if (files.any { it.canonicalPath == current.canonicalPath }) {
                problems += "${current.path}: extends forms a cycle"
                return null
            }
            if (files.size == MAX_EXTENDS) {
                problems += "${file.path}: more than $MAX_EXTENDS schemas extend each other"
                return null
            }
            files += current
            if (!current.isFile) {
                problems += "${current.path} doesn't exist"
                return null
            }
            val tree = try {
                readToml(current.readText())
            } catch (e: Exception) {
                problems += "${current.path}: ${e.message?.lineSequence()?.firstOrNull() ?: "unreadable TOML"}"
                return null
            }
            chain += tree
            val base = tree["extends"] ?: break
            if (base !is String || base.isBlank()) {
                problems += "${current.path}: extends must be a path from the repo root"
                return null
            }
            current = File(repoRoot, base)
        }
        // The most basic schema first, each extending one merged over it
        return chain.asReversed().reduce { base, override -> merge(base, override) }
    }

    private fun readToml(text: String): Map<String, Any?> = TomlTree.parse(text)

    @Suppress("UNCHECKED_CAST")
    internal fun merge(base: Map<String, Any?>, override: Map<String, Any?>): Map<String, Any?> {
        val merged = LinkedHashMap(base)
        for ((key, value) in override) {
            val old = merged[key]
            merged[key] = if (old is Map<*, *> && value is Map<*, *>) merge(old as Map<String, Any?>, value as Map<String, Any?>) else value
        }
        merged.remove("extends")
        return merged
    }

    private fun fromTree(tree: Map<String, Any?>, problems: MutableList<String>): CommitSchema? {
        fun table(value: Any?, where: String): Map<String, Any?> {
            if (value == null) return emptyMap()
            @Suppress("UNCHECKED_CAST")
            return value as? Map<String, Any?> ?: emptyMap<String, Any?>().also { problems += "$where: expected a table" }
        }
        fun strings(value: Any?, where: String): List<String> {
            if (value == null) return emptyList()
            val list = value as? List<*>
            if (list == null || list.any { it !is String }) {
                problems += "$where: expected an array of strings"
                return emptyList()
            }
            return list.map { it as String }
        }
        fun globs(value: Any?, where: String) = strings(value, where).map(::PathGlob)

        val version = (tree["version"] as? Number)?.toInt()
        if (version == null) problems += "version: expected a number"

        val types = table(tree["types"], "[types]").mapValues { (name, value) ->
            val type = table(value, "[types] $name")
            CommitType(type["title"] as? String ?: name, type["changelog"] as? Boolean ?: true)
        }
        if (types.isEmpty()) problems += "[types]: no commit types"

        val scopes = table(tree["scopes"], "[scopes]")
        val listedLibraries = when (val libraries = scopes["libraries"]) {
            null, "cmake" -> null
            is List<*> -> strings(libraries, "[scopes] libraries").map { it.lowercase() }
            else -> null.also { problems += "[scopes] libraries: expected \"cmake\" or an array of scope names" }
        }
        val aliases = buildMap {
            for ((scope, old) in table(scopes["aliases"], "[scopes] aliases")) {
                for (name in strings(old, "[scopes] aliases.$scope")) put(name, scope)
            }
        }
        val pathScopes = table(scopes["paths"], "[scopes.paths]").mapValues { (name, value) ->
            globs(table(value, "[scopes.paths] $name")["paths"], "[scopes.paths] $name.paths")
        }

        val backends = table(tree["backends"], "[backends]").mapValues { (name, value) ->
            val backend = table(value, "[backends] $name")
            Backend(strings(backend["libraries"], "[backends] $name.libraries"), backend["test_suffix"] as? String)
        }
        val gpu = table(tree["shared_gpu"], "[shared_gpu]")
        val sharedGpu = SharedGpu(strings(gpu["libraries"], "[shared_gpu] libraries"), globs(gpu["paths"], "[shared_gpu] paths"))

        val tested = table(tree["tested"], "[tested]")
        val kinds = table(tested["kinds"], "[tested.kinds]").mapValues { (name, value) ->
            val kind = table(value, "[tested.kinds] $name")
            TestedKind(
                backendCoverage = kind["backend_coverage"] as? Boolean ?: false,
                requiresReason = kind["requires_reason"] as? Boolean ?: false,
                requiresTrailer = kind["requires_trailer"] as? String,
            )
        }
        if (kinds.isEmpty()) problems += "[tested.kinds]: no test kinds"
        val requiredFor = globs(tested["required_for"], "[tested] required_for")

        if (problems.isNotEmpty() || version == null) return null
        return CommitSchema(
            version = version,
            types = types,
            listedLibraries = listedLibraries,
            aliases = aliases,
            pathScopes = pathScopes,
            backends = backends,
            sharedGpu = sharedGpu,
            kinds = kinds,
            requiredFor = requiredFor,
        )
    }
}
