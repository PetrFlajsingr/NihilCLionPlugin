package cz.nihil_engine.nihil_utils_plugin.commit_schema

import cz.nihil_engine.nihil_utils_plugin.util.TomlTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CommitSchemaTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `gitignore-style globs`() {
        fun m(pattern: String, path: String) = PathGlob(pattern).matches(path)
        // No slash: a name at any depth
        assertTrue(m("*.cpp", "src/render/RDG/Graph.cpp"))
        assertTrue(m("CMakeLists.txt", "game/CMakeLists.txt"))
        assertFalse(m("*.cpp", "src/render/RDG/Graph.cppm"))
        // A slash anchors at the root
        assertTrue(m("game/data/scripts/**", "game/data/scripts/enemies/aegis.lua"))
        assertFalse(m("game/data/scripts/**", "engine/game/data/scripts/x.lua"))
        assertTrue(m("/CMakeLists.txt", "CMakeLists.txt"))
        assertFalse(m("/CMakeLists.txt", "src/CMakeLists.txt"))
        // A matched directory matches everything in it
        assertTrue(m("/engine", "engine"))
        assertTrue(m("cmake", "cmake/NihilFlags.cmake"))
        assertTrue(m("src/tests/*", "src/tests/LoggerStartup.cpp"))
        // * stays in a segment, ** spans them
        assertTrue(m("game/src/Sprite*", "game/src/SpriteRenderer.cpp"))
        assertFalse(m("game/*.cpp", "game/src/main.cpp"))
        assertTrue(m("game/**/*.cpp", "game/main.cpp"))
        assertTrue(m("game/**/*.cpp", "game/src/deep/main.cpp"))
        // Trailing slash: directories only
        assertTrue(m("data/", "game/data/x.toml"))
        assertFalse(m("data/", "game/data"))
        assertTrue(m("*.[ch]pp", "a/b.hpp"))
        assertFalse(m("*.[!ch]pp", "a/b.hpp"))
    }

    @Test
    fun `toml tree reads tables, dotted keys, inline tables and multi-line arrays`() {
        val tree = TomlTree.parse(
            """
            version = 1  # a comment
            [types]
            feat = { title = "Features", changelog = true }
            [scopes]
            aliases = { lua = ["nihillua"] }
            [tested]
            required_for = [
                "*.cpp",   # sources
                '*.slang',
            ]
            none.requires_reason = true
            [tested.kinds]
            unit = {}
            """.trimIndent()
        )
        assertEquals(1L, tree["version"])
        assertEquals(mapOf("title" to "Features", "changelog" to true), (tree["types"] as Map<*, *>)["feat"])
        val tested = tree["tested"] as Map<*, *>
        assertEquals(listOf("*.cpp", "*.slang"), tested["required_for"])
        assertEquals(mapOf("requires_reason" to true), tested["none"])
        assertEquals(mapOf("unit" to emptyMap<String, Any?>()), tested["kinds"])
    }

    @Test(expected = TomlTree.TomlException::class)
    fun `toml tree rejects a key defined twice`() {
        TomlTree.parse("a = 1\na = 2")
    }

    @Test
    fun `a game schema extends the engine's through engine`() {
        val root = tmp.root
        write(root, "engine/tools/commit-schema/schema.toml", ENGINE_SCHEMA)
        write(
            root, "tools/commit-schema/schema.toml",
            """
            extends = "engine/tools/commit-schema/schema.toml"

            [types]
            balance = { title = "Balance" }

            [scopes.paths]
            scripts = { paths = ["game/data/scripts/**"] }

            [shared_gpu]
            paths = ["*.slang", "game/src/Sprite*"]

            [tested.kinds]
            playtest = { backend_coverage = true }
            """.trimIndent()
        )
        val result = CommitSchemaLoader.load(File(root, "tools/commit-schema/schema.toml"), root)
        assertEquals(emptyList<String>(), result.problems)
        val schema = result.schema!!
        assertEquals(setOf("feat", "fix", "balance"), schema.types.keys)
        assertEquals(setOf("tools", "scripts"), schema.pathScopes.keys)
        // Tables merge, arrays replace
        assertEquals(listOf("RHI", "RDG"), schema.sharedGpu.libraries)
        assertEquals(listOf("*.slang", "game/src/Sprite*"), schema.sharedGpu.paths.map { it.pattern })
        assertEquals(setOf("unit", "none", "playtest"), schema.kinds.keys)
        assertTrue(schema.kinds.getValue("none").requiresReason)
        assertEquals(setOf("d3d12", "vulkan"), schema.backends.keys)
        assertEquals(2, result.files.size)
    }

    @Test
    fun `problems instead of a schema`() {
        val root = tmp.root
        write(root, "a.toml", "extends = \"b.toml\"\n$ENGINE_SCHEMA")
        write(root, "b.toml", "extends = \"a.toml\"")
        assertTrue(CommitSchemaLoader.load(File(root, "a.toml"), root).problems.single().contains("cycle"))

        assertTrue(CommitSchemaLoader.load(File(root, "missing.toml"), root).problems.single().contains("doesn't exist"))

        write(root, "bad.toml", "version = 1\n[types]\nfeat = 3\n")
        val bad = CommitSchemaLoader.load(File(root, "bad.toml"), root)
        assertNull(bad.schema)
        assertTrue(bad.problems.any { it.startsWith("[types] feat") })
        assertTrue(bad.problems.any { it.startsWith("[tested.kinds]") })
    }

    @Test
    fun `aliases name old scopes`() {
        val schema = CommitSchemaLoader.parse(ENGINE_SCHEMA)
        assertEquals("lua", schema.canonicalScope("nihillua"))
        assertEquals(setOf("rdg", "lua", "tools", "nihillua"), schema.knownScopes(listOf("RDG", "Lua")))
    }

    private fun write(root: File, path: String, text: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    companion object {
        val ENGINE_SCHEMA = """
            version = 1

            [types]
            feat = { title = "Features" }
            fix  = { title = "Fixes" }

            [scopes]
            libraries = "cmake"
            aliases   = { lua = ["nihillua"] }

            [scopes.paths]
            tools = { paths = ["tools/**"] }

            [backends]
            d3d12  = { libraries = ["RHI.D3D12"], test_suffix = "_d3d12" }
            vulkan = { libraries = ["RHI.Vulkan"], test_suffix = "_vulkan" }

            [shared_gpu]
            libraries = ["RHI", "RDG"]
            paths     = ["*.slang"]

            [tested]
            required_for = ["*.cpp", "CMakeLists.txt"]

            [tested.kinds]
            unit = {}
            none = { requires_reason = true }
        """.trimIndent()
    }
}
