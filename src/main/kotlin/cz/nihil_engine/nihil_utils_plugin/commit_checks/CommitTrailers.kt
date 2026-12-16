package cz.nihil_engine.nihil_utils_plugin.commit_checks

import com.intellij.openapi.application.EDT
import com.intellij.openapi.vcs.CheckinProjectPanel
import cz.nihil_engine.nihil_utils_plugin.commit_schema.CommitMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Adds git trailers (`Key: value` lines in the message's last paragraph) so `git log --format=%(trailers)` can
 * read them. Git only treats the last paragraph as trailers, so new lines join an existing trailer paragraph
 * (Co-Authored-By, Signed-off-by) instead of starting a paragraph after it.
 */
object CommitTrailers {

    private val TRAILER = CommitMessage.TRAILER

    /** Decides whether a check owns a trailer line, given its key and value. */
    fun interface Owner {
        fun owns(key: String, value: String): Boolean
    }

    fun ownerOf(keys: Set<String>) = Owner { key, _ -> key in keys }

    /**
     * Removes every trailer [owner] owns, and the `Checks-Tree` stamp, which describes the lines being replaced; then
     * appends [lines]. Re-running a check after a failed commit therefore replaces its previous trailers rather than
     * stacking them, and the `commit-msg` hook stamps the new lines afresh.
     */
    fun apply(message: String, owner: Owner, lines: List<String>): String {
        val kept = message.trimEnd().lines().filterNot { line ->
            val match = TRAILER.matchEntire(line) ?: return@filterNot false
            val (key, value) = match.destructured
            key == CommitMessage.CHECKS_TREE || owner.owns(key, value.trim())
        }
        val body = kept.joinToString("\n").trimEnd()
        if (lines.isEmpty()) return body
        return append(body, lines)
    }

    fun apply(message: String, ownedKeys: Set<String>, lines: List<String>): String = apply(message, ownerOf(ownedKeys), lines)

    /**
     * Puts `Commit-Schema: [version]` right before the first check line (or at the end of the trailers), adding it when
     * missing and moving it when a check line came first. Every other line stays where it is.
     */
    fun withSchemaLine(message: String, version: Int): String {
        val schemaLine = "${CommitMessage.SCHEMA}: $version"
        val parsed = CommitMessage(message.trimEnd())
        val trailers = parsed.trailers
        val existing = trailers.firstOrNull { it.key == CommitMessage.SCHEMA }
        val firstMachine = trailers.indexOfFirst { it.isMachine }
        if (existing != null && (firstMachine < 0 || trailers.indexOf(existing) < firstMachine)) return message.trimEnd()

        val lines = parsed.lines.map { it.text }.toMutableList()
        if (firstMachine < 0) return append(lines.joinToString("\n"), listOf(schemaLine))
        // An existing line sits after the first check line here, so removing it doesn't shift where it goes
        val line = existing?.let { lines.removeAt(parsed.lines.indexOf(it.line)) } ?: schemaLine
        lines.add(parsed.lines.indexOf(trailers[firstMachine].line), line)
        return lines.joinToString("\n")
    }

    /** Adds [lines] at the end of the trailers, but before a closing `YouTrack:` line, which has to stay last. */
    private fun append(body: String, lines: List<String>): String {
        if (body.isEmpty()) return lines.joinToString("\n")
        val lastParagraph = body.substringAfterLast("\n\n", body)
        val joinsTrailers = lastParagraph != body && lastParagraph.lines().all { TRAILER.matches(it) }
        if (joinsTrailers && body.lines().last().startsWith("${CommitMessage.YOUTRACK}: ")) {
            return body.substringBeforeLast('\n') + "\n" + lines.joinToString("\n") + "\n" + body.substringAfterLast('\n')
        }
        val separator = if (joinsTrailers) "\n" else "\n\n"
        return body + separator + lines.joinToString("\n")
    }
}

/** Replaces a check's trailers (those [owner] owns) in the commit message with [lines]. */
suspend fun CheckinProjectPanel.setTrailers(owner: CommitTrailers.Owner, lines: List<String>) {
    withContext(Dispatchers.EDT) {
        val current = commitMessage
        val updated = CommitTrailers.apply(current, owner, lines)
        if (updated != current.trimEnd()) setCommitMessage(updated)
    }
}

suspend fun CheckinProjectPanel.setTrailers(ownedKeys: Set<String>, lines: List<String>) = setTrailers(CommitTrailers.ownerOf(ownedKeys), lines)
