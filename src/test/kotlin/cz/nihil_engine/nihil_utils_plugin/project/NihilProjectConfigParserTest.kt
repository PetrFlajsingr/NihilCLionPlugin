package cz.nihil_engine.nihil_utils_plugin.project

import cz.nihil_engine.nihil_utils_plugin.util.SimpleToml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NihilProjectConfigParserTest {

    private fun parse(text: String) = NihilProjectConfigParser.fromTables(SimpleToml.parse(text.lines()))

    @Test
    fun `missing file turns everything off`() {
        val config = NihilProjectConfigParser.parse(File("does/not/exist/nihil_plugin.toml"))
        assertFalse(config.present)
        NihilFeature.entries.forEach { assertFalse(config.isEnabled(it)) }
    }

    @Test
    fun `full example from the design`() {
        val config = parse(
            """
            [features]
            build_target_selector = true
            tool_buttons = true          # Dashboard, Tracy, RenderDoc, Log Viewer
            args_popup = false
            assert_menu = true

            [build_selector]
            axes = ["variant", "target", "engine"]
            exclude = ["test-windows-ext", "*-tools"]

            [build_selector.labels]
            variant = "Configuration"

            [build_selector.defaults]
            target = "Game"
            engine = "Submodule"

            [build_selector.cache_variables]
            target = "NIHIL_BUILD_TARGET"

            [platforms.PC]
            label = "PC"
            os = "host"

            [platforms.SteamDeck]
            label = "Steam Deck"
            os = "Linux"
            debug_profile = "Steam Deck"
            run = ["python3", "${'$'}{PROJECT_DIR}/scripts/deck.py", "ide-run", "--exe", "${'$'}{EXE}", "--"]   # one line

            [platforms.SteamDeck.only]
            target = ["Game"]
            """.trimIndent()
        )
        assertTrue(config.present)
        assertEquals(setOf(NihilFeature.BUILD_TARGET_SELECTOR, NihilFeature.TOOL_BUTTONS, NihilFeature.ASSERT_MENU), config.features)
        assertEquals(emptyList<String>(), config.problems)
        val selector = config.buildSelector
        assertEquals(listOf("variant", "target", "engine"), selector.axes)
        assertEquals("Configuration", selector.label("variant"))
        assertEquals("Engine", selector.label("engine"))
        assertEquals(mapOf("target" to "Game", "engine" to "Submodule"), selector.defaults)
        assertTrue(selector.isExcluded("linux-debug-tools"))
        assertFalse(selector.isExcluded("linux-debug"))
        assertEquals(listOf("PC", "SteamDeck"), selector.platforms.map { it.id })
        val deck = selector.platforms[1]
        assertEquals(
            PlatformConfig(
                id = "SteamDeck", label = "Steam Deck", os = "Linux", debugProfile = "Steam Deck",
                run = listOf("python3", "${'$'}{PROJECT_DIR}/scripts/deck.py", "ide-run", "--exe", "${'$'}{EXE}", "--"),
                only = mapOf("target" to listOf("Game")),
            ),
            deck,
        )
        assertTrue(selector.platforms[0].buildsForHost)
        assertTrue(deck.allows(mapOf("target" to "game")))
        assertFalse(deck.allows(mapOf("target" to "Editor")))
    }

    @Test
    fun `empty file is present with every feature off and the default selector`() {
        val config = parse("")
        assertTrue(config.present)
        assertEquals(emptySet<NihilFeature>(), config.features)
        assertEquals(BuildSelectorConfig(), config.buildSelector)
        assertEquals(listOf(PlatformConfig("PC")), config.buildSelector.platforms)
    }

    @Test
    fun `bad values are reported and replaced`() {
        val config = parse(
            """
            [features]
            tool_buttons = yes
            speculo = true
            [build_targets]
            targets = ["Game", "Tools"]
            [build_selector]
            axes = ["a", "b", "os", "c", "d", "e"]
            colour = "red"
            [platforms.Deck.only]
            target = ["Game"]
            [platforms.X.Y]
            os = "Linux"
            """.trimIndent()
        )
        assertFalse(config.isEnabled(NihilFeature.TOOL_BUTTONS))
        assertEquals(listOf("a", "b", "c", "d"), config.buildSelector.axes)
        assertEquals(listOf(PlatformConfig("PC")), config.buildSelector.platforms)
        // tool_buttons, speculo, build_targets, the os axis, too many axes, colour, only without a platform, X.Y
        assertEquals(config.problems.joinToString("\n"), 8, config.problems.size)
    }

    @Test
    fun `commit tests profile and target overrides`() {
        val config = parse(
            """
            [features]
            commit_tests = true
            commit_assert_ids = true
            [commit_tests]
            profile = "Test (debug)"
            [commit_tests.targets]
            RDG = ["NihilTestRDG_vulkan"]
            Lua = []
            Bad = "NihilTestBad"
            """.trimIndent()
        )
        assertTrue(config.isEnabled(NihilFeature.COMMIT_TESTS))
        assertTrue(config.isEnabled(NihilFeature.COMMIT_ASSERT_IDS))
        assertEquals("Test (debug)", config.commitTests.profile)
        assertEquals(mapOf("RDG" to listOf("NihilTestRDG_vulkan"), "Lua" to emptyList()), config.commitTests.targets)
        assertEquals(1, config.problems.size)
    }

    @Test
    fun `commit tests default to the release test profile`() {
        assertEquals(CommitTestsConfig(), parse("").commitTests)
        assertEquals("Test (release)", CommitTestsConfig().profile)
    }

    @Test
    fun `feature flags and cvars with port and poll interval`() {
        val config = parse(
            """
            [features]
            feature_flags = true
            cvars = true
            [cvars]
            port = 9000
            poll_interval_ms = 5_000
            """.trimIndent()
        )
        assertTrue(config.isEnabled(NihilFeature.FEATURE_FLAGS))
        assertTrue(config.isEnabled(NihilFeature.CVARS))
        assertEquals(CVarsConfig(9000, 5000), config.cvars)
        assertEquals(emptyList<String>(), config.problems)
    }

    @Test
    fun `bad cvar numbers fall back to the defaults`() {
        val config = parse("[cvars]\nport = 70000\npoll_interval_ms = often\n")
        assertEquals(CVarsConfig(), config.cvars)
        assertEquals(2, config.problems.size)
        assertEquals(CVarsConfig(), parse("").cvars)
    }
}
