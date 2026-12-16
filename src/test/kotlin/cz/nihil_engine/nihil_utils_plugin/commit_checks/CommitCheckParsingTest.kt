package cz.nihil_engine.nihil_utils_plugin.commit_checks

import cz.nihil_engine.nihil_utils_plugin.commit_schema.CommitMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CommitCheckParsingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `ninja target aliases map tests to executables`() {
        val targets = NinjaTestTargets.parse(
            """
            build NihilTestCommon: phony F$:\CLionProjects\NihilEngine\build_exe\test_release\NihilTestCommon_Release.exe
            build NihilTestCommon_Release.exe: phony F$:\CLionProjects\NihilEngine\build_exe\test_release\NihilTestCommon_Release.exe
            build NihilTestRDG_vulkan: phony C$:\My$ Dir\NihilTestRDG_vulkan_Release.exe
            build NihilTestApps: phony F$:\x\NihilTestApps.exe
            build NihilCommon: phony F$:\x\NihilCommon.dll
            build NihilTestAll: phony NihilTestCommon NihilTestRDG_vulkan
            """.trimIndent().lineSequence()
        )
        assertEquals(listOf("NihilTestCommon", "NihilTestRDG_vulkan"), targets.keys.toList())
        assertEquals(File("""F:\CLionProjects\NihilEngine\build_exe\test_release\NihilTestCommon_Release.exe"""), targets["NihilTestCommon"])
        assertEquals(File("""C:\My Dir\NihilTestRDG_vulkan_Release.exe"""), targets["NihilTestRDG_vulkan"])
    }

    @Test
    fun `ninja outputs inside the build tree are relative to it`() {
        val buildDir = File("""C:\demo\build\test-release""")
        val targets = NinjaTestTargets.parse(
            """
            build NihilTestCore: phony src/tests/NihilCore/NihilTestCore.exe
            build NihilTestCore.exe: phony src/tests/NihilCore/NihilTestCore.exe
            """.trimIndent().lineSequence(),
            buildDir,
        )
        assertEquals(mapOf("NihilTestCore" to File(buildDir, "src/tests/NihilCore/NihilTestCore.exe")), targets)
    }

    @Test
    fun `catch2 summaries`() {
        assertEquals(Catch2Summary(38, 0), Catch2Summary.parse("...\nAll tests passed (171 assertions in 38 test cases)\n"))
        assertEquals(Catch2Summary(14, 2), Catch2Summary.parse("Failed 2 test cases, passed 12 test cases, failed 3 assertions."))
        assertEquals(Catch2Summary(12, 1), Catch2Summary.parse("test cases:  12 |  11 passed | 1 failed\nassertions: 40 | 39 passed | 1 failed"))
        assertEquals(Catch2Summary(12, 0), Catch2Summary.parse("test cases:  12 |  11 passed | 1 skipped\nassertions: 40 | 38 passed | 2 failed"))
        assertNull(Catch2Summary.parse("Access violation"))
    }

    @Test
    fun `trailers start a paragraph`() {
        assertEquals("Fix vector\n\nTests-Passed: NihilCommon", CommitTrailers.apply("Fix vector\n", setOf("Tests-Passed"), listOf("Tests-Passed: NihilCommon")))
    }

    @Test
    fun `trailers join an existing trailer paragraph`() {
        val message = "Fix vector\n\nLonger body.\n\nCo-Authored-By: Someone <a@b.c>"
        assertEquals(
            "$message\nTests-Passed: NihilCommon",
            CommitTrailers.apply(message, setOf("Tests-Passed"), listOf("Tests-Passed: NihilCommon")),
        )
    }

    @Test
    fun `a subject line with a colon isn't a trailer paragraph`() {
        assertEquals(
            "Common: fix vector\n\nTests-Passed: NihilCommon",
            CommitTrailers.apply("Common: fix vector", setOf("Tests-Passed"), listOf("Tests-Passed: NihilCommon")),
        )
    }

    @Test
    fun `rerunning replaces the previous trailers`() {
        val keys = setOf("Tests-Passed", "Tests-Failed")
        val first = CommitTrailers.apply("Fix vector", keys, listOf("Tests-Failed: NihilCommon (build failed)"))
        assertEquals("Fix vector\n\nTests-Passed: NihilCommon", CommitTrailers.apply(first, keys, listOf("Tests-Passed: NihilCommon")))
        assertEquals("Fix vector", CommitTrailers.apply(first, keys, emptyList()))
    }

    @Test
    fun `assert ID trailers`() {
        assertEquals(listOf("Assert-IDs-Unique: checked=3"), DuplicateAssertIdCheckinHandler.trailers(3, emptyList()))
        assertEquals(listOf("Assert-IDs-Duplicate: ids=0x2,0xAB"), DuplicateAssertIdCheckinHandler.trailers(3, listOf(0xABL, 0x2L)))
        assertEquals(
            listOf("Assert-IDs-Duplicate: ids=0x1,0x2,0x3,0x4,0x5 more=2"),
            DuplicateAssertIdCheckinHandler.trailers(9, (1L..7L).toList()),
        )

        // Each check owns its keys: rerunning one leaves the other's trailers alone
        val keys = setOf(DuplicateAssertIdCheckinHandler.UNIQUE, DuplicateAssertIdCheckinHandler.DUPLICATE)
        val withTests = CommitTrailers.apply("Fix vector", setOf("Tests-Passed"), listOf("Tests-Passed: NihilCommon"))
        val duplicate = CommitTrailers.apply(withTests, keys, listOf("Assert-IDs-Duplicate: ids=0x2"))
        assertEquals(
            "Fix vector\n\nTests-Passed: NihilCommon\nAssert-IDs-Unique: checked=3",
            CommitTrailers.apply(duplicate, keys, DuplicateAssertIdCheckinHandler.trailers(3, emptyList())),
        )
    }

    @Test
    fun `the test check owns only the unit lines that carry result`() {
        val owner = CommitTrailers.Owner { key, value -> key == "Tested" && CommitMessage.isTestCheckLine(value) }
        val message = """
            fix(rdg): release transient buffers

            Tested: manual@vulkan bunny scene
            Tested: unit ran NihilTestRDG_vulkan by hand
            Commit-Schema: 1
            Tested: unit@vulkan target=NihilTestRDG_vulkan result=failed cases=92 cached=0 profile=test-release
            Checks-Tree: tree=9c1e4b7a
        """.trimIndent()
        assertEquals(
            """
            fix(rdg): release transient buffers

            Tested: manual@vulkan bunny scene
            Tested: unit ran NihilTestRDG_vulkan by hand
            Commit-Schema: 1
            Tested: unit@vulkan target=NihilTestRDG_vulkan result=passed cases=92 cached=92 profile=test-release
            """.trimIndent(),
            CommitTrailers.apply(message, owner, listOf("Tested: unit@vulkan target=NihilTestRDG_vulkan result=passed cases=92 cached=92 profile=test-release")),
        )
    }

    @Test
    fun `Commit-Schema goes before the check lines`() {
        // Missing: added before the first check line, after a person's trailers
        assertEquals(
            "fix(rdg): x\n\nTested: build-only\nCommit-Schema: 1\nAssert-IDs-Unique: checked=3",
            CommitTrailers.withSchemaLine("fix(rdg): x\n\nTested: build-only\nAssert-IDs-Unique: checked=3", 1),
        )
        // After a check line: moved
        assertEquals(
            "fix(rdg): x\n\nTested: build-only\nCommit-Schema: 1\nAssert-IDs-Unique: checked=3\nCo-Authored-By: A <a@b.c>",
            CommitTrailers.withSchemaLine("fix(rdg): x\n\nTested: build-only\nAssert-IDs-Unique: checked=3\nCommit-Schema: 1\nCo-Authored-By: A <a@b.c>", 1),
        )
        // No check lines: appended to the trailers, or as a new trailer paragraph
        assertEquals("fix(rdg): x\n\nTested: build-only\nCommit-Schema: 1", CommitTrailers.withSchemaLine("fix(rdg): x\n\nTested: build-only", 1))
        assertEquals("fix(rdg): x\n\nCommit-Schema: 1", CommitTrailers.withSchemaLine("fix(rdg): x", 1))
        // Already in place: unchanged
        val ok = "fix(rdg): x\n\nCommit-Schema: 1\nAssert-IDs-Unique: checked=3"
        assertEquals(ok, CommitTrailers.withSchemaLine(ok, 1))
    }

    @Test
    fun `check lines go before a closing YouTrack line`() {
        // YouTrack posts every line after its command as an issue comment, so the YouTrack line stays last
        assertEquals(
            "fix(rdg): x\n\nTested: build-only\nCommit-Schema: 1\nAssert-IDs-Unique: checked=3\nYouTrack: #NE-1 Verified",
            CommitTrailers.apply("fix(rdg): x\n\nTested: build-only\nCommit-Schema: 1\nYouTrack: #NE-1 Verified", setOf("Assert-IDs-Unique"), listOf("Assert-IDs-Unique: checked=3")),
        )
        assertEquals(
            "fix(rdg): x\n\nTested: build-only\nCommit-Schema: 1\nYouTrack: #NE-1 Verified",
            CommitTrailers.withSchemaLine("fix(rdg): x\n\nTested: build-only\nYouTrack: #NE-1 Verified", 1),
        )
    }

    @Test
    fun `unit lines`() {
        val passed = NihilTestsCheckinHandler.UnitResult("NihilTestRDG_vulkan", "passed", 92, 0, "test-release")
        assertEquals(
            "Tested: unit@vulkan target=NihilTestRDG_vulkan result=passed cases=92 cached=0 profile=test-release",
            NihilTestsCheckinHandler.unitLine(passed, "vulkan"),
        )
        assertEquals(
            "Tested: unit target=NihilTestCommon result=build-failed profile=test-release worktree=dirty",
            NihilTestsCheckinHandler.unitLine(NihilTestsCheckinHandler.UnitResult("NihilTestCommon", "build-failed", profile = "test-release", dirty = true), null),
        )
        assertEquals("Tested: unit library=RDG result=skipped", NihilTestsCheckinHandler.unitLine(NihilTestsCheckinHandler.UnitResult(null, "skipped", library = "RDG"), null))

        val suffixes = mapOf("vulkan" to "_vulkan", "d3d12" to "_d3d12")
        assertEquals("vulkan", NihilTestsCheckinHandler.backendOf("NihilTestRDG_vulkan", suffixes))
        assertNull(NihilTestsCheckinHandler.backendOf("NihilTestCommon", suffixes))
        assertEquals("d3d12", NihilTestsCheckinHandler.backendOf("NihilTestRDG_d3d12", null))
        assertNull(NihilTestsCheckinHandler.backendOf("NihilTestCommon", null))
    }

    @Test
    fun `input hash follows content`() {
        val dir = tmp.newFolder("lib")
        val file = File(dir, "a.cpp").apply { writeText("int a;") }
        val before = InputHash.of(listOf(dir), "Test (release)|NihilTestCommon")
        assertEquals(before, InputHash.of(listOf(dir), "Test (release)|NihilTestCommon"))
        assertNotEquals(before, InputHash.of(listOf(dir), "Test (debug)|NihilTestCommon"))
        file.writeText("int b;")
        assertNotEquals(before, InputHash.of(listOf(dir), "Test (release)|NihilTestCommon"))
    }
}
