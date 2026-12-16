package cz.nihil_engine.nihil_utils_plugin.commit_checks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TestSelectionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val targets = listOf("NihilTestCommon", "NihilTestRegex", "NihilTestRDG_vulkan", "NihilTestRDG_d3d12", "NihilTestCommonExtras")

    private fun tree(): File {
        val root = tmp.root
        fun write(path: String, text: String = "") = File(root, path).apply { parentFile.mkdirs(); writeText(text) }
        write("src/foundation/CMakeLists.txt", "add_subdirectory(Common)")
        write("src/foundation/Common/CMakeLists.txt", "nihil_library(\n NAME\n Common\n SOURCES a.cpp)\nnihil_library(NAME AllocStatics STATIC)")
        write("src/foundation/Common/Public/NihilCommon/Vector.ixx")
        write("src/render/RDG/CMakeLists.txt", "nihil_library(NAME RDG)")
        write("src/render/RDG/Private/Graph.cpp")
        write("src/apps/Game/main.cpp")
        write("src/tests/LoggerStartup.cpp")
        write("src/tests/NihilCommon/Vector.cpp")
        write("src/tests/NihilRegex/regex.cpp")
        return root
    }

    private fun select(root: File, vararg paths: String, overrides: Map<String, List<String>> = emptyMap(), available: List<String> = targets) =
        TestSelection.select(root, paths.map { File(root, it) }, available, overrides)

    /** The engine's other target kinds: plugins nested in their host library, a tool, and a platform root. */
    private fun extendedTree(): File {
        val root = tree()
        fun write(path: String, text: String = "") = File(root, path).apply { parentFile.mkdirs(); writeText(text) }
        write("src/render/MatSys/CMakeLists.txt", "nihil_library(NAME MatSys)")
        write("src/render/MatSys/Plugins/Slang/CMakeLists.txt", "nihil_plugin(NAME MatSys.Slang)")
        write("src/render/MatSys/Plugins/Slang/Compiler.cpp")
        write("src/render/RHI/CMakeLists.txt", "nihil_library(NAME RHI)")
        write("src/render/RHI/Backends/Vulkan/CMakeLists.txt", "nihil_plugin(\n NAME RHI.Vulkan\n PLATFORMS windows)")
        write("src/render/RHI/Backends/Vulkan/Device.cpp")
        write("src/tools/NihilMeshletConverter/CMakeLists.txt", "nihil_tool_executable(\n NAME\n MeshletConverter)")
        write("src/tools/NihilMeshletConverter/main.cpp")
        write("src/foundation/HAL/CMakeLists.txt", "nihil_library(NAME HAL)")
        write("src/platforms/Windows/Platform.cmake", "nihil_define_platform(Windows)")
        write("src/platforms/Windows/HAL/File.cpp")
        write("src/platforms/Windows/Tests/NihilHAL/CrashPath.cpp")
        return root
    }

    private val extendedTargets = targets + listOf("NihilTestMatSys", "NihilTestRHI", "NihilTestRHI_vulkan", "NihilTestRHI_d3d12", "NihilTestMeshletConverter", "NihilTestHAL")

    @Test
    fun `a plugin without tests of its own is tested by its host library`() {
        val root = extendedTree()
        val selected = select(root, "src/render/MatSys/Plugins/Slang/Compiler.cpp", available = extendedTargets).single()
        assertEquals("MatSys", selected.library)
        assertEquals(listOf("NihilTestMatSys"), selected.targets)
        assertTrue(File(root, "src/render/MatSys").canonicalFile in selected.inputs)
        assertEquals(setOf("MatSys.Slang"), TestSelection.librariesTouched(root, listOf(File(root, "src/render/MatSys/Plugins/Slang/Compiler.cpp"))).libraries)
    }

    @Test
    fun `a toml entry for a plugin stops the fallback`() {
        val root = extendedTree()
        val vulkan = "src/render/RHI/Backends/Vulkan/Device.cpp"
        assertEquals(listOf("NihilTestRHI", "NihilTestRHI_d3d12", "NihilTestRHI_vulkan"), select(root, vulkan, available = extendedTargets).single().targets)
        val overridden = select(root, vulkan, overrides = mapOf("RHI.Vulkan" to listOf("NihilTestRHI_vulkan")), available = extendedTargets).single()
        assertEquals("RHI.Vulkan", overridden.library)
        assertEquals(listOf("NihilTestRHI_vulkan"), overridden.targets)
        assertTrue(select(root, vulkan, overrides = mapOf("RHI.Vulkan" to emptyList()), available = extendedTargets).isEmpty())
    }

    @Test
    fun `a tool selects its own tests`() {
        val selected = select(extendedTree(), "src/tools/NihilMeshletConverter/main.cpp", available = extendedTargets)
        assertEquals(listOf("NihilTestMeshletConverter"), selected.single().targets)
    }

    @Test
    fun `platform layer files select their library's tests and are among its inputs`() {
        val root = extendedTree()
        val layer = select(root, "src/platforms/Windows/HAL/File.cpp", available = extendedTargets).single()
        assertEquals("HAL", layer.library)
        assertEquals(listOf("NihilTestHAL"), layer.targets)
        val inputs = layer.inputs.map { it.relativeTo(root.canonicalFile).invariantSeparatorsPath }
        assertEquals(listOf("src/foundation/HAL", "src/platforms/Windows/HAL", "src/platforms/Windows/Tests/NihilHAL", "src/tests/LoggerStartup.cpp"), inputs)
        assertEquals(listOf("HAL"), select(root, "src/platforms/Windows/Tests/NihilHAL/CrashPath.cpp", available = extendedTargets).map { it.library })
        assertTrue(select(root, "src/platforms/Windows/Platform.cmake", available = extendedTargets).isEmpty())
    }

    @Test
    fun `a library source selects its tests`() {
        val root = tree()
        val selected = select(root, "src/foundation/Common/Public/NihilCommon/Vector.ixx")
        assertEquals(listOf("Common"), selected.map { it.library })
        assertEquals(listOf("NihilTestCommon"), selected.single().targets)
    }

    @Test
    fun `libraries without tests and files outside libraries select nothing`() {
        val root = tree()
        val touched = TestSelection.librariesTouched(root, listOf(File(root, "src/foundation/Common/a.cpp"), File(root, "src/apps/Game/main.cpp")))
        assertEquals(setOf("Common", "AllocStatics"), touched.libraries)
        assertEquals(listOf("Common"), select(root, "src/foundation/Common/a.cpp", "src/apps/Game/main.cpp").map { it.library })
    }

    @Test
    fun `variant targets belong to their library`() {
        val root = tree()
        assertEquals(listOf("NihilTestRDG_d3d12", "NihilTestRDG_vulkan"), select(root, "src/render/RDG/Private/Graph.cpp").single().targets)
    }

    @Test
    fun `a test source selects its own library`() {
        assertEquals(listOf("Regex"), select(tree(), "src/tests/NihilRegex/regex.cpp").map { it.library })
    }

    @Test
    fun `a shared test file selects every test`() {
        val root = tree()
        val touched = TestSelection.librariesTouched(root, listOf(File(root, "src/tests/LoggerStartup.cpp")))
        assertTrue(touched.allTests)
        assertEquals(listOf("Common", "CommonExtras", "RDG", "Regex"), select(root, "src/tests/LoggerStartup.cpp").map { it.library })
    }

    @Test
    fun `a deleted file still maps to its library`() {
        assertEquals(listOf("Common"), select(tree(), "src/foundation/Common/Private/Gone.cpp").map { it.library })
    }

    @Test
    fun `toml overrides the convention`() {
        val root = tree()
        val overrides = mapOf("RDG" to listOf("NihilTestRDG_vulkan"), "Common" to emptyList())
        assertEquals(listOf("NihilTestRDG_vulkan"), select(root, "src/render/RDG/Private/Graph.cpp", overrides = overrides).single().targets)
        assertTrue(select(root, "src/foundation/Common/a.cpp", overrides = overrides).isEmpty())
    }

    @Test
    fun `inputs cover the library, its tests and the shared test files`() {
        val root = tree()
        val inputs = select(root, "src/tests/NihilCommon/Vector.cpp").single().inputs.map { it.relativeTo(root.canonicalFile).invariantSeparatorsPath }
        assertEquals(listOf("src/foundation/Common", "src/tests/NihilCommon", "src/tests/LoggerStartup.cpp"), inputs)
    }

    @Test
    fun `a target two libraries share runs once, on the union of their inputs`() {
        val rhi = File("src/render/RHI")
        val vulkan = File("src/render/RHI/Backends/Vulkan")
        val shared = File("src/tests/LoggerStartup.cpp")
        val selection = listOf(
            LibraryTests("RHI", listOf("NihilTestRHI_d3d12", "NihilTestRHI_vulkan"), listOf(rhi, File("src/tests/NihilRHI"), shared)),
            LibraryTests("RHI.Vulkan", listOf("NihilTestRHI_vulkan"), listOf(vulkan, shared)),
        )
        val union = listOf(rhi, vulkan, File("src/tests/NihilRHI"), shared).sortedBy { it.path }

        val inputs = TestSelection.inputsByTarget(selection)
        assertEquals(listOf("NihilTestRHI_d3d12", "NihilTestRHI_vulkan"), inputs.keys.toList())
        assertEquals(selection[0].inputs.sortedBy { it.path }, inputs.getValue("NihilTestRHI_d3d12"))
        assertEquals(union, inputs.getValue("NihilTestRHI_vulkan"))
        // Stable whichever library comes first, so the cache key doesn't depend on selection order
        assertEquals(union, TestSelection.inputsByTarget(selection.reversed()).getValue("NihilTestRHI_vulkan"))
    }

    @Test
    fun `library of a target`() {
        assertEquals("RDG", TestSelection.libraryOf("NihilTestRDG_vulkan", emptyMap()))
        assertEquals("Common", TestSelection.libraryOf("NihilTestCommon", emptyMap()))
        assertEquals("Custom", TestSelection.libraryOf("OddName", mapOf("Custom" to listOf("OddName"))))
        assertEquals(null, TestSelection.libraryOf("Other", emptyMap()))
    }

    @Test
    fun `NihilTestCommon doesn't claim NihilTestCommonExtras`() {
        assertFalse("NihilTestCommonExtras" in TestSelection.targetsFor("Common", targets, emptyMap()))
    }
}
