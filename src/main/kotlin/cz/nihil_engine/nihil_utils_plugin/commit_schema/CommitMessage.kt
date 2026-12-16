package cz.nihil_engine.nihil_utils_plugin.commit_schema

/**
 * A commit message split the way git reads it: a subject line, body paragraphs, and trailers, which git takes only
 * from the last paragraph and only when every line in it is `Key: value`. Offsets point into [text] for highlighting.
 */
class CommitMessage(val text: String) {

    data class Line(val text: String, val start: Int) {
        val end get() = start + text.length
        val range get() = start until end
    }

    /** [valueStart] is the offset of [value] in the message. */
    data class Trailer(val key: String, val value: String, val line: Line, val valueStart: Int) {
        val valueRange get() = valueStart until valueStart + value.length

        /** Written by a plugin check or the commit-msg hook, as opposed to by a person. */
        val isMachine get() = isMachine(key, value)
    }

    val lines: List<Line>
    val paragraphs: List<List<Line>>

    init {
        val result = mutableListOf<Line>()
        var start = 0
        for (raw in text.split('\n')) {
            result += Line(raw.trimEnd('\r'), start)
            start += raw.length + 1
        }
        lines = result.dropLastWhile { it.text.isBlank() }
        paragraphs = buildList {
            var current = mutableListOf<Line>()
            for (line in lines) {
                if (line.text.isBlank()) {
                    if (current.isNotEmpty()) add(current)
                    current = mutableListOf()
                } else {
                    current += line
                }
            }
            if (current.isNotEmpty()) add(current)
        }
    }

    val subject: Line? get() = lines.firstOrNull()?.takeIf { it.text.isNotBlank() }

    /** The trailer paragraph's lines, empty when the last paragraph isn't one (or is the subject's). */
    val trailers: List<Trailer> by lazy {
        val last = paragraphs.lastOrNull()
        if (paragraphs.size < 2 || last == null) return@lazy emptyList()
        val parsed = last.map { line ->
            TRAILER.matchEntire(line.text)?.let { match ->
                val raw = match.groups[2]!!
                val leading = raw.value.length - raw.value.trimStart().length
                Trailer(match.groupValues[1], raw.value.trim(), line, line.start + raw.range.first + leading)
            }
        }
        if (parsed.any { it == null }) emptyList() else parsed.filterNotNull()
    }

    companion object {
        const val SCHEMA = "Commit-Schema"
        const val CHECKS_TREE = "Checks-Tree"
        const val TESTED = "Tested"
        const val ASSERT_IDS_PREFIX = "Assert-IDs-"
        /**
         * YouTrack applies `#ISSUE command` from a commit and posts every line after it as an issue comment, so the
         * command rides in this trailer, which always comes last.
         */
        const val YOUTRACK = "YouTrack"

        val TRAILER = Regex("""^([A-Za-z0-9][A-Za-z0-9-]*):\s(.*)$""")

        /** Messages git writes itself, which the format doesn't apply to. */
        private val GIT_SUBJECT = Regex("""^(Merge |fixup! |squash! |amend! )""")

        fun isGitGenerated(subject: String) = GIT_SUBJECT.containsMatchIn(subject)

        /**
         * Check lines: `Assert-IDs-*`, `Checks-Tree`, and `Tested: unit` lines that carry `result=`, which the test
         * check owns. A hand-written `Tested:` line never uses `result=`.
         */
        fun isMachine(key: String, value: String): Boolean =
            key.startsWith(ASSERT_IDS_PREFIX) || key == CHECKS_TREE || (key == TESTED && isTestCheckLine(value))

        fun isTestCheckLine(value: String): Boolean =
            value.startsWith("unit") && value.split(' ').drop(1).any { it.startsWith("result=") }
    }
}
