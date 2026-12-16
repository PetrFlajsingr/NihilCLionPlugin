package cz.nihil_engine.nihil_utils_plugin.commit_schema

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import cz.nihil_engine.nihil_utils_plugin.commit_schema.ComposedMessage.AlsoLine
import cz.nihil_engine.nihil_utils_plugin.commit_schema.ComposedMessage.ExtraTrailer
import cz.nihil_engine.nihil_utils_plugin.commit_schema.ComposedMessage.TestedLine
import cz.nihil_engine.nihil_utils_plugin.commit_schema.ComposedMessage.YouTrackLine
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent

/** What the composer needs, read once when it opens (the schema and library walk read files). */
class ComposerContext(
    val schema: CommitSchema,
    val libraryScopes: Set<String>,
    val hints: ComposerHints,
    /** The libraries of each changed path, looked up up front so the rules can run on every keystroke. */
    val librariesOf: (String) -> Set<String>,
    /** The test check will add `Tested: unit` lines at commit time for libraries with tests. */
    val commitTestsEnabled: Boolean,
)

/**
 * The commit message as a form: type, scopes, subject, body and the YouTrack command, then rows for `Tested:`, `Also:`
 * and other trailers.
 * Every edit re-renders the message and runs the same rules as the inspection and the commit check, so the problems
 * and the preview are what the commit would see. [onApply] gets the rendered message.
 */
class CommitComposerPanel(
    private var ctx: ComposerContext,
    initial: ComposedMessage,
    private val onApply: (String) -> Unit,
) : JPanel(BorderLayout()) {

    private val schema = ctx.schema
    private val hints get() = ctx.hints
    /** Scopes the message had when the form opened; their boxes stay even when no included file needs them. */
    private val initialScopes = initial.scopes.toSet()
    private val checkLines = initial.checkLines
    private var refreshing = false
    private val rendered get() = current().render(schema.version)
    private val initialText: String

    private val typeCombo = typeCombo(initial.type)
    private val scopeBoxes = linkedMapOf<String, JBCheckBox>()
    private val scopesPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
    private val addScopeLink = ActionLink("+ Scope") { chooseScope(it.source as JComponent) }
    private val subjectField = JBTextField(initial.subject, 48).apply { emptyText.text = "imperative, lowercase, no trailing period" }
    private val subjectCounter = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val bodyArea = JBTextArea(initial.body, 4, 60).apply {
        lineWrap = true
        wrapStyleWord = true
        emptyText.text = "Why the change exists (optional)"
    }
    private val youtrackIssues = JBTextField(initial.youtrack.issues.joinToString(", "), 14).apply {
        emptyText.text = "NE-138"
        toolTipText = "One issue, or several separated by commas"
    }
    /** A new message offers Verified, the state a commit sets; an existing link-only line keeps its empty command. */
    private val youtrackCommand = ComboBox(arrayOf("Verified", "Fixed", "")).apply {
        isEditable = true
        item = if (initial.youtrack.isBlank) "Verified" else initial.youtrack.command
        toolTipText = "The YouTrack command to apply, e.g. Verified, Fixed; empty only links the commit"
    }
    private val testedRows = RowList<TestedRow>()
    private val alsoRows = RowList<AlsoRow>()
    private val extraRows = RowList<ExtraRow>()
    private val problemsPanel = JPanel(VerticalLayout(JBUI.scale(4)))
    private val preview = JBTextArea(8, 60).apply {
        isEditable = false
        font = JBUI.Fonts.create(Font.MONOSPACED, font.size)
        background = UIUtil.getPanelBackground()
    }
    val preferredFocus: JComponent get() = if (typeCombo.item.isNullOrEmpty()) typeCombo else subjectField

    init {
        val isNew = initial.type.isBlank() && initial.subject.isBlank()
        // A new message starts with the fewest scopes that cover the files; an existing one keeps its own
        val checked = if (isNew) hints.coveringScopes() else initial.scopes
        for (scope in (hints.fileScopes + initial.scopes).distinct()) addScopeBox(scope, scope in checked)
        initial.tested.forEach { testedRows.add(TestedRow(it)) }
        if (isNew && initial.tested.isEmpty() && hints.needsTestedFor != null && !ctx.commitTestsEnabled) testedRows.add(TestedRow(TestedLine()))
        initial.also.forEach { alsoRows.add(AlsoRow(it)) }
        initial.extra.forEach { extraRows.add(ExtraRow(it)) }

        val content = panel {
            row("Type:") {
                cell(typeCombo)
                comment(typeComment())
            }
            row("Scopes:") { cell(JPanel(BorderLayout()).apply { add(scopesPanel, BorderLayout.CENTER); add(addScopeLink, BorderLayout.EAST) }).align(AlignX.FILL) }
            row("Subject:") {
                cell(subjectField).align(AlignX.FILL).resizableColumn()
                cell(subjectCounter)
            }
            row("Body:") { scrollCell(bodyArea).align(AlignX.FILL) }
            row("YouTrack:") {
                cell(youtrackIssues)
                cell(youtrackCommand)
                comment("Written as the last line: YouTrack posts every line after a command as an issue comment")
            }
            group("Tested") {
                row { cell(testedRows).align(AlignX.FILL) }
                row { link("+ Tested line") { testedRows.add(TestedRow(TestedLine())).focus() } }
            }
            group("Also: other changes in this commit") {
                row { cell(alsoRows).align(AlignX.FILL) }
                row { link("+ Also line") { alsoRows.add(AlsoRow(AlsoLine())).focus() } }
            }
            collapsibleGroup("Other trailers: Follow-up, Closes-Follow-up, Perf, BREAKING-CHANGE") {
                row { cell(extraRows).align(AlignX.FILL) }
                row { link("+ Trailer") { extraRows.add(ExtraRow(ExtraTrailer())).focus() } }
            }.apply { expanded = initial.extra.isNotEmpty() }
            if (checkLines.isNotEmpty()) {
                group("Written by the commit checks") {
                    for (line in checkLines) row { label(line).applyToComponent { foreground = UIUtil.getContextHelpForeground() } }
                }
            }
            group("Problems") { row { cell(problemsPanel).align(AlignX.FILL) } }
            group("Preview") { row { scrollCell(preview).align(Align.FILL) } }
        }
        content.border = JBUI.Borders.empty(8, 12)

        val apply = JButton("Apply to Commit Message").apply { addActionListener { onApply(rendered) } }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(JBLabel("Ctrl+Enter").apply { foreground = UIUtil.getContextHelpForeground() })
            add(apply)
        }
        add(JBScrollPane(content).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        add(buttons, BorderLayout.SOUTH)
        preferredSize = Dimension(JBUI.scale(760), JBUI.scale(720))

        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), "nihilApply")
        actionMap.put("nihilApply", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = onApply(rendered)
        })

        typeCombo.addActionListener { refresh() }
        youtrackCommand.addActionListener { refresh() }
        (youtrackCommand.editor.editorComponent as? JTextField)?.document?.addDocumentListener(onEdit())
        listOf(subjectField, bodyArea, youtrackIssues).forEach { it.document.addDocumentListener(onEdit()) }
        initialText = rendered
        refresh()
    }

    /** The user changed something since the composer opened. */
    val isModified: Boolean get() = rendered != initialText

    fun current() = ComposedMessage(
        type = typeCombo.item.orEmpty(),
        scopes = scopeBoxes.filterValues { it.isSelected }.keys.toList(),
        subject = subjectField.text,
        body = bodyArea.text,
        also = alsoRows.rows.map { it.value() },
        tested = testedRows.rows.map { it.value() },
        extra = extraRows.rows.map { it.value() },
        checkLines = checkLines,
        youtrack = youtrackLine(),
    )

    /** A command without an issue is the combo's default, not something the user wrote. */
    private fun youtrackLine(): YouTrackLine {
        val issues = youtrackIssues.text.split(',', ' ').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }
        if (issues.isEmpty()) return YouTrackLine()
        return YouTrackLine(issues, ((youtrackCommand.editor.editorComponent as? JTextField)?.text ?: youtrackCommand.item.orEmpty()).trim())
    }

    private fun refresh() {
        if (refreshing) return
        refreshing = true
        try {
            val message = current()
            val text = message.render(schema.version)
            preview.text = text
            val length = message.subjectLine().length
            subjectCounter.text = "$length/${MessageRules.MAX_SUBJECT}"
            subjectCounter.foreground = if (length > MessageRules.MAX_SUBJECT) JBUI.CurrentTheme.Validator.errorBorderColor() else UIUtil.getContextHelpForeground()
            showProblems(message, text)
        } finally {
            refreshing = false
        }
    }

    private fun showProblems(message: ComposedMessage, text: String) {
        problemsPanel.removeAll()
        // Empty fields first, in the form's words; the rule errors they'd cause are left out
        val hidden = mutableSetOf<String>()
        if (message.type.isBlank()) {
            note(AllIcons.General.Error, "Pick a type.")
            hidden += listOf("subject-form", "subject-empty")
        } else if (message.scopes.isEmpty()) {
            note(AllIcons.General.Error, "Pick at least one scope.")
            hidden += "scope-form"
        }
        if (message.subject.isBlank()) {
            note(AllIcons.General.Error, "Write the subject.")
            hidden += listOf("subject-form", "subject-empty")
        }
        val problems = MessageRules.check(text, schema, ctx.libraryScopes) + ChangeRules.check(text, schema, hints.paths, ctx.librariesOf)
        for (problem in problems.filter { it.code !in hidden }.sortedBy { it.severity }) {
            when (problem.code) {
                "scope-coverage" -> {} // shown below, with buttons
                "tested-required" -> if (ctx.commitTestsEnabled) {
                    note(AllIcons.General.Information, "No Tested: line yet. The test check adds unit lines at commit time for libraries with tests; otherwise add one, or Tested: none <reason>.")
                } else {
                    note(AllIcons.General.Error, problem.message)
                }
                else -> note(if (problem.severity == SchemaProblem.Severity.ERROR) AllIcons.General.Error else AllIcons.General.Warning, problem.message)
            }
        }
        val uncovered = hints.uncovered(message)
        if (uncovered.isNotEmpty()) {
            val scopes = uncovered.values.flatten().toSortedSet().toList()
            val files = uncovered.keys.take(3).joinToString() + if (uncovered.size > 3) " and ${uncovered.size - 3} more" else ""
            note(AllIcons.General.Warning, "The scopes don't cover $files.")
            problemsPanel.add(JPanel(HorizontalLayout(JBUI.scale(12))).apply {
                add(ActionLink("Add ${scopes.joinToString()} to the subject") { scopes.forEach { addScopeBox(it, true) }; refresh() })
                add(ActionLink("Add an Also: line for ${scopes.joinToString()}") { alsoRows.add(AlsoRow(AlsoLine(scopes = scopes))).focus() })
            })
        }
        if (problemsPanel.componentCount == 0) note(AllIcons.General.InspectionsOK, "No problems")
        problemsPanel.revalidate()
        problemsPanel.repaint()
    }

    /**
     * The commit's included files changed while the form is open. What the user picked stays; the scope boxes follow
     * the files: a scope a newly included file needs gets an unticked box (the coverage problem offers to tick it), and
     * an unticked box no included file needs any more goes away.
     */
    fun updateContext(updated: ComposerContext) {
        ctx = updated
        val needed = hints.fileScopes.toSet()
        for ((scope, box) in scopeBoxes.entries.toList()) {
            if (!box.isSelected && scope !in needed && scope !in initialScopes) {
                scopesPanel.remove(box)
                scopeBoxes.remove(scope)
            }
        }
        for (scope in hints.fileScopes) addScopeBox(scope, false)
        // Tooltips list the files each scope covers
        for ((scope, box) in scopeBoxes) box.toolTipText = scopeTooltip(scope)
        scopesPanel.revalidate()
        scopesPanel.repaint()
        refresh()
    }

    /** Every scope box shown, ticked or not, for tests. */
    internal fun scopeNamesForTest(): List<String> = scopeBoxes.keys.toList()

    /** The problems area's lines, for tests. */
    internal fun problemsForTest(): List<String> =
        problemsPanel.components.filterIsInstance<JBLabel>().map { StringUtil.unescapeXmlEntities(it.text.removePrefix("<html>").removeSuffix("</html>")) }

    private fun note(icon: javax.swing.Icon, text: String) {
        problemsPanel.add(JBLabel("<html>${StringUtil.escapeXmlEntities(text)}</html>", icon, SwingConstants.LEFT).apply { setAllowAutoWrapping(true) })
    }

    private fun typeComment(): String = schema.types.entries.joinToString(" · ") { (name, type) -> "$name: ${type.title}" }

    private fun addScopeBox(scope: String, selected: Boolean) {
        val existing = scopeBoxes[scope]
        if (existing != null) {
            if (selected) existing.isSelected = true
            return
        }
        val box = JBCheckBox(scope, selected).apply {
            toolTipText = scopeTooltip(scope)
            addActionListener { refresh() }
        }
        scopeBoxes[scope] = box
        scopesPanel.add(box)
        scopesPanel.revalidate()
        scopesPanel.repaint()
    }

    private fun scopeTooltip(scope: String): String {
        val files = hints.scopesByPath.filterValues { scope in it }.keys
        if (files.isEmpty()) return "No included file is in this scope"
        val shown = files.take(12).joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
        return "<html>Covers:<br>$shown${if (files.size > 12) "<br>and ${files.size - 12} more" else ""}</html>"
    }

    private fun chooseScope(anchor: JComponent) {
        val choices = hints.knownScopes.filter { it !in scopeBoxes }
        JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
            .setTitle("Add Scope")
            .setNamerForFiltering { it }
            .setItemChosenCallback { addScopeBox(it, true); refresh() }
            .createPopup()
            .showUnderneathOf(anchor)
    }

    private fun typeCombo(selected: String) = ComboBox(arrayOf("") + schema.types.keys).apply {
        item = selected.takeIf { it in schema.types }.orEmpty()
        renderer = SimpleListCellRenderer.create { label, value, _ -> label.text = if (value.isNullOrEmpty()) "type…" else value }
    }

    private fun onEdit() = object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) = refresh()
    }

    private fun removeButton(onRemove: () -> Unit) = InplaceButton("Remove", AllIcons.Actions.Close) { onRemove() }

    /** A vertical list of editable rows. */
    private inner class RowList<T : JComponent> : JPanel(VerticalLayout(JBUI.scale(4))) {
        val rows = mutableListOf<T>()

        fun add(row: T): T {
            rows += row
            add(row as JComponent)
            changed()
            return row
        }

        fun remove(row: T) {
            rows -= row
            remove(row as JComponent)
            changed()
        }

        private fun changed() {
            revalidate()
            repaint()
            refresh()
        }
    }

    private inner class TestedRow(line: TestedLine) : JPanel(BorderLayout(JBUI.scale(6), 0)) {
        private val kind = ComboBox(arrayOf("") + schema.kinds.keys).apply {
            item = line.kind.takeIf { it in schema.kinds }.orEmpty()
            renderer = SimpleListCellRenderer.create { label, value, _ -> label.text = if (value.isNullOrEmpty()) "kind…" else value }
        }
        private val backends = schema.backends.keys.associateWith { JBCheckBox(it, it in line.backends) }
        private val text = JBTextField(line.text)

        init {
            add(JPanel(HorizontalLayout(JBUI.scale(4))).apply { add(kind); backends.values.forEach { add(it) } }, BorderLayout.WEST)
            add(text, BorderLayout.CENTER)
            add(removeButton { testedRows.remove(this) }, BorderLayout.EAST)
            kind.addActionListener {
                // A kind that must name the touched backends starts with them ticked
                val rules = schema.kinds[kind.item]
                if (rules?.backendCoverage == true && backends.values.none { it.isSelected }) {
                    hints.touchedBackends.forEach { backends[it]?.isSelected = true }
                }
                updatePlaceholder()
                refresh()
            }
            backends.values.forEach { it.addActionListener { refresh() } }
            text.document.addDocumentListener(onEdit())
            updatePlaceholder()
        }

        private fun updatePlaceholder() {
            val rules = schema.kinds[kind.item]
            text.emptyText.text = when {
                rules?.requiresReason == true -> "why it wasn't tested (required)"
                rules?.requiresTrailer != null -> "what you measured (add a ${rules.requiresTrailer}: trailer below)"
                else -> "what you ran, e.g. RenderDoc, bunny scene"
            }
        }

        fun value() = TestedLine(kind.item.orEmpty(), backends.filterValues { it.isSelected }.keys.toList(), text.text)

        fun focus() = kind.requestFocusInWindow()
    }

    private inner class AlsoRow(line: AlsoLine) : JPanel(BorderLayout(JBUI.scale(6), 0)) {
        private val type = typeCombo(line.type)
        private val scopes = ComboBox(hints.knownScopes.toTypedArray()).apply {
            isEditable = true
            item = line.scopes.joinToString(",")
            toolTipText = "One scope, or several separated by commas"
        }
        private val text = JBTextField(line.text).apply { emptyText.text = "what else changed" }

        init {
            add(JPanel(HorizontalLayout(JBUI.scale(4))).apply { add(type); add(scopes) }, BorderLayout.WEST)
            add(text, BorderLayout.CENTER)
            add(removeButton { alsoRows.remove(this) }, BorderLayout.EAST)
            type.addActionListener { refresh() }
            scopes.addActionListener { refresh() }
            (scopes.editor.editorComponent as? JTextField)?.document?.addDocumentListener(onEdit())
            text.document.addDocumentListener(onEdit())
        }

        fun value(): AlsoLine {
            val typed = (scopes.editor.editorComponent as? JTextField)?.text ?: scopes.item.orEmpty()
            return AlsoLine(type.item.orEmpty(), typed.split(',').map { it.trim() }.filter { it.isNotEmpty() }, text.text)
        }

        fun focus() = if (type.item.isNullOrEmpty()) type.requestFocusInWindow() else text.requestFocusInWindow()
    }

    private inner class ExtraRow(trailer: ExtraTrailer) : JPanel(BorderLayout(JBUI.scale(6), 0)) {
        private val key = ComboBox(arrayOf("Follow-up", "Closes-Follow-up", "Perf", "BREAKING-CHANGE")).apply {
            isEditable = true
            item = trailer.key.ifEmpty { "Follow-up" }
        }
        private val value = JBTextField(trailer.value)

        init {
            add(key, BorderLayout.WEST)
            add(value, BorderLayout.CENTER)
            add(removeButton { extraRows.remove(this) }, BorderLayout.EAST)
            key.addActionListener { updatePlaceholder(); refresh() }
            (key.editor.editorComponent as? JTextField)?.document?.addDocumentListener(onEdit())
            value.document.addDocumentListener(onEdit())
            updatePlaceholder()
        }

        private fun keyText() = (key.editor.editorComponent as? JTextField)?.text ?: key.item.orEmpty()

        private fun updatePlaceholder() {
            value.emptyText.text = when (keyText()) {
                "Follow-up" -> "slug (description), e.g. rdg-pass-capture-scope (per-pass capture scope)"
                "Closes-Follow-up" -> "the slug a Follow-up opened"
                "Perf" -> "key=value pairs, e.g. pass=VizbufferFill backend=vulkan before=1.42ms after=1.18ms"
                "BREAKING-CHANGE" -> "what breaks"
                else -> ""
            }
        }

        fun value() = ExtraTrailer(keyText(), value.text)

        fun focus() = value.requestFocusInWindow()
    }
}
