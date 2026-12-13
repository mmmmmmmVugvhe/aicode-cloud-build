package com.aicode.feature.agent.domain.mention

import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.RslivePreparingException
import com.aicode.feature.agent.domain.tool.explorer.RsliveClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** @ 文件引用的清单拉取与模糊匹配。 */
class FileMentionRepositoryTest {

    private val engine = mockk<CommandEngine>(relaxed = true)
    private val repository = FileMentionRepository(RsliveClient(engine))

    init {
        every { engine.isContainerInstalled() } returns true
    }

    private val files = listOf(
        "chat.md",
        "docs/chat.md",
        "ChatInputBar.kt",
        "a/b/c.txt"
    )

    @Test
    fun match_emptyQuery_returnsLeadingItemsWithinLimit() {
        assertEquals(files.take(2), repository.match(files, "", limit = 2))
        assertEquals(files, repository.match(files, ""))
    }

    @Test
    fun match_subsequence_filtersAndRanksByGapThenLength() {
        // 贪心子序列匹配：chat.md、ChatInputBar.kt 从首字符起连续命中（gap 0），按长度排前后；
        // docs/chat.md 的 "docs" 里先有个 c 被吃掉、要跨段补全，gap 更大排最后。
        assertEquals(
            listOf("chat.md", "ChatInputBar.kt", "docs/chat.md"),
            repository.match(files, "chat")
        )
    }

    @Test
    fun match_isCaseInsensitive() {
        assertEquals(listOf("ChatInputBar.kt"), repository.match(files, "CIB"))
    }

    @Test
    fun match_noMatch_returnsEmpty() {
        assertTrue(repository.match(files, "zzzz").isEmpty())
    }

    @Test
    fun loadFiles_success_parsesJsonDeduplicatesPathsAndUsesCompleteFileQuery() = runTest {
        stubReply(
            rows = """
                {"path":"a.kt"}
                {"path":"sub/b.kt"}
                {"path":"a.kt"}
            """.trimIndent(),
            exitCode = 0,
            diagnostics = "[memory] ready"
        )

        val result = repository.loadFiles("/root/workspace") as FileMentionRepository.LoadResult.Success

        assertEquals(listOf("a.kt", "sub/b.kt"), result.files)
        val command = slot<String>()
        coVerify(exactly = 1) {
            engine.runCommandSyncUnbounded(capture(command), "/root/workspace", 30_000L)
        }
        assertTrue(command.captured.contains("'file' '' '--json' '-n' '0'"))
    }

    @Test
    fun loadFiles_exitCodeOneWithNoRows_isSuccessfulEmptyDirectory() = runTest {
        stubReply(rows = "", exitCode = 1, diagnostics = "no files")

        val result = repository.loadFiles("/root/workspace")

        assertEquals(FileMentionRepository.LoadResult.Success(emptyList()), result)
    }

    @Test
    fun loadFiles_exitCodeZeroWithoutRows_isProtocolFailure() = runTest {
        stubReply(rows = "", exitCode = 0)

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
    }

    @Test
    fun loadFiles_serviceFailure_doesNotTreatDiagnosticsAsAPath() = runTest {
        stubReply(rows = "", exitCode = 2, diagnostics = "rslive service unavailable")

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
        assertTrue((result as FileMentionRepository.LoadResult.Failed).message.contains("service unavailable"))
    }

    @Test
    fun loadFiles_missingEngine_doesNotTreatErrorTextAsAPath() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "未找到 rslive，请在当前执行环境安装 RevSearch。",
            127
        )

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
        assertTrue((result as FileMentionRepository.LoadResult.Failed).message.contains("未找到 rslive"))
    }

    @Test
    fun loadFiles_rslivePreparationFailure_returnsPreparing() = runTest {
        val message = "正在准备 rslive 文件索引"
        coEvery { engine.prepareRslive(any()) } throws RslivePreparingException(message)

        val result = repository.loadFiles("/root/workspace")

        assertEquals(FileMentionRepository.LoadResult.Preparing(message), result)
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun loadFiles_executionEnvironmentUnavailable_returnsUnavailable() = runTest {
        every { engine.isContainerInstalled() } returns false

        val result = repository.loadFiles("/root/workspace")

        assertEquals(FileMentionRepository.LoadResult.Unavailable, result)
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    @Test
    fun loadFiles_interruptedCommand_doesNotTreatPartialErrorAsAPath() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "Error: read interrupted by close() on another thread",
            null
        )

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
        assertTrue((result as FileMentionRepository.LoadResult.Failed).message.contains("中断"))
    }

    @Test
    fun loadFiles_truncatedOutput_failsInsteadOfReturningPartialList() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "{\"path\":\"partial.kt\"}\n${RsliveClient.DIAGNOSTICS}\ntruncated",
            0,
            outputTruncated = true
        )

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
    }

    @Test
    fun loadFiles_invalidJson_failsInsteadOfTreatingLineAsAPath() = runTest {
        stubReply(rows = "command failed: no such file", exitCode = 0)

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
    }

    @Test
    fun loadFiles_missingDiagnosticsSeparator_failsInsteadOfAcceptingPartialProtocol() = runTest {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "{\"path\":\"partial.kt\"}",
            0
        )

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
    }

    @Test
    fun loadFiles_invalidPath_failsInsteadOfReturningTraversalPath() = runTest {
        stubReply(rows = """{"path":"../outside.kt"}""", exitCode = 0)

        val result = repository.loadFiles("/root/workspace")

        assertTrue(result is FileMentionRepository.LoadResult.Failed)
    }

    @Test
    fun loadFiles_cancellationIsPropagated() = runTest {
        val cancellation = CancellationException("cancelled")
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } throws cancellation

        var thrown: CancellationException? = null
        try {
            repository.loadFiles("/root/workspace")
        } catch (error: CancellationException) {
            thrown = error
        }

        assertTrue(thrown === cancellation)
    }

    @Test
    fun loadFiles_filtersHiddenGeneratedAndBinaryPaths() = runTest {
        stubReply(
            rows = listOf(
                "src/Main.kt",
                "docs/guide.md",
                "Makefile",
                "LICENSE",
                "ignored-by-gitignore.tmp",
                ".env",
                ".gitignore",
                "src/.secret/Config.kt",
                ".gradle/caches/cache.kt",
                "build/generated.kt",
                "node_modules/pkg/index.js",
                "vendor/lib.c",
                "dist/output.js",
                "target/output.rs",
                "out/output.txt",
                "__pycache__/cache.py",
                "archive.ZIP",
                "image.png",
                "src/Main.kt"
            ).joinToString("\n") { "{\"path\":\"$it\"}" },
            exitCode = 0
        )

        val result = repository.loadFiles("/root/workspace") as FileMentionRepository.LoadResult.Success

        assertEquals(
            listOf("src/Main.kt", "docs/guide.md", "Makefile", "LICENSE", "ignored-by-gitignore.tmp"),
            result.files
        )
    }

    @Test
    fun loadFiles_moreThanTwentyThousandMentionableFiles_returnsCompleteList() = runTest {
        val expected = (0..20_000).map { "file_$it.kt" }
        val rows = expected.joinToString("\n") { "{\"path\":\"$it\"}" }
        stubReply(rows = rows, exitCode = 0)

        val result = repository.loadFiles("/root/workspace") as FileMentionRepository.LoadResult.Success

        assertEquals(expected.size, result.files.size)
        assertEquals(expected.first(), result.files.first())
        assertEquals(expected.last(), result.files.last())
    }

    @Test
    fun loadFiles_blankPath_returnsUnavailable() = runTest {
        assertEquals(FileMentionRepository.LoadResult.Unavailable, repository.loadFiles(""))
        coVerify(exactly = 0) { engine.runCommandSyncUnbounded(any(), any(), any()) }
    }

    private fun stubReply(rows: String, exitCode: Int, diagnostics: String = "") {
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } returns CommandResult(
            "$rows\n${RsliveClient.DIAGNOSTICS}\n$diagnostics",
            exitCode
        )
    }
}
