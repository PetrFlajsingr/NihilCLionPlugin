package cz.nihil_engine.nihil_utils_plugin.commit_schema

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChangeRulesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val schema = CommitSchemaLoader.parse(
        CommitSchemaTest.ENGINE_SCHEMA.replace("unit = {}", "unit = {}\nmanual = { backend_coverage = true }") +
            "\n[scopes.paths.scripts]\npaths = [\"game/data/scripts/**\"]\n"
    )

    /** The engine's shape: RHI with a backend nested in it, and two libraries declared in one directory. */
    private fun tree(): File {
        val root = tmp.root
        library(root, "src/render/RHI", "RHI", "RHI.Loader")
        library(root, "src/render/RHI/Backends/Vulkan", "RHI.Vulkan")
        library(root, "src/render/RHI/Backends/D3D12", "RHI.D3D12")
        library(root, "src/foundation/Common", "Common")
        library(root, "build/_deps/x", "NotOurs")
        File(root, "src/tests/NihilRDG").mkdirs()
        return root
    }

    private fun library(root: File, dir: String, vararg names: String) {
        File(root, "$dir/CMakeLists.txt").apply { parentFile.mkdirs() }
            .writeText(names.joinToString("\n") { "nihil_library(\n    NAME\n    $it\n    SOURCES a.cpp\n)" })
    }

    private fun check(message: String, vararg paths: String): List<String> {
        val locator = LibraryLocator(tree())
        return ChangeRules.check(message, schema, paths.toList(), locator::librariesOf).map { it.code }
    }

    @Test
    fun `the nearest declaring directory owns a file`() {
        val locator = LibraryLocator(tree())
        assertEquals(setOf("RHI.Vulkan"), locator.librariesOf("src/render/RHI/Backends/Vulkan/Private/Device.cpp"))
        assertEquals(setOf("RHI", "RHI.Loader"), locator.librariesOf("src/render/RHI/Public/NihilRHI/Rhi.ixx"))
        assertEquals(setOf("RDG"), locator.librariesOf("src/tests/NihilRDG/GraphBuilding.cpp"))
        assertEquals(emptySet<String>(), locator.librariesOf("src/tests/LoggerStartup.cpp"))
        assertEquals(emptySet<String>(), locator.librariesOf("README.md"))
        assertEquals(setOf("Common", "RHI", "RHI.Loader", "RHI.Vulkan", "RHI.D3D12"), LibraryLocator.allLibraries(tmp.root))
    }

    @Test
    fun `a library outside src is found too`() {
        val root = tmp.root
        library(root, "game/Gameplay", "Gameplay")
        assertEquals(setOf("Gameplay"), LibraryLocator(root).librariesOf("game/Gameplay/src/World.cpp"))
        assertEquals(setOf("Gameplay"), LibraryLocator.allLibraries(root))
    }

    @Test
    fun `the engine submodule of a game isn't scanned`() {
        val root = tmp.root
        library(root, "engine/src/render/RDG", "RDG")
        library(root, "game/Gameplay", "Gameplay")
        assertEquals(setOf("Gameplay"), LibraryLocator.allLibraries(root))
    }

    @Test
    fun `a source change needs a Tested line`() {
        assertEquals(listOf("tested-required"), check("fix(common): grow vectors\n\nCommit-Schema: 1", "src/foundation/Common/Vector.cpp"))
        assertEquals(emptyList<String>(), check("fix(common): grow vectors\n\nTested: none trivial\nCommit-Schema: 1", "src/foundation/Common/Vector.cpp"))
        assertEquals(emptyList<String>(), check("docs(tools): explain\n\nCommit-Schema: 1", "tools/README.md"))
    }

    @Test
    fun `manual tests name every touched backend`() {
        val vulkanOnly = "fix(rhi.vulkan): keep barriers\n\nTested: manual@vulkan bunny\nCommit-Schema: 1"
        assertEquals(emptyList<String>(), check(vulkanOnly, "src/render/RHI/Backends/Vulkan/Device.cpp"))
        assertEquals(listOf("backend-coverage"), check(vulkanOnly.replace("fix(rhi.vulkan)", "fix(rhi)"), "src/render/RHI/Barriers.cpp"))
        assertEquals(listOf("backend-coverage"), check(vulkanOnly.replace("fix(rhi.vulkan)", "fix(tools)"), "tools/shaders/blit.slang"))
        val both = "fix(rhi): keep barriers\n\nTested: manual@d3d12,vulkan bunny\nCommit-Schema: 1"
        assertEquals(emptyList<String>(), check(both, "src/render/RHI/Barriers.cpp"))
        // unit lines carry their own backend and don't have to cover anything
        assertEquals(emptyList<String>(), check("fix(rhi): keep barriers\n\nTested: unit ran it\nCommit-Schema: 1", "src/render/RHI/Barriers.cpp"))
    }

    @Test
    fun `scopes must cover the changed files`() {
        val message = "fix(common): grow vectors\n\nTested: none trivial\nCommit-Schema: 1"
        assertEquals(listOf("scope-coverage"), check(message, "src/foundation/Common/Vector.cpp", "game/data/scripts/waves.lua"))
        assertEquals(emptyList<String>(), check(message.replace("Tested:", "Also: fix(scripts): spawn later\nTested:"), "src/foundation/Common/Vector.cpp", "game/data/scripts/waves.lua"))
        // Either library of a shared directory covers it, and files no scope claims are ignored
        assertEquals(emptyList<String>(), check(message.replace("fix(common)", "fix(rhi.loader)"), "src/render/RHI/Loader.cpp", "README.md"))
    }

    @Test
    fun `the scope coverage warning shows both ways to fix it`() {
        val message = "feat(common): grow vectors\n\nTested: none trivial\nCommit-Schema: 1"
        val problem = ChangeRules.check(message, schema, listOf("game/data/scripts/waves.lua"), LibraryLocator(tree())::librariesOf).single()
        assertEquals(
            "The scopes don't cover game/data/scripts/waves.lua. Add scripts to the subject (feat(common,scripts): grow vectors), " +
                "or, for a change of another type, add a trailer: Also: <type>(scripts): <what changed>",
            problem.message,
        )
    }
}
