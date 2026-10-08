package cz.nihil_engine.nihil_utils_plugin.commit_schema

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.openapi.vcs.checkin.CheckinHandlerFactory
import com.intellij.openapi.vcs.checkin.CommitCheck
import com.intellij.openapi.vcs.checkin.CommitInfo
import com.intellij.openapi.vcs.checkin.CommitProblem
import cz.nihil_engine.nihil_utils_plugin.commit_checks.CommitTrailers
import cz.nihil_engine.nihil_utils_plugin.project.NihilFeature
import cz.nihil_engine.nihil_utils_plugin.project.NihilProjectConfigService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class CommitSchemaCheckinHandlerFactory : CheckinHandlerFactory() {
    override fun createHandler(panel: CheckinProjectPanel, commitContext: CommitContext): CheckinHandler =
        CommitSchemaCheckinHandler(panel)
}

/**
 * The commit-time gate for the message format: adds `Commit-Schema:` when it's missing, then checks the message
 * against the schema and the commit's files. Registered after the test check (both run LATE, one at a time in
 * registration order) so it sees the `Tested: unit` lines that check writes.
 */
class CommitSchemaCheckinHandler(private val panel: CheckinProjectPanel) : CheckinHandler(), CommitCheck {

    private val project: Project = panel.project

    override fun getExecutionOrder() = CommitCheck.ExecutionOrder.LATE

    override fun isEnabled() = NihilProjectConfigService.isEnabled(project, NihilFeature.COMMIT_SCHEMA)

    // Reads files, not the indexes
    override fun isDumbAware() = true

    override suspend fun runCheck(commitInfo: CommitInfo): CommitProblem? {
        val service = CommitSchemaService.getInstance(project)
        val loaded = withContext(Dispatchers.IO) { service.current() }
        val schema = loaded.schema
            ?: return TextProblem("Commit schema: ${loaded.problems.joinToString("; ")}. Check [commit_schema] path in .idea/nihil_plugin.toml.")

        val message = withContext(Dispatchers.EDT) {
            val current = panel.commitMessage
            val subject = CommitMessage(current).subject
            if (subject == null || CommitMessage.isGitGenerated(subject.text)) return@withContext current
            CommitTrailers.withSchemaLine(current, schema.version).also { if (it != current.trimEnd()) panel.setCommitMessage(it) }
        }

        val root = service.root
        val paths = commitInfo.committedChanges
            .flatMap { listOfNotNull(it.beforeRevision?.file, it.afterRevision?.file) }
            .mapNotNull { relativePath(root, it.ioFile) }.distinct()
        val problems = withContext(Dispatchers.IO) {
            val locator = LibraryLocator(root)
            MessageRules.check(message, schema, loaded.libraryScopes) + ChangeRules.check(message, schema, paths, locator::librariesOf)
        }
        if (problems.isEmpty()) return null
        return TextProblem("Commit message: " + problems.sortedBy { it.severity }.joinToString("; ") { it.message })
    }

    private class TextProblem(override val text: String) : CommitProblem

    companion object {
        /** [file] relative to [root] with `/` separators, or null when it's outside. */
        fun relativePath(root: File, file: File): String? {
            val relative = file.canonicalFile.relativeToOrNull(root.canonicalFile) ?: return null
            return relative.invariantSeparatorsPath.takeIf { it.isNotEmpty() && !it.startsWith("..") }
        }
    }
}
