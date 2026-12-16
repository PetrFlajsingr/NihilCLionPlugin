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

    /**
     * The engine's shape: RHI with backend plugins nested in it, two libraries declared in one directory, a tool, and
     * test plugins under src/tests.
     */
    private fun tree(): File {
        val root = tmp.root
        library(root, "src/render/RHI", "RHI", "RHI.Loader")
        write(root, "src/render/RHI/Backends/Vulkan/CMakeLists.txt",
            "nihil_plugin(\n    NAME RHI.Vulkan\n    PLATFORMS windows)\nnihil_plugin_module(PLUGIN RHI.Vulkan NAME RHI.Vulkan.Module TYPE Runtime)")
        library(root, "src/render/RHI/Backends/D3D12", "RHI.D3D12", call = "nihil_plugin")
        library(root, "src/tools/NihilMeshletConverter", "MeshletConverter", call = "nihil_tool_executable")
        library(root, "src/foundation/Common", "Common")
        library(root, "build/_deps/x", "NotOurs")
        // Test plugins belong to their test executable, and Test.${NAME} is generated, not a name
        write(root, "src/tests/NihilPlugins/CMakeLists.txt",
            "nihil_plugin(NAME Test.Api)\nforeach (NAME A B)\n    nihil_plugin(NAME Test.\${NAME})\nendforeach ()")
        File(root, "src/tests/NihilRDG").mkdirs()
        return root
    }

    private fun write(root: File, path: String, text: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    private fun library(root: File, dir: String, vararg names: String, call: String = "nihil_library") {
        write(root, "$dir/CMakeLists.txt", names.joinToString("\n") { "$call(\n    NAME\n    $it\n    SOURCES a.cpp\n)" })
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
        assertEquals(setOf("MeshletConverter"), locator.librariesOf("src/tools/NihilMeshletConverter/MeshletConverter.ixx"))
        assertEquals(setOf("RDG"), locator.librariesOf("src/tests/NihilRDG/GraphBuilding.cpp"))
        assertEquals(setOf("Plugins"), locator.librariesOf("src/tests/NihilPlugins/Api.cpp"))
        assertEquals(emptySet<String>(), locator.librariesOf("src/tests/LoggerStartup.cpp"))
        assertEquals(emptySet<String>(), locator.librariesOf("README.md"))
        assertEquals(setOf("Common", "RHI", "RHI.Loader", "RHI.Vulkan", "RHI.D3D12", "MeshletConverter"), LibraryLocator.allLibraries(tmp.root))
        assertEquals(emptyList<String>(), LibraryLocator.targetNamesIn("nihil_plugin(NAME Test.\${NAME})").toList())
    }

    @Test
    fun `a platform root holds the platform layer of libraries declared elsewhere`() {
        val root = tree()
        write(root, "src/platforms/Windows/Platform.cmake", "nihil_define_platform(Windows)")
        write(root, "src/platforms/SDL/Backend.cmake", "nihil_define_platform_backend(SDL)")
        val locator = LibraryLocator(root)
        assertEquals(setOf("HAL"), locator.librariesOf("src/platforms/Windows/HAL/File.cpp"))
        assertEquals(setOf("HAL"), locator.librariesOf("src/platforms/Windows/Tests/NihilHAL/CrashPath.cpp"))
        assertEquals(setOf("Platform"), locator.librariesOf("src/platforms/SDL/Platform/Window.cpp"))
        assertEquals(emptySet<String>(), locator.librariesOf("src/platforms/Windows/Platform.cmake"))
        assertEquals(emptySet<String>(), locator.librariesOf("src/elsewhere/HAL/File.cpp"))
    }

    @Test
    fun `owners enclosing a plugin come after it`() {
        val locator = LibraryLocator(tree())
        val owners = locator.ownersOf("src/render/RHI/Backends/Vulkan/Private/Device.cpp")
        assertEquals(listOf(setOf("RHI.Vulkan"), setOf("RHI", "RHI.Loader")), owners.map { it.libraries })
        assertEquals(File(tmp.root, "src/render/RHI"), owners[1].dir)
        assertEquals(listOf(setOf("RDG")), locator.ownersOf("src/tests/NihilRDG/GraphBuilding.cpp").map { it.libraries })
    }

    @Test
    fun `a tool is a scope`() {
        val message = "fix(meshletconverter): keep lods\n\nTested: none trivial\nCommit-Schema: 1"
        assertEquals(emptyList<String>(), check(message, "src/tools/NihilMeshletConverter/MeshletConverter.ixx", "src/tests/NihilMeshletConverter/Lods.cpp"))
        assertEquals(emptyList<String>(), MessageRules.check(message, schema, LibraryLocator.allLibraries(tree()).map { it.lowercase() }.toSet()).map { it.code })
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
