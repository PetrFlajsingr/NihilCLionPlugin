package cz.nihil_engine.nihil_utils_plugin.commit_schema

/**
 * A commit message as the composer edits it: the subject's parts, the body, and the trailers people write, by kind.
 * [parse] and [render] round-trip, so the user can switch between the composer and the plain text box at any time.
 *
 * Rendering puts the trailers in the doc's order (human trailers, then `Commit-Schema`, then the check lines, then
 * `YouTrack:`), so a message whose human trailers were in another order comes back reordered; nothing else changes.
 */
data class ComposedMessage(
    /** Empty when the subject doesn't read `type(scope): text`; [subject] then holds the whole line. */
    val type: String = "",
    val scopes: List<String> = emptyList(),
    val subject: String = "",
    val body: String = "",
    val also: List<AlsoLine> = emptyList(),
    val tested: List<TestedLine> = emptyList(),
    /** Every other human trailer, in order: Follow-up, Closes-Follow-up, Perf, BREAKING-CHANGE, Co-Authored-By, ... */
    val extra: List<ExtraTrailer> = emptyList(),
    /** Lines the commit checks write (`Tested: unit … result=`, `Assert-IDs-*`, `Checks-Tree`), kept verbatim. */
    val checkLines: List<String> = emptyList(),
    /** The `YouTrack:` command, written last; a value that doesn't parse stays in [extra]. */
    val youtrack: YouTrackLine = YouTrackLine(),
) {
    data class AlsoLine(val type: String = "", val scopes: List<String> = emptyList(), val text: String = "") {
        val isBlank get() = type.isBlank() && scopes.isEmpty() && text.isBlank()
    }

    /** A hand-written `Tested:` line. */
    data class TestedLine(val kind: String = "", val backends: List<String> = emptyList(), val text: String = "") {
        val isBlank get() = kind.isBlank() && backends.isEmpty() && text.isBlank()
    }

    data class ExtraTrailer(val key: String = "", val value: String = "") {
        val isBlank get() = key.isBlank() && value.isBlank()
    }

    /** `YouTrack: #NE-1 Verified`: issue ids without `#`, and the command YouTrack applies to them (empty only links). */
    data class YouTrackLine(val issues: List<String> = emptyList(), val command: String = "") {
        val isBlank get() = issues.isEmpty()

        fun value(): String {
            val ids = issues.map { "#$it" }
            val target = ids.singleOrNull() ?: ids.joinToString(", ", "(", ")")
            return if (command.isBlank()) target else "$target ${command.trim()}"
        }
    }

    /** Scopes the message declares: the subject's and every `Also:` line's. */
    val declaredScopes: Set<String> get() = (scopes + also.flatMap { it.scopes }).toSet()

    fun subjectLine(): String =
        if (type.isBlank()) subject.trim() else "$type(${scopes.joinToString(",")}): ${subject.trim()}"

    /** The message text; [schemaVersion] is written as `Commit-Schema:` before the check lines. */
    fun render(schemaVersion: Int): String {
        val trailers = buildList {
            for (line in tested.filterNot { it.isBlank }) {
                add(buildString {
                    append("${CommitMessage.TESTED}: ${line.kind.trim()}")
                    if (line.backends.isNotEmpty()) append("@${line.backends.joinToString(",")}")
                    if (line.text.isNotBlank()) append(" ${line.text.trim()}")
                })
            }
            for (line in also.filterNot { it.isBlank }) add("Also: ${line.type.trim()}(${line.scopes.joinToString(",")}): ${line.text.trim()}")
            for (trailer in extra.filterNot { it.isBlank }) add("${trailer.key.trim()}: ${trailer.value.trim()}")
            add("${CommitMessage.SCHEMA}: $schemaVersion")
            addAll(checkLines)
            if (!youtrack.isBlank) add("${CommitMessage.YOUTRACK}: ${youtrack.value()}")
        }
        return buildString {
            append(subjectLine())
            if (body.isNotBlank()) append("\n\n").append(body.trim('\n', '\r').trimEnd())
            append("\n\n").append(trailers.joinToString("\n"))
        }
    }

    companion object {
        fun parse(text: String): ComposedMessage {
            val message = CommitMessage(text)
            val subjectLine = message.subject?.text.orEmpty()
            val header = MessageRules.looseHeader(subjectLine)

            val also = mutableListOf<AlsoLine>()
            val tested = mutableListOf<TestedLine>()
            val extra = mutableListOf<ExtraTrailer>()
            val checkLines = mutableListOf<String>()
            var youtrack = YouTrackLine()
            for (trailer in message.trailers) {
                when {
                    trailer.key == CommitMessage.SCHEMA -> {} // written again by render
                    trailer.isMachine -> checkLines += "${trailer.key}: ${trailer.value}"
                    trailer.key == CommitMessage.YOUTRACK && youtrack.isBlank -> {
                        val parts = MessageRules.youTrackParts(trailer.value)
                        if (parts != null) youtrack = YouTrackLine(parts.issues, parts.command)
                        else extra += ExtraTrailer(trailer.key, trailer.value)
                    }
                    trailer.key == CommitMessage.TESTED -> {
                        val parts = MessageRules.testedParts(trailer.value)
                        if (parts != null) tested += TestedLine(parts.kind, parts.backends, parts.text)
                        else extra += ExtraTrailer(trailer.key, trailer.value)
                    }
                    trailer.key == "Also" -> {
                        val also0 = MessageRules.looseHeader(trailer.value)
                        if (also0 != null) also += AlsoLine(also0.type, also0.scopes.filter { it.isNotEmpty() }, also0.text)
                        else extra += ExtraTrailer(trailer.key, trailer.value)
                    }
                    else -> extra += ExtraTrailer(trailer.key, trailer.value)
                }
            }

            // The body: everything between the subject and the trailer paragraph
            val trailerStart = message.trailers.firstOrNull()?.line?.let { message.lines.indexOf(it) } ?: message.lines.size
            val body = message.lines.subList(minOf(1, message.lines.size), trailerStart).joinToString("\n") { it.text }.trim('\n').trimEnd()

            return ComposedMessage(
                type = header?.type.orEmpty(),
                scopes = header?.scopes?.filter { it.isNotEmpty() }.orEmpty(),
                subject = header?.text ?: subjectLine,
                body = body,
                also = also,
                tested = tested,
                extra = extra,
                checkLines = checkLines,
                youtrack = youtrack,
            )
        }
    }
}

/**
 * What the composer learns from the commit's files: the scopes they belong to, the backends they touch, whether a
 * `Tested:` line is required. Paths are relative to the repo root with `/` separators.
 */
class ComposerHints(
    val schema: CommitSchema,
    /** The repo's lowercased `nihil_library` names, used when the schema doesn't list its scopes. */
    libraryScopes: Collection<String>,
    val paths: List<String>,
    librariesOf: (String) -> Set<String>,
) {
    /** Every scope a message may name, aliases left out (they are old names). */
    val knownScopes: List<String> = (schema.knownScopes(libraryScopes) - schema.aliases.keys).sorted()

    /** Each changed path's scopes; paths no scope claims are left out. */
    val scopesByPath: Map<String, Set<String>> =
        paths.associateWith { ChangeRules.scopesOf(schema, it, librariesOf) }.filterValues { it.isNotEmpty() }

    /** Every scope a changed file belongs to. */
    val fileScopes: List<String> = scopesByPath.values.flatten().toSortedSet().toList()

    val touchedBackends: Set<String> = ChangeRules.touchedBackends(schema, paths, librariesOf)

    /** The first changed file that requires a `Tested:` line, or null. */
    val needsTestedFor: String? = paths.firstOrNull { path -> schema.requiredFor.any { it.matches(path) } }

    /**
     * A small set of scopes that covers every changed file: greedily the scope covering the most uncovered files,
     * library scopes before path scopes on a tie (they say more), then by name.
     */
    fun coveringScopes(): List<String> {
        val uncovered = scopesByPath.toMutableMap()
        val chosen = mutableListOf<String>()
        val pathScopes = schema.pathScopes.keys
        while (uncovered.isNotEmpty()) {
            val best = uncovered.values.flatten().groupingBy { it }.eachCount().entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key in pathScopes }.thenBy { it.key })
                .first().key
            chosen += best
            uncovered.entries.removeIf { best in it.value }
        }
        return chosen.sorted()
    }

    /** Files the message's scopes don't cover, with the scopes that would cover each. */
    fun uncovered(message: ComposedMessage): Map<String, Set<String>> {
        val declared = message.declaredScopes.map { schema.canonicalScope(it) }.toSet()
        return scopesByPath.filterValues { scopes -> scopes.none { it in declared } }
    }
}
