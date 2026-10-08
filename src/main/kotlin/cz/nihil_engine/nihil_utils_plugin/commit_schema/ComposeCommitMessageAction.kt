package cz.nihil_engine.nihil_utils_plugin.commit_schema

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.InclusionListener
import com.intellij.util.Alarm
import com.intellij.vcs.commit.CommitWorkflowUi
import cz.nihil_engine.nihil_utils_plugin.project.NihilFeature
import cz.nihil_engine.nihil_utils_plugin.project.NihilProjectConfigService
import java.io.File

/**
 * "Compose Commit Message" in the commit message toolbar: opens [CommitComposerPanel] on the current message,
 * pre-filled from the files included in the commit, and writes the result back to the message box. The box itself
 * stays as it is, so composing is optional for any commit.
 */
class ComposeCommitMessageAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null &&
            NihilProjectConfigService.isEnabled(project, NihilFeature.COMMIT_SCHEMA) &&
            (e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) != null || e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL) != null)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val workflow = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)
        val control = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL)
        val text = workflow?.commitMessageUi?.text ?: e.getData(VcsDataKeys.COMMIT_MESSAGE_DOCUMENT)?.text.orEmpty()
        val setText: (String) -> Unit = { message -> workflow?.commitMessageUi?.setText(message) ?: control?.setCommitMessage(message) }

        val service = CommitSchemaService.getInstance(project)

        // The schema and the library walk read files: once per open, under a progress bar on first use
        val files = includedFiles(workflow)
        val context = ProgressManager.getInstance().runProcessWithProgressSynchronously<ComposerContext?, RuntimeException>(
            { buildContext(project, files) },
            "Reading the commit schema",
            true,
            project,
        )
        if (context == null) {
            val problems = service.current().problems.joinToString("\n")
            Messages.showErrorDialog(project, "The commit schema can't be read:\n$problems\n\nCheck [commit_schema] path in .idea/nihil_plugin.toml.", "Compose Commit Message")
            return
        }

        var popup: JBPopup? = null
        // closeOk goes through the cancel callback too; an applied message must close without asking
        var applied = false
        val panel = CommitComposerPanel(context, ComposedMessage.parse(text)) { message ->
            setText(message)
            applied = true
            popup?.closeOk(null)
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.preferredFocus)
            .setTitle("Compose Commit Message")
            .setProject(project)
            .setResizable(true)
            .setMovable(true)
            .setRequestFocus(true)
            .setFocusable(true)
            .setCancelOnClickOutside(false)
            .setCancelOnWindowDeactivation(false)
            .setCancelKeyEnabled(true)
            .setDimensionServiceKey(project, "Nihil.CommitComposer", true)
            // Escape or the close button on an edited form asks first, so a long draft isn't lost by accident
            .setCancelCallback {
                applied || !panel.isModified || Messages.showYesNoDialog(
                    project, "Discard the composed message?", "Compose Commit Message", "Discard", "Keep Editing", null,
                ) == Messages.YES
            }
            .createPopup()
        popup.showCenteredInCurrentWindow(project)

        // Follow the commit's file selection while the form is open. The files are read on the EDT, where the commit
        // UI lives; the libraries off it. A burst of changes (a directory ticked) is one update.
        if (workflow != null) {
            val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, popup)
            val modality = ModalityState.stateForComponent(panel)
            workflow.addInclusionListener(object : InclusionListener {
                override fun inclusionChanged() {
                    val changed = includedFiles(workflow)
                    alarm.cancelAllRequests()
                    alarm.addRequest({
                        val updated = buildContext(project, changed) ?: return@addRequest
                        ApplicationManager.getApplication().invokeLater({ panel.updateContext(updated) }, modality) { popup.isDisposed }
                    }, INCLUSION_DELAY_MS)
                }
            }, popup)
        }
    }

    private fun includedFiles(workflow: CommitWorkflowUi?): List<File> = workflow?.let { ui ->
        ui.getIncludedChanges().flatMap { listOfNotNull(it.beforeRevision?.file, it.afterRevision?.file) }.map { it.ioFile } +
            ui.getIncludedUnversionedFiles().map { it.ioFile }
    }.orEmpty()

    /** The schema, and what the included [files] say about the message; null when the schema can't be read. */
    private fun buildContext(project: Project, files: List<File>): ComposerContext? {
        val service = CommitSchemaService.getInstance(project)
        val loaded = service.current()
        val schema = loaded.schema ?: return null
        val root = service.root
        val paths = files.mapNotNull { CommitSchemaCheckinHandler.relativePath(root, it) }.distinct().sorted()
        val locator = LibraryLocator(root)
        val libraries = paths.associateWith(locator::librariesOf)
        val librariesOf: (String) -> Set<String> = { libraries[it].orEmpty() }
        return ComposerContext(
            schema = schema,
            libraryScopes = loaded.libraryScopes,
            hints = ComposerHints(schema, loaded.libraryScopes, paths, librariesOf),
            librariesOf = librariesOf,
            commitTestsEnabled = NihilProjectConfigService.isEnabled(project, NihilFeature.COMMIT_TESTS),
        )
    }

    private companion object {
        const val INCLUSION_DELAY_MS = 300
    }
}
