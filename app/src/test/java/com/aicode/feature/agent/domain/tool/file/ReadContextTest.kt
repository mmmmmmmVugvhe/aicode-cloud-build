package com.aicode.feature.agent.domain.tool.file

import com.aicode.feature.agent.domain.tool.FileVersionRegistry
import com.aicode.feature.agent.domain.tool.ToolArgumentValidator
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.explorer.RelatedCode
import com.aicode.feature.agent.domain.tool.explorer.RelatedHit
import com.aicode.feature.agent.domain.tool.explorer.RsliveClient
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.testutil.TestFileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReadContextTest {
    @get:Rule val temp = TemporaryFolder()
    private val versions = FileVersionRegistry()
    private val files = TestFileAccessProvider()
    private val scans = mutableListOf<String>()
    private val access = object : FileAccessProvider by files {
        override fun scanText(
            path: String, prefixBytes: Int, accept: (ByteArray) -> Boolean, onLine: (String) -> Unit
        ): String? = files.scanText(path, prefixBytes, { head ->
            accept(head).also { if (it) scans += path }
        }, onLine)
        override fun fingerprint(path: String): String = error("Unexpected second read of $path")
    }
    private val tool = ReadFileTool(access, versions)
    private fun file(content: String) = temp.newFile().apply { writeText(content) }.path
    private fun range(path: String, start: Int, end: Int) = buildJsonObject {
        put("path", path); put("start_line", start); put("end_line", end)
    }
    private fun ToolResult.data(): JsonObject {
        assertTrue(toString(), this is ToolResult.Success)
        return (this as ToolResult.Success).data.jsonObject
    }
    private fun JsonObject.rows() = getValue("files").jsonArray.map { it.jsonObject }
    private fun JsonObject.number(field: String) = getValue(field).jsonPrimitive.int
    private fun JsonObject.content() = getValue("content").jsonPrimitive.content

    @Test
    fun tenDisjointSlicesUseOneScanAndMatchTenSingleReads() = runTest {
        val path = file((1..1000).joinToString("\r\n") { "第${it}行" })
        val ranges = (0..9).map { range(path, it * 100 + 1, it * 100 + 3) }
        val reference = ranges.map { tool.execute(it).data() }
        assertEquals(10, scans.size)
        scans.clear()
        val args = mapOf("ranges" to JsonArray(ranges.reversed()))
        assertTrue(ToolArgumentValidator.validate(tool.toJsonSchema(), args).isEmpty())
        val data = tool.read(args, "s").data()
        assertEquals(reference, data.rows())
        assertEquals(10, data.number("succeeded"))
        assertEquals(listOf(path), scans)
        assertEquals(files.fingerprint(path), versions.get("s", path))
        assertNull(versions.get("another", path))
        File(path).appendText("!")
        assertNotEquals(files.fingerprint(path), versions.get("s", path))
    }

    @Test
    fun pathsShareLineNumbersAndIsolateFailures() = runTest {
        val paths = (1..10).map { file("first$it\nnot wanted") }
        val data = tool.execute(mapOf("paths" to JsonArray(paths.map { JsonPrimitive(it) }),
            "start_line" to JsonPrimitive(1), "end_line" to JsonPrimitive(1))).data()
        assertEquals((1..10).map { "first$it" }, data.rows().map { it.content() })
        assertEquals(10, data.rows().sumOf { it.number("read_lines") })
        val mixed = tool.read(mapOf("paths" to JsonArray(listOf(JsonPrimitive(paths.first()), JsonPrimitive(temp.root.path)))), "s").data()
        assertEquals(1, mixed.number("succeeded"))
        assertEquals(JsonPrimitive("IS_DIRECTORY"), mixed.rows()[1]["code"])
        assertNull(versions.get("s", temp.root.path))
    }

    @Test
    fun mergesOverlapAndPreservesLaterWindowsBeyondCap() = runTest {
        val path = file((1..4100).joinToString("\n"))
        val data = tool.execute(mapOf("ranges" to JsonArray(listOf(range(path, 2500, 4100), range(path, 1, 2700),
            range(path, 2501, 2503), range(path, 2500, 2510))))).data()
        assertEquals(4, data.number("before_merge"))
        assertEquals(2, data.rows().size)
        val (first, last) = data.rows()
        assertEquals(2000, first.number("end_line"))
        assertEquals(2001, first.number("next_line"))
        assertEquals(2499, first.number("through_line"))
        assertEquals((2500..4100).joinToString("\n"), last.content())
        assertEquals(4100, last.number("total_lines"))
        assertEquals(listOf(path), scans)
    }

    @Test
    fun separateFilesAndMergedShortRangesRespectTheirOwnBounds() = runTest {
        val a = file("a\n\nc\nd\ne")
        val b = file("X\nY\nZ")
        val args = mapOf("ranges" to JsonArray(listOf(range(a, 2, 3), range(b, 3, 3), range(a, 3, 4))))
        val rows = tool.execute(args).data().rows()
        assertEquals(listOf("\nc\nd", "Z"), rows.map { it.content() })
        assertEquals(listOf(a, b), scans)
    }

    @Test
    fun escapedContentSharesRealJsonBudgetAndResumesWithoutGaps() = runTest {
        val text = (1..150).joinToString("\n") { "$it:\t\"\\中文".repeat(5) }
        val path = file(text)
        val args = mapOf("ranges" to JsonArray(listOf(range(path, 1, 50), range(path, 101, 150))))
        val data = tool.read(args, "s", budget = 2000).data()
        assertTrue(data.toString().length <= 2000)
        for (row in data.rows()) {
            assertTrue(row.number("read_lines") > 0)
            assertEquals(row.number("end_line") + 1, row.number("next_line"))
            val rest = tool.execute(range(path, row.number("next_line"), row.number("through_line"))).data()
            assertEquals(text.lines().subList(row.number("start_line") - 1, row.number("through_line")).joinToString("\n"),
                row.content() + "\n" + rest.content())
        }
        assertEquals("READ_BUDGET", (tool.read(args, "s", budget = 0) as ToolResult.Error).code)
    }

    @Test
    fun overlongLineCannotBecomeAnEditBaselineAndLaterRangesStillWork() = runTest {
        val path = file("a".repeat(70_000) + "\nend")
        val data = tool.read(range(path, 1, 1), "s").data()
        assertEquals(0, data.number("read_lines"))
        assertEquals(1, data.number("next_line"))
        assertTrue(data.getValue("note").jsonPrimitive.content.contains("过长"))
        assertNull(versions.get("s", path))
        assertEquals("end", tool.execute(range(path, 2, 2)).data().content())
        val batch = tool.execute(mapOf("ranges" to JsonArray(listOf(range(path, 1, 1), range(path, 2, 2))))).data()
        assertEquals(1, batch.number("succeeded"))
        assertEquals("end", batch.rows().last().content())
    }

    @Test
    fun overlappingRequestRestartsAfterAnUnreturnableLine() = runTest {
        val path = file("x".repeat(50_000) + "\nsecond\nthird")
        val args = mapOf("ranges" to JsonArray(listOf(range(path, 1, 2), range(path, 2, 3))))
        val batch = tool.execute(args).data()
        assertEquals(1, batch.number("succeeded"))
        val (blocked, next) = batch.rows()
        assertEquals(1, blocked.number("through_line"))
        assertEquals(2, next.number("start_line"))
        assertEquals("second\nthird", next.content())
        assertEquals(listOf(path), scans)
    }

    @Test
    fun eofIsNotAnEmptyFileAndFailedBatchesAreErrors() = runTest {
        val path = file("one\ntwo")
        val empty = file("")
        val past = range(path, 3, 8)
        assertEquals("LINE_OUT_OF_RANGE", (tool.read(past, "s") as ToolResult.Error).code)
        assertNull(versions.get("s", path))
        val failed = mapOf("ranges" to JsonArray(listOf(past, range(temp.root.path, 1, 2))))
        assertEquals("READ_FAILED", (tool.execute(failed) as ToolResult.Error).code)
        val mixed = tool.read(mapOf("ranges" to JsonArray(listOf(past, range(empty, 1, 1)))), "s").data()
        assertEquals(1, mixed.number("succeeded"))
        assertEquals(JsonPrimitive("LINE_OUT_OF_RANGE"), mixed.rows().first()["code"])
        assertEquals(0, mixed.rows().last().number("read_lines"))
        assertEquals(files.fingerprint(empty), versions.get("s", empty))
    }

    @Test
    fun sameBackendAliasesScanOnceAndRegisterTheDisplayKey() = runTest {
        val path = file("one\ntwo\nthree")
        val alias = "~/workspace/A.kt"
        val reader = ReadFileTool(object : FileAccessProvider by access {
            override fun toDisplayPath(path: String) = alias
        }, versions)
        val args = mapOf("ranges" to JsonArray(listOf(range(path, 1, 1), range(alias, 3, 3))))
        val data = reader.read(args, "s").data()
        assertEquals(listOf("one", "three"), data.rows().map { it.content() })
        assertEquals(listOf(path), scans)
        assertEquals(files.fingerprint(path), versions.get("s", alias))
    }

    @Test
    fun noSymbolHitsAreNotReadFailures() = runTest {
        val related = mockk<RelatedCode>()
        coEvery { related.find("missing", ".") } returns emptyList()
        val data = ReadFileTool(access, versions, related).read(
            mapOf("symbol" to JsonPrimitive("missing")), "s", searchAllowed = true
        ).data()
        assertEquals(0, data.number("requested"))
        assertTrue(data.rows().isEmpty())
        assertTrue("notes" in data)
    }

    @Test
    fun binaryPrefixNeverTriggersTextScan() = runTest {
        val path = temp.newFile().apply { writeBytes(byteArrayOf(0x50, 0x4b, 3, 4) + ByteArray(9000)) }.path
        val data = tool.read(range(path, 1, 5), "s").data()
        assertEquals(JsonPrimitive(true), data["binary"])
        assertEquals("", data.content())
        assertTrue(scans.isEmpty())
        assertNull(versions.get("s", path))
    }

    @Test
    fun rejectsMalformedAndOversizeRequestsBeforeFileAccess() = runTest {
        val invalid = listOf<Map<String, JsonElement>>(
            mapOf("ranges" to JsonArray(List(11) { range("a", 1, 1) })),
            mapOf("ranges" to JsonArray(listOf(JsonPrimitive("a")))),
            mapOf("ranges" to JsonArray(listOf(range("a", 3, 2)))),
            mapOf("ranges" to JsonArray(listOf(range("a", 0, 1)))),
            mapOf("path" to JsonPrimitive("a"), "scope" to JsonPrimitive(".")),
            mapOf("paths" to JsonArray(emptyList())),
            mapOf("paths" to JsonArray(listOf(JsonPrimitive("a"))), "path" to JsonPrimitive("b")),
            mapOf("path" to JsonPrimitive("a"), "ranges" to JsonArray(listOf(range("a", 1, 1))))
        )
        for (args in invalid) assertEquals("INVALID_ARGS", (tool.execute(args) as ToolResult.Error).code)
        assertTrue(scans.isEmpty())
    }

    @Test
    fun symbolRespectsAuthorizationAndReturnsOneLevelOfDependencies() = runTest {
        val main = file("fun login() = loadUser()")
        val caller = file("login()")
        val dep = file("fun loadUser() = fetchMore()")
        val related = mockk<RelatedCode>()
        val reader = ReadFileTool(access, versions, related)
        val args = mapOf("symbol" to JsonPrimitive("login"), "scope" to JsonPrimitive("src"))
        assertEquals("SEARCH_NOT_ALLOWED", (reader.execute(args) as ToolResult.Error).code)
        coVerify(exactly = 0) { related.find(any(), any()) }
        coEvery { related.find("login", "src") } returns listOf(RelatedHit(main, 1, "definition"), RelatedHit(caller, 1, "call"))
        coEvery { related.definitions("loadUser", "src") } returns listOf(RelatedHit(dep, 1, "definition"))
        val data = reader.read(args, "s", searchAllowed = true).data()
        assertEquals(listOf(main, caller, dep), scans)
        assertEquals(listOf("fun login() = loadUser()", "login()", "fun loadUser() = fetchMore()"), data.rows().map { it.content() })
        coVerify(exactly = 1) { related.definitions(any(), any()) }
    }

    @Test
    fun unavailableSearchIsExplicitAndDoesNotDiscardManualPaths() = runTest {
        val related = mockk<RelatedCode>()
        coEvery { related.find("login", ".") } throws RsliveClient.Failure("offline", "RSLIVE_UNAVAILABLE")
        val reader = ReadFileTool(access, versions, related)
        val args = mapOf("symbol" to JsonPrimitive("login"))
        assertEquals("RSLIVE_UNAVAILABLE", (reader.read(args, "s", searchAllowed = true) as ToolResult.Error).code)
        val partial = reader.read(args + ("path" to JsonPrimitive(file("manual"))), "s", searchAllowed = true).data()
        assertEquals("manual", partial.rows().single().content())
        assertTrue(partial.getValue("notes").toString().contains("offline"))
    }
}
