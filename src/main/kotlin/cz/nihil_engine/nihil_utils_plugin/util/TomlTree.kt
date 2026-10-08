package cz.nihil_engine.nihil_utils_plugin.util

/**
 * A TOML reader for files that need more than [SimpleToml]: nested tables, dotted keys, inline tables and arrays of
 * any value, over several lines. It reads into plain maps (insertion order kept), lists, strings, Longs, Doubles and
 * Booleans. Multi-line strings, dates and arrays of tables (`[[x]]`) aren't supported and fail with a [TomlException].
 */
object TomlTree {

    class TomlException(message: String) : Exception(message)

    fun parse(text: String): Map<String, Any?> = Parser(text).parse()

    private class Parser(private val s: String) {
        private var i = 0
        private val root = LinkedHashMap<String, Any?>()

        fun parse(): Map<String, Any?> {
            var current = root
            while (true) {
                skipBlank()
                if (i >= s.length) return root
                if (s[i] == '[') {
                    if (s.startsWith("[[", i)) fail("arrays of tables ([[...]]) aren't supported")
                    i++
                    val keys = keyPath()
                    expect(']')
                    current = tableAt(keys)
                } else {
                    val keys = keyPath()
                    expect('=')
                    put(current, keys, value())
                }
                endOfLine()
            }
        }

        private fun tableAt(keys: List<String>): LinkedHashMap<String, Any?> {
            var table = root
            for (key in keys) {
                @Suppress("UNCHECKED_CAST")
                table = when (val existing = table[key]) {
                    null -> LinkedHashMap<String, Any?>().also { table[key] = it }
                    is LinkedHashMap<*, *> -> existing as LinkedHashMap<String, Any?>
                    else -> fail("'${keys.joinToString(".")}' is already a value, not a table")
                }
            }
            return table
        }

        private fun put(table: LinkedHashMap<String, Any?>, keys: List<String>, value: Any?) {
            var target = table
            for (key in keys.dropLast(1)) {
                @Suppress("UNCHECKED_CAST")
                target = when (val existing = target[key]) {
                    null -> LinkedHashMap<String, Any?>().also { target[key] = it }
                    is LinkedHashMap<*, *> -> existing as LinkedHashMap<String, Any?>
                    else -> fail("'$key' is already a value, not a table")
                }
            }
            if (keys.last() in target) fail("'${keys.joinToString(".")}' is defined twice")
            target[keys.last()] = value
        }

        private fun keyPath(): List<String> {
            val keys = mutableListOf<String>()
            while (true) {
                skipSpaces()
                keys += when (peek()) {
                    '"' -> basicString()
                    '\'' -> literalString()
                    else -> {
                        val start = i
                        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '-')) i++
                        if (start == i) fail("expected a key")
                        s.substring(start, i)
                    }
                }
                skipSpaces()
                if (peek() != '.') return keys
                i++
            }
        }

        private fun value(): Any? {
            skipSpaces()
            return when (peek()) {
                '"' -> if (s.startsWith("\"\"\"", i)) fail("multi-line strings aren't supported") else basicString()
                '\'' -> if (s.startsWith("'''", i)) fail("multi-line strings aren't supported") else literalString()
                '[' -> array()
                '{' -> inlineTable()
                't' -> word("true", true)
                'f' -> word("false", false)
                else -> number()
            }
        }

        private fun array(): List<Any?> {
            expect('[')
            val items = mutableListOf<Any?>()
            while (true) {
                skipBlank()
                if (peek() == ']') { i++; return items }
                items += value()
                skipBlank()
                when (peek()) {
                    ',' -> i++
                    ']' -> { i++; return items }
                    else -> fail("expected ',' or ']' in an array")
                }
            }
        }

        private fun inlineTable(): Map<String, Any?> {
            expect('{')
            val table = LinkedHashMap<String, Any?>()
            skipSpaces()
            if (peek() == '}') { i++; return table }
            while (true) {
                val keys = keyPath()
                expect('=')
                put(table, keys, value())
                skipSpaces()
                when (peek()) {
                    ',' -> i++
                    '}' -> { i++; return table }
                    else -> fail("expected ',' or '}' in an inline table")
                }
            }
        }

        private fun basicString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                if (i >= s.length || s[i] == '\n') fail("unterminated string")
                val ch = s[i++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= s.length) fail("unterminated string")
                        when (val esc = s[i++]) {
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            'r' -> out.append('\r')
                            '"', '\\' -> out.append(esc)
                            'u' -> { out.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> fail("unknown escape \\$esc")
                        }
                    }
                    else -> out.append(ch)
                }
            }
        }

        private fun literalString(): String {
            expect('\'')
            val end = s.indexOf('\'', i)
            if (end < 0 || s.substring(i, end).contains('\n')) fail("unterminated string")
            return s.substring(i, end).also { i = end + 1 }
        }

        private fun word(text: String, value: Boolean): Boolean {
            if (!s.startsWith(text, i)) fail("unexpected value")
            i += text.length
            return value
        }

        private fun number(): Number {
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] in "+-_.")) i++
            val token = s.substring(start, i).replace("_", "")
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: fail(if (token.isEmpty()) "expected a value" else "unsupported value '$token'")
        }

        private fun peek(): Char? = s.getOrNull(i)

        private fun expect(ch: Char) {
            skipSpaces()
            if (peek() != ch) fail("expected '$ch'")
            i++
        }

        private fun skipSpaces() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
        }

        /** Spaces, newlines and comments. */
        private fun skipBlank() {
            while (i < s.length) {
                when (s[i]) {
                    ' ', '\t', '\r', '\n' -> i++
                    '#' -> while (i < s.length && s[i] != '\n') i++
                    else -> return
                }
            }
        }

        private fun endOfLine() {
            skipSpaces()
            if (peek() == '#') while (i < s.length && s[i] != '\n') i++
            if (peek() == '\r') i++
            if (i < s.length && s[i] != '\n') fail("expected the end of the line")
        }

        private fun fail(message: String): Nothing {
            val line = s.substring(0, i.coerceAtMost(s.length)).count { it == '\n' } + 1
            throw TomlException("line $line: $message")
        }
    }
}
