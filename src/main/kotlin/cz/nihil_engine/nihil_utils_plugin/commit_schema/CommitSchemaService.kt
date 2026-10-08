package cz.nihil_engine.nihil_utils_plugin.commit_schema

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import cz.nihil_engine.nihil_utils_plugin.project.NihilProjectConfigService
import java.io.File

/**
 * The project's commit schema, from `[commit_schema] path` in `.idea/nihil_plugin.toml`. The path is resolved from the
 * project root, never from NIHIL_ENGINE_DIR: a game has its own schema, which extends the engine's through `engine/`.
 *
 * Both are read on demand and cached: the schema until one of its files changes, the repo's library list (the
 * scopes when the schema says `libraries = "cmake"`) for [LIBRARIES_TTL_MS], since the message inspection asks often.
 */
@Service(Service.Level.PROJECT)
class CommitSchemaService(private val project: Project) {

    class Loaded(
        val schema: CommitSchema?,
        /** Why [schema] is null, or problems in the file. */
        val problems: List<String>,
        /** The repo's lowercased `nihil_library` names. */
        val libraryScopes: Set<String>,
    )

    private class Cached(val result: CommitSchemaLoader.Result, val stamps: List<Long>)

    @Volatile private var cached: Cached? = null
    @Volatile private var libraries: Pair<Long, Set<String>>? = null

    val root: File get() = File(project.basePath.orEmpty())

    val schemaFile: File
        get() = File(root, NihilProjectConfigService.getInstance(project).config.commitSchema.path)

    fun current(): Loaded {
        val file = schemaFile
        val hit = cached?.takeIf { c -> c.result.files.firstOrNull() == file && c.result.files.map { it.lastModified() } == c.stamps }
        val result = hit?.result ?: CommitSchemaLoader.load(file, root).also { cached = Cached(it, it.files.map { f -> f.lastModified() }) }
        val scopes = if (result.schema != null && result.schema.listedLibraries == null) libraryScopes() else emptySet()
        return Loaded(result.schema, result.problems, scopes)
    }

    private fun libraryScopes(): Set<String> {
        val now = System.currentTimeMillis()
        libraries?.takeIf { now - it.first < LIBRARIES_TTL_MS }?.let { return it.second }
        return LibraryLocator.allLibraries(root).map { it.lowercase() }.toSet().also { libraries = now to it }
    }

    companion object {
        private const val LIBRARIES_TTL_MS = 30_000L

        fun getInstance(project: Project): CommitSchemaService = project.getService(CommitSchemaService::class.java)
    }
}
