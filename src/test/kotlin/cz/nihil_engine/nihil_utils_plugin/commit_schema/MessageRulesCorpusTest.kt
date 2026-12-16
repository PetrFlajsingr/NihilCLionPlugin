package cz.nihil_engine.nihil_utils_plugin.commit_schema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Runs the shared corpus (see its README.md) through [MessageRules]. */
class MessageRulesCorpusTest {

    private val corpus = File(javaClass.getResource("/commit_schema_corpus/schema.toml")!!.toURI()).parentFile
    private val schema = CommitSchemaLoader.parse(File(corpus, "schema.toml").readText())

    @Test
    fun `every corpus case produces its expected codes`() {
        val cases = File(corpus, "cases").listFiles { f -> f.name.endsWith(".txt") }!!.sortedBy { it.name }
        assertTrue(cases.isNotEmpty())
        val failures = cases.mapNotNull { case ->
            val expected = File(case.path.removeSuffix(".txt") + ".expected").readLines().filter { it.isNotBlank() }.sorted()
            val actual = MessageRules.check(case.readText(), schema, emptySet()).map { it.code }.sorted()
            if (actual == expected) null else "${case.nameWithoutExtension}: expected $expected, got $actual"
        }
        assertEquals("", failures.joinToString("\n"))
    }

    @Test
    fun `problem ranges point into the message`() {
        val text = "fix(render): Release buffers.\n\nTested: manual@metal arena\nCommit-Schema: 1\n"
        val problems = MessageRules.check(text, schema, emptySet()).associate { it.code to text.substring(it.range) }
        assertEquals("render", problems["unknown-scope"])
        assertEquals("R", problems["subject-case"])
        assertEquals("metal", problems["unknown-backend"])
    }

    @Test
    fun `a YouTrack command outside its trailer points at the issue id`() {
        val text = "fix(rdg): keep barriers #NE-138 Fixed\n\nTested: build-only\nCommit-Schema: 1"
        val problem = MessageRules.check(text, schema, emptySet()).single()
        assertEquals("youtrack-command", problem.code)
        assertEquals("#NE-138", text.substring(problem.range))
    }

    @Test
    fun `spaces between scopes name the fix`() {
        val text = "fix(rdg, rhi): keep barriers\n\nTested: build-only\nCommit-Schema: 1"
        val problem = MessageRules.check(text, schema, emptySet()).single()
        assertEquals("Separate scopes with a comma and no space: fix(rdg,rhi): keep barriers", problem.message)
        assertEquals("rdg, rhi", text.substring(problem.range))
    }

    @Test
    fun `an unknown scope lists the valid ones without old names`() {
        val problem = MessageRules.check("fix(render): release buffers\n\nTested: build-only\nCommit-Schema: 1", schema, emptySet()).single()
        assertEquals("Unknown scope 'render'; the schema has cmake, common, lua, matsys, rdg, rendercore, rhi, rhi.d3d12, rhi.vulkan, tests, tools", problem.message)
    }

    @Test
    fun `the vendored corpus matches the engine's`() {
        val engine = System.getenv("NIHIL_ENGINE_DIR")?.let { File(it, "tools/commit-schema/tests") }
        assumeTrue("NIHIL_ENGINE_DIR isn't set or has no corpus yet", engine != null && engine.isDirectory)
        val ours = corpus.walkTopDown().filter { it.isFile && it.name != "README.md" }.associateBy { it.relativeTo(corpus).invariantSeparatorsPath }
        val theirs = engine!!.walkTopDown().filter { it.isFile && it.name != "README.md" }.associateBy { it.relativeTo(engine).invariantSeparatorsPath }
        assertEquals(theirs.keys.sorted(), ours.keys.sorted())
        for ((path, file) in ours) assertEquals(path, theirs.getValue(path).readText(), file.readText())
    }
}
