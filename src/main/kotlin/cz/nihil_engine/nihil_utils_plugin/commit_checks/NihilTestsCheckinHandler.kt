package cz.nihil_engine.nihil_utils_plugin.commit_checks

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.openapi.vcs.checkin.CheckinHandlerFactory
import com.intellij.openapi.vcs.checkin.CommitCheck
import com.intellij.openapi.vcs.checkin.CommitInfo
import com.intellij.openapi.vcs.checkin.CommitProblem
import com.intellij.openapi.vcs.checkin.CommitProblemWithDetails
import com.intellij.openapi.vcs.ui.RefreshableOnComponent
import com.intellij.ui.components.JBCheckBox
import cz.nihil_engine.nihil_utils_plugin.commit_schema.CommitMessage
import cz.nihil_engine.nihil_utils_plugin.commit_schema.CommitSchemaService
import cz.nihil_engine.nihil_utils_plugin.project.NihilFeature
import cz.nihil_engine.nihil_utils_plugin.project.NihilProjectConfigService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.swing.JComponent

class NihilTestsCheckinHandlerFactory : CheckinHandlerFactory() {
    override fun createHandler(panel: CheckinProjectPanel, commitContext: CommitContext): CheckinHandler =
        NihilTestsCheckinHandler(panel)
}

/**
 * Builds and runs the test executables of every library the commit touches, with the `[commit_tests]` profile,
 * and records the outcome in the commit message as one `Tested: unit` line per executable. Skipping is a checkbox that applies to one commit:
 * it clears after every successful commit and isn't saved anywhere.
 */
class NihilTestsCheckinHandler(private val panel: CheckinProjectPanel) : CheckinHandler(), CommitCheck {

    private val project: Project = panel.project
    private var skipBox: JBCheckBox? = null

    override fun getExecutionOrder() = CommitCheck.ExecutionOrder.LATE

    override fun isEnabled() = NihilProjectConfigService.isEnabled(project, NihilFeature.COMMIT_TESTS)

    // Needs the CMake model, not the indexes
    override fun isDumbAware() = true

    override fun getBeforeCheckinConfigurationPanel(): RefreshableOnComponent? {
        if (!isEnabled()) return null
        val box = skipBox ?: JBCheckBox("Skip Nihil tests for this commit").also { skipBox = it }
        return object : RefreshableOnComponent {
            override fun getComponent(): JComponent = box
            override fun saveState() {}
            override fun restoreState() {}
        }
    }

    override fun checkinSuccessful() {
        ApplicationManager.getApplication().invokeLater { skipBox?.isSelected = false }
    }

    override suspend fun runCheck(commitInfo: CommitInfo): CommitProblem? {
        val root = project.basePath?.let(::File) ?: return null
        val config = NihilProjectConfigService.getInstance(project).config.commitTests
        val changed = commitInfo.committedChanges
            .flatMap { listOfNotNull(it.beforeRevision?.file, it.afterRevision?.file) }
            .map { it.ioFile }.distinct()

        val touched = withContext(Dispatchers.IO) { TestSelection.librariesTouched(root, changed) }
        if (touched.libraries.isEmpty() && !touched.allTests) {
            setTrailers(emptyList())
            return null
        }
        val skip = withContext(Dispatchers.EDT) { skipBox?.isSelected == true }

        val (tree, treeProblem) = withContext(Dispatchers.Default) { TestTree.resolve(project, config.profile) }
        if (tree == null) {
            if (skip) {
                // Without the build tree the executables are unknown, so each line names its library instead
                setTrailers(touched.libraries.map { unitLine(UnitResult(null, "skipped", library = it), null) })
                return null
            }
            return TextProblem("Nihil tests: $treeProblem")
        }

        val executables = withContext(Dispatchers.IO) { tree.targets() }
        val selection = withContext(Dispatchers.IO) { TestSelection.select(root, changed, executables.keys, config.targets) }
        if (selection.isEmpty()) {
            setTrailers(emptyList())
            return null
        }
        val suffixes = backendSuffixes()
        if (skip) {
            setTrailers(TestSelection.inputsByTarget(selection).keys.map { unitLine(UnitResult(it, "skipped"), backendOf(it, suffixes)) })
            return null
        }

        val dirty = librariesWithUncommittedChanges(selection, changed)
        val dirtyTargets = selection.filter { it.library in dirty }.flatMap { it.targets }.toSet()
        val outcome = withContext(Dispatchers.IO) {
            coroutineToIndicator { indicator -> runTests(tree, selection, executables, dirtyTargets, indicator) }
        }
        setTrailers(outcome.results.map { unitLine(it, it.target?.let { target -> backendOf(target, suffixes) }) })
        return when (outcome) {
            is Outcome.BuildFailed -> {
                OutputProblem(
                    project,
                    "Nihil tests: building ${outcome.targets.joinToString()} failed",
                    "Nihil test build",
                    outcome.output,
                )
            }
            is Outcome.Ran -> {
                val failed = outcome.runs.filter { it.status != TestStatus.PASSED }
                if (failed.isEmpty()) {
                    null
                } else {
                    OutputProblem(
                        project,
                        "Nihil tests failed: " + failed.joinToString { it.describe() },
                        "Nihil tests",
                        failed.joinToString("\n\n") { "================ ${it.status}: ${it.target} ================\n${it.output.trimEnd()}" },
                    )
                }
            }
        }
    }

    /** [results] has a line for every selected executable, in selection order; a target two libraries share is one. */
    private sealed interface Outcome {
        val results: List<UnitResult>

        class BuildFailed(val targets: List<String>, val output: String, override val results: List<UnitResult>) : Outcome
        class Ran(val runs: List<TargetRun>, override val results: List<UnitResult>) : Outcome
    }

    private fun runTests(
        tree: TestTree,
        selection: List<LibraryTests>,
        executables: Map<String, File>,
        dirtyTargets: Set<String>,
        indicator: ProgressIndicator,
    ): Outcome {
        val cache = TestPassCache.getInstance(project)
        indicator.text = "Checking Nihil test inputs"
        val hashes = TestSelection.inputsByTarget(selection).mapValues { (target, inputs) -> InputHash.of(inputs, "${tree.profile}|$target") }
        val cached = hashes.mapNotNull { (target, hash) -> cache.get(target, hash)?.let { target to it } }.toMap()
        val toRun = hashes.keys.filter { it !in cached }

        // The build tree's directory is the CMake preset name (build/test-release), which the CLion profile name isn't
        val profile = tree.buildDir.name
        fun result(target: String, result: String, cases: Int? = null, cached: Int? = null) =
            UnitResult(target, result, cases, cached, profile, target in dirtyTargets)
        fun cachedResult(target: String) = cached[target]?.let { result(target, "passed", it.cases, it.cases) }

        val runner = TestRunner(tree, indicator)
        if (toRun.isNotEmpty()) {
            val (exitCode, output) = runner.build(toRun)
            if (exitCode != 0) {
                return Outcome.BuildFailed(toRun, output, hashes.keys.map { cachedResult(it) ?: result(it, "build-failed") })
            }
        }
        // Targets named in [commit_tests.targets] that the tree doesn't know have no executable to run
        val runs = toRun.associateWith { target ->
            val exe = executables[target] ?: File(tree.buildDir, target)
            runner.test(target, exe).also { run ->
                if (run.status == TestStatus.PASSED) cache.record(target, TestPassCache.Pass(hashes.getValue(target), run.summary?.cases ?: 0))
            }
        }
        return Outcome.Ran(runs.values.toList(), hashes.keys.map { target ->
            cachedResult(target) ?: runs.getValue(target).let { run ->
                result(target, run.status.name.lowercase(), run.summary?.cases, 0)
            }
        })
    }

    /** The tests ran on the working tree: say so when it differs from what's committed. */
    private fun librariesWithUncommittedChanges(selection: List<LibraryTests>, committed: List<File>): Set<String> {
        val committedPaths = committed.map { it.canonicalFile }.toSet()
        val local = ChangeListManager.getInstance(project).allChanges
            .flatMap { listOfNotNull(it.beforeRevision?.file, it.afterRevision?.file) }
            .map { it.ioFile.canonicalFile }
            .filter { it !in committedPaths }
        return selection.filter { lib -> local.any { file -> lib.inputs.any { file.startsWith(it) } } }.map { it.library }.toSet()
    }

    private suspend fun setTrailers(lines: List<String>) = panel.setTrailers(OWNER, lines)

    /** Backend -> test executable suffix from the commit schema, or null when the project doesn't use one. */
    private fun backendSuffixes(): Map<String, String>? {
        if (!NihilProjectConfigService.isEnabled(project, NihilFeature.COMMIT_SCHEMA)) return null
        val schema = CommitSchemaService.getInstance(project).current().schema ?: return null
        return schema.backends.mapNotNull { (name, backend) -> backend.testSuffix?.let { name to it } }.toMap()
    }

    private class TextProblem(override val text: String) : CommitProblem

    private class OutputProblem(
        private val project: Project,
        override val text: String,
        private val title: String,
        private val output: String,
    ) : CommitProblemWithDetails {
        override val showDetailsAction = "Show Output"

        override fun showDetails(project: Project) = showOutput(this.project, title, output)
    }

    /** One executable's line: [result] is passed, failed, crashed, build-failed or skipped. */
    data class UnitResult(
        val target: String?,
        val result: String,
        val cases: Int? = null,
        val cached: Int? = null,
        val profile: String? = null,
        /** The tests ran on files that differ from what the commit holds. */
        val dirty: Boolean = false,
        /** Named instead of [target] when the build tree, and so the executable, is unknown. */
        val library: String? = null,
    )

    companion object {
        /** The trailers this check wrote before the commit schema; a rerun still removes them. */
        private val LEGACY_KEYS = setOf("Tests-Passed", "Tests-Failed", "Tests-Skipped")

        /** This check owns exactly the `Tested: unit` lines that carry `result=`, so hand-written `Tested:` lines survive a rerun. */
        private val OWNER = CommitTrailers.Owner { key, value -> key in LEGACY_KEYS || (key == CommitMessage.TESTED && CommitMessage.isTestCheckLine(value)) }

        /** e.g. `Tested: unit@vulkan target=NihilTestRDG_vulkan result=passed cases=92 cached=0 profile=test-release` */
        fun unitLine(r: UnitResult, backend: String?): String = buildString {
            append("${CommitMessage.TESTED}: unit")
            backend?.let { append("@$it") }
            r.target?.let { append(" target=$it") }
            r.library?.let { append(" library=$it") }
            append(" result=${r.result}")
            r.cases?.let { append(" cases=$it") }
            r.cached?.let { append(" cached=$it") }
            r.profile?.let { append(" profile=$it") }
            if (r.dirty) append(" worktree=dirty")
        }

        /**
         * The backend an executable tests, from its suffix: the schema's `test_suffix` when there is a schema
         * ([suffixes]), otherwise whatever follows the last `_` (`NihilTestRDG_vulkan` -> vulkan).
         */
        fun backendOf(target: String, suffixes: Map<String, String>?): String? =
            if (suffixes != null) suffixes.entries.firstOrNull { target.endsWith(it.value) }?.key
            else target.substringAfterLast('_', "").lowercase().takeIf { it.isNotEmpty() }

        private fun TargetRun.describe(): String = when (status) {
            TestStatus.PASSED -> target
            TestStatus.FAILED -> "$target: ${summary?.failed} of ${summary?.cases} cases failed"
            TestStatus.CRASHED -> "$target crashed (exit $exitCode)"
        }

        /** Opens [text] in a Run tool window tab; the Nihil console filters make assert IDs and paths clickable. */
        fun showOutput(project: Project, title: String, text: String) {
            val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            console.print(text, ConsoleViewContentType.NORMAL_OUTPUT)
            val descriptor = RunContentDescriptor(console, null, console.component, title)
            RunContentManager.getInstance(project).showRunContent(DefaultRunExecutor.getRunExecutorInstance(), descriptor)
        }
    }
}
