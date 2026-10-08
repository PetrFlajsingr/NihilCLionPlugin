package cz.nihil_engine.nihil_utils_plugin.args

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ArgOptionalTomlTest {

    private val toml = """
        [engine]
        label = "Engine"
        filter = "NihilGame"

        [engine.args.scene]
        type = "text"
        default = "sponza"
        optional = true

        [engine.args.frames]
        type = "int"
        default = 8
        optional = true
        enabled_by_default = true
        advanced = true

        [engine.args.crash]
        type = "bool"
        optional = true
        advanced = true

        [engine.presets.perf]
        label = "Perf test"
        scene = "bistro"

        [engine.presets.perf.enabled]
        scene = true
        frames = false
    """.trimIndent()

    private fun parse(text: String): NihilArgsConfig {
        val file = File.createTempFile("nihil_args", ".toml").apply { deleteOnExit() }
        file.writeText(text)
        return NihilArgsConfigParser.parse(file)
    }

    @Test
    fun `optional and advanced flags are read`() {
        val args = parse(toml).profiles.single().args.associateBy { it.key }
        assertTrue(args.getValue("scene").isOptional)
        assertFalse(args.getValue("scene").enabledByDefault)
        assertFalse(args.getValue("scene").advanced)
        assertTrue(args.getValue("frames").isOptional)
        assertTrue(args.getValue("frames").enabledByDefault)
        assertTrue(args.getValue("frames").advanced)
        // Bools are presence flags already, so they can't be optional.
        assertFalse(args.getValue("crash").isOptional)
        assertTrue(args.getValue("crash").advanced)
    }

    @Test
    fun `preset enabled sub-table is folded into values`() {
        val preset = parse(toml).profiles.single().presets.single()
        assertEquals(
            mapOf("scene" to "bistro", "scene.enabled" to "true", "frames.enabled" to "false"),
            preset.values,
        )
    }

    @Test
    fun `optional args and presets survive a write and read back`() {
        val config = parse(toml)
        val reread = parse(NihilArgsConfigWriter.toToml(config))
        assertEquals(config.profiles.single().presets, reread.profiles.single().presets)
        assertEquals(
            config.profiles.single().args.map { Triple(it.isOptional, it.enabledByDefault, it.advanced) },
            reread.profiles.single().args.map { Triple(it.isOptional, it.enabledByDefault, it.advanced) },
        )
    }
}
