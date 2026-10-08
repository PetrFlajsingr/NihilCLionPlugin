package cz.nihil_engine.nihil_utils_plugin.commit_schema

import com.intellij.codeHighlighting.HighlightDisplayLevel
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.intellij.vcs.commit.message.BaseCommitMessageInspection
import cz.nihil_engine.nihil_utils_plugin.project.NihilFeature
import cz.nihil_engine.nihil_utils_plugin.project.NihilProjectConfigService

/**
 * Live warnings in the commit message editor for what the `commit-msg` hook would reject: an unknown type, scope,
 * kind or backend, `Tested: none` without a reason, a subject over 256 characters, a malformed trailer.
 *
 * It sees the message alone, so the rules that need the commit's files wait for [CommitSchemaCheckinHandler], and a
 * missing `Commit-Schema:` isn't reported because that check adds it.
 */
class CommitSchemaInspection : BaseCommitMessageInspection() {

    override fun getDisplayName() = "Nihil commit schema"

    override fun getShortName() = "NihilCommitSchema"

    override fun isEnabledByDefault() = true

    override fun getDefaultLevel(): HighlightDisplayLevel = HighlightDisplayLevel.WARNING

    override fun getStaticDescription() =
        "Checks the commit message against the NihilEngine commit schema (<code>[commit_schema] path</code> in .idea/nihil_plugin.toml)."

    override fun checkFile(file: PsiFile, document: Document, manager: InspectionManager, isOnTheFly: Boolean): Array<ProblemDescriptor>? {
        val project = file.project
        if (!NihilProjectConfigService.isEnabled(project, NihilFeature.COMMIT_SCHEMA)) return null
        val loaded = CommitSchemaService.getInstance(project).current()
        val schema = loaded.schema ?: return null
        val text = document.text
        return MessageRules.check(text, schema, loaded.libraryScopes)
            .filter { it.code != "missing-schema" }
            .map { problem ->
                val start = problem.range.first.coerceIn(0, text.length)
                val end = (problem.range.last + 1).coerceIn(start, text.length)
                manager.createProblemDescriptor(file, TextRange(start, end), problem.message, ProblemHighlightType.GENERIC_ERROR_OR_WARNING, isOnTheFly)
            }
            .toTypedArray()
    }
}
