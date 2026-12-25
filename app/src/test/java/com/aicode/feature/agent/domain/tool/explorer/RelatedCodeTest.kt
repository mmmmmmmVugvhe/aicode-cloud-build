package com.aicode.feature.agent.domain.tool.explorer

import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.PathHomeResolver
import com.aicode.testutil.TestFileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class RelatedCodeTest {
    @get:Rule val temp = TemporaryFolder()
    private val client = mockk<RsliveClient>()
    private val workspace = mockk<WorkspaceRepository>()
    private val home = mockk<PathHomeResolver>()
    private lateinit var related: RelatedCode
    private lateinit var project: String

    @Before
    fun setUp() {
        project = temp.newFolder("project").absolutePath
        every { workspace.currentPath() } returns project
        every { home.home() } returns "/home/alice"
        val files = TestFileAccessProvider()
        val access = object : FileAccessProvider by files {
            private fun local(path: String) = path.replaceFirst("~/workspace", project)
            override fun resolvePath(path: String, followFinalLink: Boolean) = files.resolvePath(local(path), followFinalLink)
            override fun exists(path: String) = files.exists(local(path))
        }
        related = RelatedCode(client, workspace, home, access)
        replies()
    }

    private fun row(path: String, line: Int, text: String, context: Boolean = false) = buildJsonObject {
        put("path", path)
        put("line", line)
        put("text", text)
        if (context) put("context", true)
    }

    private fun replies(definitions: List<JsonObject> = emptyList(), matches: List<JsonObject> = emptyList()) {
        coEvery { client.query(any(), project) } coAnswers {
            val rows = if (firstArg<List<String>>().first() == "def") definitions else matches
            RsliveClient.Reply(rows, "")
        }
    }

    @Test
    fun ranksExactSymbolsAndDeduplicatesLocationsAcrossQueries() = runTest {
        val definition = row("src/Store.kt", 8, "fun store()")
        val call = row("src/Use.kt", 2, "obj.store ()")
        replies(listOf(definition), listOf(
            row("src/Doc.kt", 3, "::store"), row("src/Use.kt", 1, "::store"),
            row("tests/Example.kt", 1, "store()"), definition, call, call,
            row("src/Other.kt", 4, "restore() storeMore() store_2() 预store()"),
            row("src/Context.kt", 5, "store()", context = true)
        ))

        assertEquals(listOf(
            RelatedHit("~/workspace/src/Store.kt", 8, "definition"),
            RelatedHit("~/workspace/src/Use.kt", 2, "call"),
            RelatedHit("~/workspace/tests/Example.kt", 1, "test"),
            RelatedHit("~/workspace/src/Doc.kt", 3, "reference"),
            RelatedHit("~/workspace/src/Use.kt", 1, "reference")
        ), related.find("store", "~/workspace"))
    }

    @Test
    fun definitionsOnlyQueriesDefWithTwoHitLimit() = runTest {
        replies(definitions = listOf(
            row("A.kt", 1, "fun go()"), row("A.kt", 2, "fun go(x: Int)"), row("B.kt", 3, "fun go()")
        ))
        assertEquals(listOf(
            RelatedHit("~/workspace/A.kt", 1, "definition"),
            RelatedHit("~/workspace/B.kt", 3, "definition")
        ), related.definitions("go", "~/workspace"))
        coVerify(exactly = 1) { client.query(listOf("def", "go", ".", "-s", "--json", "-n", "2"), project) }
        coVerify(exactly = 0) { client.query(match { it.first() != "def" }, any()) }
    }

    @Test
    fun classifiesKotlinDeclarationsAndElvisCallsFromExistingRows() = runTest {
        val injected = row("tool/file/FileTools.kt", 44, "class ReadFileTool @Inject constructor(")
        val use = row("workflow/StatefulAgentWorkflow.kt", 1519, "if (tool is ReadFileTool) {")
        replies(matches = listOf(use, injected))
        assertEquals(listOf("definition", "reference"), related.find("ReadFileTool", ".").map { it.kind })
        val call = row("provider/OpenAIAdapter.kt", 1014, "    ?: modelToolResultText(message.toolName, message.result)")
        val function = row("tool/ModelProjection.kt", 33, "fun modelToolResultText(toolName: String, transportJson: String): String? {")
        replies(definitions = listOf(call, function), matches = listOf(call, function))
        assertEquals(listOf("definition", "call"), related.find("modelToolResultText", ".").map { it.kind })
        assertEquals(listOf(33), related.definitions("modelToolResultText", ".").map { it.line })
        coVerify(exactly = 5) { client.query(any(), project) }
    }

    @Test
    fun nestedTestCallReportedAsFuncDoesNotDisplaceTheRealDefinition() = runTest {
        val test = row("ReadFlow1411_164848Test.kt", 4, "    check(probe1411Compute(1).isNotEmpty())")
        val function = row("ReadFlow1411_164848.kt", 3, "internal fun probe1411Compute(value: Int): String = probe1411Format(value)")
        val entry = row("Entry.kt", 2, "fun main() = println(probe1411Compute(2))")
        val defRows = listOf(test, function).map { JsonObject(it + ("kind" to JsonPrimitive("func"))) }
        replies(definitions = defRows, matches = listOf(entry, test, function))

        val definition = RelatedHit("~/workspace/ReadFlow1411_164848.kt", 3, "definition")
        assertEquals(listOf(
            definition,
            RelatedHit("~/workspace/Entry.kt", 2, "call"),
            RelatedHit("~/workspace/ReadFlow1411_164848Test.kt", 4, "test")
        ), related.find("probe1411Compute", "."))
        assertEquals(listOf(definition), related.definitions("probe1411Compute", "."))
        coVerify(exactly = 3) { client.query(any(), project) }
    }

    @Test
    fun checksKotlinDeclarationNamesButKeepsGenericExtensionsAndNonKotlinDefinitions() = runTest {
        val nested = row("Build.kts", 1, "publish(resolve(1))")
        val caller = row("Main.kt", 2, "fun run() = resolve(2)")
        val extension = row("HelpersTest.kt", 3, "private fun <T : Any> List<T>?.resolve() = firstOrNull()")
        replies(definitions = listOf(nested, caller), matches = listOf(extension))
        assertEquals(listOf("definition", "call", "call"), related.find("resolve", ".").map { it.kind })
        assertTrue(related.definitions("resolve", ".").isEmpty())

        replies(definitions = listOf(
            row("Helpers.kt", 4, "internal fun <T> resolve(value: T) = value"),
            row("Legacy.java", 5, "public String resolve(int value) {")
        ))
        assertEquals(listOf(
            RelatedHit("~/workspace/Helpers.kt", 4, "definition"),
            RelatedHit("~/workspace/Legacy.java", 5, "definition")
        ), related.definitions("resolve", "."))
    }

    @Test
    fun sameFileCallerOutranksReferencesInOtherFiles() = runTest {
        replies(definitions = listOf(row("a.kt", 1, "fun go()")),
            matches = listOf(row("a.kt", 500, "go()")) + (1..12).map { row("b$it.kt", 2, "::go") })
        val hits = related.find("go", ".")
        assertEquals(10, hits.size)
        assertEquals(listOf("definition", "call"), hits.take(2).map { it.kind })
        assertEquals(500, hits[1].line)
    }

    @Test
    fun favorsDifferentFilesAndReservesRoomForTests() = runTest {
        val calls = (1..15).map { row("a.kt", it, "go()") } + (1..12).map { row("b$it.kt", 1, "go()") }
        replies(matches = calls + row("RunnerTest.kt", 12, "go()"))
        val hits = related.find("go", ".")
        assertEquals(10, hits.size)
        assertEquals(10, hits.distinctBy { it.path }.size)
        assertTrue(hits.any { it.kind == "test" })
    }

    @Test
    fun normalizesScopeAndRejectsUnrelatedRows() = runTest {
        temp.newFolder("project", "代码 src")
        replies(matches = listOf(
            row("代码 src/Example.kt", 1, "计算()"), row("代码 src2/Other.kt", 10, "计算()"),
            row("Root.kt", 11, "计算()"), row("代码 src/..\\escaped", 12, "计算()")
        ))
        val scopes = listOf("代码 src", "./代码 src/", "~/workspace/代码 src", "/home/alice/workspace/代码 src", "$project/代码 src")
        for (scope in scopes) {
            assertEquals(listOf(RelatedHit("~/workspace/代码 src/Example.kt", 1, "call")), related.find("计算", scope))
        }
        for (op in listOf("def", "find")) {
            coVerify(exactly = scopes.size) {
                client.query(match {
                    it.dropLast(1) == listOf(op, "计算", "代码 src", "-s", "--json", "-n") && it.last().toInt() in 1..60
                }, project)
            }
        }
    }

    @Test
    fun invalidInputsNeverReachClient() = runTest {
        for (symbol in listOf("", "2items", "a.b", "a b", "--regex", "../out", "a()", "a|b", "x\n", "x".repeat(129))) {
            assertTrue(runCatching { related.find(symbol, ".") }.exceptionOrNull() is IllegalArgumentException)
        }
        val badScopes = listOf("", "/", "/etc", "~/workspace2", "~/workspace/../etc", "src/..", "-s", "./--json", "a --or b", "a|b", "x\n", "missing")
        for (scope in badScopes) {
            assertTrue(runCatching { related.find("go", scope) }.exceptionOrNull() is IllegalArgumentException)
        }
        coVerify(exactly = 0) { client.query(any(), any()) }
    }

    @Test
    fun blocksSymlinksInScopeAndResultsEvenWithinWorkspaceButOutsideScope() = runTest {
        val source = temp.newFolder("project", "src").toPath()
        val outside = temp.newFile("outside.kt").toPath()
        val other = temp.newFile("project/other.kt").toPath()
        Files.createSymbolicLink(source.resolve("linked.kt"), outside)
        Files.createSymbolicLink(source.resolve("alias.kt"), other)
        Files.createSymbolicLink(source.resolve("dir"), outside.parent)
        assertTrue(runCatching { related.find("go", "src/dir") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { related.definitions("go", "src/linked.kt") }.exceptionOrNull() is IllegalArgumentException)
        coVerify(exactly = 0) { client.query(any(), any()) }
        replies(matches = listOf("linked.kt", "alias.kt", "dir/outside.kt", "Real.kt").map { row("src/$it", 1, "go()") })
        assertEquals(listOf(RelatedHit("~/workspace/src/Real.kt", 1, "call")), related.find("go", "src"))
    }

    @Test
    fun aChangedWorkspaceStopsTheSecondQuery() = runTest {
        every { workspace.currentPath() } returnsMany listOf(project, "/different")
        val error = runCatching { related.find("go", "~/workspace") }.exceptionOrNull() as RsliveClient.Failure
        assertEquals("RSLIVE_INTERRUPTED", error.code)
        coVerify(exactly = 1) { client.query(any(), project) }
    }

    @Test
    fun reportsMalformedResultsAndPropagatesServiceFailureAndCancellation() = runTest {
        for (invalid in listOf(row("../escape.kt", 5, "go()"), row("src/File.kt", 0, "go()"))) {
            replies(matches = listOf(invalid))
            val error = runCatching { related.find("go", ".") }.exceptionOrNull() as RsliveClient.Failure
            assertEquals("RSLIVE_PROTOCOL_ERROR", error.code)
        }
        val offline = RsliveClient.Failure("offline", "RSLIVE_ERROR")
        coEvery { client.query(any(), project) } throws offline
        assertSame(offline, runCatching { related.find("go", ".") }.exceptionOrNull())

        val cancellation = CancellationException("cancel")
        coEvery { client.query(any(), project) } throws cancellation
        val thrown = runCatching { related.find("go", ".") }.exceptionOrNull() as CancellationException
        assertTrue(thrown === cancellation || thrown.cause === cancellation)
    }
}
