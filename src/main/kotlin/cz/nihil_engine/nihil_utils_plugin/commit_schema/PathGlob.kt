package cz.nihil_engine.nihil_utils_plugin.commit_schema

/**
 * A gitignore-style pattern, matched against paths relative to the repo root with `/` separators:
 * - without a `/` (other than a trailing one) it matches a file or directory name at any depth: `*.cpp`, `CMakeLists.txt`;
 * - with one it is anchored at the root: `game/data/scripts`, and a leading `/` anchors a plain name: `/engine`;
 * - a pattern that matches a directory matches everything in it, and a trailing `/` matches directories only;
 * - `*` and `?` stay within one path segment, `**` spans any number of them, `[abc]` and `[!abc]` are character classes.
 */
class PathGlob(val pattern: String) {

    private val directoryOnly: Boolean
    private val anchored: Boolean
    private val regex: Regex

    init {
        var p = pattern.trim()
        directoryOnly = p.endsWith("/")
        p = p.trimEnd('/')
        anchored = p.startsWith("/") || '/' in p
        regex = Regex(toRegex(p.trimStart('/')))
    }

    fun matches(path: String): Boolean {
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        // Index i: the first i + 1 segments, a directory unless it is the whole path
        val candidates = segments.indices.filter { !directoryOnly || it < segments.lastIndex }
        return if (anchored) {
            candidates.any { regex.matches(segments.subList(0, it + 1).joinToString("/")) }
        } else {
            candidates.any { regex.matches(segments[it]) }
        }
    }

    override fun toString() = pattern

    override fun equals(other: Any?) = other is PathGlob && other.pattern == pattern

    override fun hashCode() = pattern.hashCode()

    private companion object {
        fun toRegex(glob: String): String {
            val out = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val ch = glob[i]
                when {
                    glob.startsWith("**/", i) && (i == 0 || glob[i - 1] == '/') -> { out.append("(?:.*/)?"); i += 3; continue }
                    glob.startsWith("**", i) -> { out.append(".*"); i += 2; continue }
                    ch == '*' -> out.append("[^/]*")
                    ch == '?' -> out.append("[^/]")
                    ch == '[' -> {
                        val end = glob.indexOf(']', i + 2)
                        if (end < 0) {
                            out.append("\\[")
                        } else {
                            val body = glob.substring(i + 1, end)
                            val negated = body.startsWith("!")
                            val chars = body.removePrefix("!").replace("\\", "\\\\").replace("[", "\\[")
                            out.append(if (negated) "[^/$chars]" else "[$chars]")
                            i = end + 1
                            continue
                        }
                    }
                    else -> out.append(Regex.escape(ch.toString()))
                }
                i++
            }
            return out.toString()
        }
    }
}
