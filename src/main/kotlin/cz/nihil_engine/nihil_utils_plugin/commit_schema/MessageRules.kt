package cz.nihil_engine.nihil_utils_plugin.commit_schema

/** A rule a message breaks. [code] is what the shared test corpus expects; [range] is where, as offsets in the message. */
data class SchemaProblem(val code: String, val message: String, val range: IntRange, val severity: Severity = Severity.ERROR) {
    enum class Severity { ERROR, WARNING }
}

/**
 * The commit message grammar, version 1: what the `commit-msg` hook rejects. These rules read the message and the
 * schema only; [ChangeRules] adds the ones that need the commit's files.
 */
object MessageRules {

    const val MAX_SUBJECT = 256
    val UNIT_RESULTS = setOf("passed", "failed", "crashed", "build-failed", "skipped")

    /** The trailers this format defines, besides the `Assert-IDs-*` family. */
    private val TRAILER_KEYS = setOf(
        CommitMessage.TESTED, "Also", "Follow-up", "Closes-Follow-up", "Perf", "BREAKING-CHANGE", CommitMessage.SCHEMA, CommitMessage.CHECKS_TREE,
        CommitMessage.YOUTRACK,
    )

    private const val ISSUE = """[A-Z][A-Z0-9_]*-[0-9]+"""
    private val YOUTRACK_FORM = Regex("""^(#$ISSUE|\(#$ISSUE(?:, #$ISSUE)*\))(?: (.*))?$""")
    /** Where YouTrack would read a command: `#ISSUE` or `^ISSUE` at the start of a line or after a space or '('. */
    private val YOUTRACK_COMMAND = Regex("""(?:^|[\s(])([#^]$ISSUE)(?![A-Za-z0-9_-])""")
    private val ISSUE_ID = Regex("""#($ISSUE)""")

    /** The parts of a `YouTrack:` value: the issue ids without `#`, and the command (empty when it only links). */
    data class YouTrackParts(val issues: List<String>, val command: String)

    fun youTrackParts(value: String): YouTrackParts? =
        YOUTRACK_FORM.matchEntire(value)?.let { m ->
            YouTrackParts(ISSUE_ID.findAll(m.groupValues[1]).map { it.groupValues[1] }.toList(), m.groupValues[2].trim())
        }

    private val HEADER = Regex("""^([a-z][a-z0-9-]*)\(([^()\s]*)\): (.*)$""")
    private val SPACED_HEADER = Regex("""^([a-z][a-z0-9-]*)\(([^()]*\s[^()]*)\): (.*)$""")
    private val SCOPE = Regex("""^[a-z0-9][a-z0-9.-]*$""")
    private val TESTED = Regex("""^([a-z][a-z0-9-]*)(?:@([^ ]*))?(?: (.*))?$""")
    private val BACKEND = Regex("""^[a-z0-9][a-z0-9-]*$""")
    private val SLUG = Regex("""^[a-z0-9][a-z0-9-]*$""")
    private val FOLLOW_UP = Regex("""^([a-z0-9][a-z0-9-]*) \((.+)\)$""")
    private val PAIR = Regex("""^[A-Za-z][A-Za-z0-9_-]*=\S+$""")

    /** The parts of a `type(scope,scope): text` header (a subject or an `Also:` value). */
    data class Header(val type: String, val scopes: List<String>, val text: String)

    fun header(line: String): Header? =
        HEADER.matchEntire(line)?.let { Header(it.groupValues[1], it.groupValues[2].split(','), it.groupValues[3]) }

    /** [header], also accepting spaces around the scopes (`fix(rdg, rhi): x`), for reading a draft rather than checking it. */
    fun looseHeader(line: String): Header? =
        header(line) ?: SPACED_HEADER.matchEntire(line)?.let { m ->
            Header(m.groupValues[1], m.groupValues[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }, m.groupValues[3])
        }

    /** The parts of a `Tested:` value: `kind[@backend,backend] [text]`. */
    data class TestedParts(val kind: String, val backends: List<String>, val text: String)

    fun testedParts(value: String): TestedParts? =
        TESTED.matchEntire(value)?.let { m ->
            TestedParts(m.groupValues[1], m.groups[2]?.value?.split(',')?.filter { it.isNotEmpty() }.orEmpty(), m.groupValues[3].trim())
        }

    /** Tokens of a check line's value, `key=value` each; null when one isn't. */
    fun pairs(value: String): Map<String, String>? {
        val tokens = value.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.any { !PAIR.matches(it) }) return null
        return tokens.associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    /** Scopes a message declares: its subject's and every `Also:` line's, aliases resolved. */
    fun declaredScopes(message: CommitMessage, schema: CommitSchema): Set<String> {
        val headers = listOfNotNull(message.subject?.let { header(it.text) }) +
            message.trailers.filter { it.key == "Also" }.mapNotNull { header(it.value) }
        return headers.flatMap { it.scopes }.map { schema.canonicalScope(it) }.toSet()
    }

    /** [libraryScopes] are the repo's lowercased `nihil_library` names, used when the schema doesn't list its scopes. */
    fun check(text: String, schema: CommitSchema, libraryScopes: Collection<String>): List<SchemaProblem> {
        val message = CommitMessage(text)
        val subject = message.subject ?: return emptyList()
        if (CommitMessage.isGitGenerated(subject.text)) return emptyList()

        val problems = mutableListOf<SchemaProblem>()
        val scopes = schema.knownScopes(libraryScopes)
        checkSubject(subject, schema, scopes, problems)

        val second = message.lines.getOrNull(1)
        if (second != null && second.text.isNotBlank()) {
            problems += SchemaProblem("body-separator", "Leave a blank line between the subject and the body", second.range)
        }

        checkTrailers(message, schema, scopes, problems)
        checkStrayTrailers(message, problems)
        checkYouTrackCommands(message, problems)
        return problems
    }

    /**
     * A `#ISSUE` outside the `YouTrack:` trailer: YouTrack would run the rest of its line as a command and post the lines
     * after it as a comment. Only a warning, since a body may mention an issue on purpose.
     */
    private fun checkYouTrackCommands(message: CommitMessage, problems: MutableList<SchemaProblem>) {
        val trailerLines = message.trailers.filter { it.key == CommitMessage.YOUTRACK }.map { it.line }.toSet()
        for (line in message.lines) {
            if (line in trailerLines) continue
            val id = YOUTRACK_COMMAND.find(line.text)?.groups?.get(1) ?: continue
            problems += SchemaProblem(
                "youtrack-command",
                "YouTrack reads ${id.value} here as a command and posts every line after it as an issue comment; put it in a 'YouTrack:' trailer, the last line",
                line.start + id.range.first..line.start + id.range.last, SchemaProblem.Severity.WARNING,
            )
        }
    }

    /**
     * Lines that look like this format's trailers but that git doesn't read as trailers: they sit in the body, or the
     * last paragraph has a line that isn't `Key: value`. Only a warning, since the body may quote a trailer.
     */
    private fun checkStrayTrailers(message: CommitMessage, problems: MutableList<SchemaProblem>) {
        val trailerLines = message.trailers.map { it.line }.toSet()
        val last = message.paragraphs.lastOrNull()?.takeIf { message.paragraphs.size > 1 }
        val breaker = if (message.trailers.isEmpty()) last?.firstOrNull { !CommitMessage.TRAILER.matches(it.text) } else null
        for (line in message.lines.drop(1)) {
            if (line in trailerLines) continue
            val key = CommitMessage.TRAILER.matchEntire(line.text)?.groupValues?.get(1) ?: continue
            if (key !in TRAILER_KEYS && !key.startsWith(CommitMessage.ASSERT_IDS_PREFIX)) continue
            val why = if (breaker != null && last != null && line in last) {
                "the last paragraph has a line that isn't Key: value ('${breaker.text.take(40)}'), so git reads none of it as trailers"
            } else {
                "git reads trailers only from the last paragraph; move it there"
            }
            problems += SchemaProblem("stray-trailer", "$key: isn't a trailer here: $why", line.range, SchemaProblem.Severity.WARNING)
        }
    }

    private fun checkSubject(subject: CommitMessage.Line, schema: CommitSchema, scopes: Set<String>, problems: MutableList<SchemaProblem>) {
        if (subject.text.length > MAX_SUBJECT) {
            problems += SchemaProblem("subject-length", "The subject is ${subject.text.length} characters; at most $MAX_SUBJECT", subject.start + MAX_SUBJECT until subject.end)
        }
        val header = header(subject.text)
        if (header == null) {
            problems += spacedScopes(subject.text, subject.start)
                ?: SchemaProblem("subject-form", "The subject must read type(scope): text, e.g. fix(rdg): release transient buffers", subject.range)
            return
        }
        checkHeader(header, subject.start, schema, scopes, problems)
        val textStart = subject.end - header.text.length
        when {
            header.text.isBlank() -> problems += SchemaProblem("subject-empty", "The subject has no text after the colon", subject.range)
            header.text.first().isUpperCase() -> problems += SchemaProblem("subject-case", "Start the subject text in lowercase", textStart..textStart)
            header.text.endsWith(".") -> problems += SchemaProblem("subject-period", "Drop the subject's trailing period", subject.end - 1 until subject.end)
        }
    }

    /** The type and scopes of a header that starts at [start] in the message. */
    private fun checkHeader(header: Header, start: Int, schema: CommitSchema, scopes: Set<String>, problems: MutableList<SchemaProblem>) {
        if (header.type !in schema.types) {
            problems += SchemaProblem("unknown-type", "Unknown type '${header.type}'; the schema has ${schema.types.keys.joinToString()}", start until start + header.type.length)
        }
        var offset = start + header.type.length + 1
        for (scope in header.scopes) {
            val range = offset until offset + scope.length
            when {
                !SCOPE.matches(scope) -> problems += SchemaProblem("scope-form", "A scope is lowercase letters, digits, '-' and '.', e.g. rhi.vulkan", if (scope.isEmpty()) offset..offset else range)
                // Old names stay valid but aren't offered
                scope !in scopes -> problems += SchemaProblem("unknown-scope", "Unknown scope '$scope'; the schema has ${(scopes - schema.aliases.keys).sorted().joinToString()}", range)
            }
            offset += scope.length + 1
        }
    }

    private fun checkTrailers(message: CommitMessage, schema: CommitSchema, scopes: Set<String>, problems: MutableList<SchemaProblem>) {
        val trailers = message.trailers
        val schemaLines = trailers.filter { it.key == CommitMessage.SCHEMA }
        val schemaLine = schemaLines.firstOrNull()
        if (schemaLine == null) {
            val where = message.lines.last()
            problems += SchemaProblem("missing-schema", "Add a 'Commit-Schema: ${schema.version}' trailer", where.range)
        } else {
            if (schemaLine.value != schema.version.toString()) {
                problems += SchemaProblem("schema-version", "This repo's schema is version ${schema.version}", schemaLine.valueRange)
            }
            for (extra in schemaLines.drop(1)) problems += SchemaProblem("duplicate-schema", "Commit-Schema appears more than once", extra.line.range)
        }
        val schemaIndex = trailers.indexOfFirst { it.key == CommitMessage.SCHEMA }

        for ((index, trailer) in trailers.withIndex()) {
            if (trailer.isMachine && schemaIndex >= 0 && index < schemaIndex) {
                problems += SchemaProblem("trailer-order", "Check lines go after Commit-Schema", trailer.line.range)
            }
            when (trailer.key) {
                CommitMessage.TESTED -> checkTested(trailer, trailers, schema, problems)
                "Also" -> {
                    val header = header(trailer.value)
                    if (header == null || header.text.isBlank()) {
                        problems += spacedScopes(trailer.value, trailer.valueStart)
                            ?: SchemaProblem("also-form", "Also: takes type(scope): text, like the subject", trailer.valueRange)
                    } else {
                        checkHeader(header, trailer.valueStart, schema, scopes, problems)
                    }
                }
                "Follow-up" -> if (!FOLLOW_UP.matches(trailer.value)) {
                    problems += SchemaProblem("follow-up-form", "Follow-up: takes slug (description), e.g. rdg-pass-capture-scope (per-pass capture scope)", trailer.valueRange)
                }
                "Closes-Follow-up" -> if (!SLUG.matches(trailer.value)) {
                    problems += SchemaProblem("closes-form", "Closes-Follow-up: takes the slug alone", trailer.valueRange)
                }
                "BREAKING-CHANGE" -> if (trailer.value.isBlank()) {
                    problems += SchemaProblem("empty-trailer", "Say what breaks", trailer.line.range)
                }
                "Perf", CommitMessage.CHECKS_TREE -> requirePairs(trailer, problems)
                CommitMessage.YOUTRACK -> {
                    if (!YOUTRACK_FORM.matches(trailer.value)) {
                        problems += SchemaProblem("youtrack-form", "YouTrack: takes #ISSUE [command] or (#ISSUE, #ISSUE) [command], e.g. #NE-138 Verified", trailer.valueRange)
                    }
                    if (trailers.take(index).any { it.key == CommitMessage.YOUTRACK }) {
                        problems += SchemaProblem("duplicate-youtrack", "YouTrack appears more than once; name several issues as (#NE-1, #NE-2)", trailer.line.range)
                    }
                    if (index != trailers.lastIndex) {
                        problems += SchemaProblem("youtrack-last", "YouTrack: goes last: YouTrack posts every line after the command as an issue comment", trailer.line.range)
                    }
                }
                else -> if (trailer.key.startsWith(CommitMessage.ASSERT_IDS_PREFIX)) requirePairs(trailer, problems)
            }
        }
    }

    /** `type(core, game): text`, a header that is only wrong in its spaces: names the fix instead of the whole form. */
    private fun spacedScopes(line: String, start: Int): SchemaProblem? {
        val match = SPACED_HEADER.matchEntire(line) ?: return null
        val scopes = match.groups[2]!!
        val fixed = "${match.groupValues[1]}(${scopes.value.split(',').joinToString(",") { it.trim() }}): ${match.groupValues[3]}"
        return SchemaProblem("scope-form", "Separate scopes with a comma and no space: $fixed", start + scopes.range.first..start + scopes.range.last)
    }

    private fun requirePairs(trailer: CommitMessage.Trailer, problems: MutableList<SchemaProblem>): Map<String, String>? =
        pairs(trailer.value) ?: null.also {
            problems += SchemaProblem("machine-form", "${trailer.key}: takes space-separated key=value pairs", trailer.valueRange)
        }

    private fun checkTested(trailer: CommitMessage.Trailer, all: List<CommitMessage.Trailer>, schema: CommitSchema, problems: MutableList<SchemaProblem>) {
        val match = TESTED.matchEntire(trailer.value)
        if (match == null) {
            problems += SchemaProblem("tested-form", "Tested: takes kind[@backend,backend] [text], e.g. capture@vulkan RenderDoc, bunny scene", trailer.valueRange)
            return
        }
        val kindName = match.groupValues[1]
        val kind = schema.kinds[kindName]
        if (kind == null) {
            problems += SchemaProblem("unknown-kind", "Unknown test kind '$kindName'; the schema has ${schema.kinds.keys.joinToString()}", trailer.valueStart until trailer.valueStart + kindName.length)
            return
        }
        match.groups[2]?.let { group ->
            var offset = trailer.valueStart + group.range.first
            for (backend in group.value.split(',')) {
                if (!BACKEND.matches(backend) || backend !in schema.backends) {
                    problems += SchemaProblem("unknown-backend", "Unknown backend '$backend'; the schema has ${schema.backends.keys.joinToString()}", if (backend.isEmpty()) offset..offset else offset until offset + backend.length)
                }
                offset += backend.length + 1
            }
        }
        val text = match.groupValues[3].trim()
        if (kind.requiresReason && text.isEmpty()) {
            problems += SchemaProblem("tested-reason", "Tested: $kindName needs a reason", trailer.valueRange)
        }
        kind.requiresTrailer?.let { required ->
            if (all.none { it.key == required }) problems += SchemaProblem("tested-trailer", "Tested: $kindName needs a $required: trailer", trailer.valueRange)
        }
        if (CommitMessage.isTestCheckLine(trailer.value)) {
            val pairs = pairs(text)
            if (pairs == null) {
                problems += SchemaProblem("machine-form", "A test check line takes space-separated key=value pairs", trailer.valueRange)
            } else if (pairs["result"] !in UNIT_RESULTS) {
                problems += SchemaProblem("unit-result", "result= is one of ${UNIT_RESULTS.joinToString()}", trailer.valueRange)
            }
        }
    }
}
