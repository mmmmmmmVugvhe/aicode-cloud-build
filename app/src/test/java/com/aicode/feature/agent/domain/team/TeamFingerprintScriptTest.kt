package com.aicode.feature.agent.domain.team

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamFingerprintScriptTest {
    private fun command(root: File, vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder(*args).directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun fingerprint(root: File, scopes: List<String>, includeAllGitArtifacts: Boolean = true): String {
        val (code, output) = command(root, "python3", "-c", TeamFingerprintScript.build(scopes, includeAllGitArtifacts))
        assertEquals(output, 0, code)
        assertTrue(output, output.matches(Regex("[0-9a-f]{64}")))
        return output
    }

    private fun inRepository(test: (File) -> Unit) {
        val root = Files.createTempDirectory("team-artifact-").toFile()
        try {
            assertEquals(0, command(root, "git", "init", "-q").first)
            File(root, ".gitignore").writeText("generated/\nunrelated/\n")
            test(root)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun ignoredFilesInsideDeclaredScopeInvalidateReview() = inRepository { root ->
        val output = File(root, "generated/output.txt").apply { parentFile.mkdirs(); writeText("first") }
        val first = fingerprint(root, listOf("generated"))
        output.writeText("second")
        val second = fingerprint(root, listOf("generated"))
        assertNotEquals(first, second)
        output.delete()
        assertNotEquals(second, fingerprint(root, listOf("generated")))
    }

    @Test fun ignoredUnrelatedOutputDoesNotInvalidateDeclaredArtifact() = inRepository { root ->
        File(root, "generated").mkdirs()
        val first = fingerprint(root, listOf("generated"))
        File(root, "unrelated/log.txt").apply { parentFile.mkdirs(); writeText("unrelated") }
        assertEquals(first, fingerprint(root, listOf("generated")))
    }

    @Test fun trackedDeletionAndScopedSymlinkChangesAreVisible() = inRepository { root ->
        val tracked = File(root, "tracked.txt").apply { writeText("tracked") }
        assertEquals(0, command(root, "git", "add", "tracked.txt").first)
        val before = fingerprint(root, emptyList())
        tracked.delete()
        assertNotEquals(before, fingerprint(root, emptyList()))
        File(root, "generated").mkdirs()
        val link = File(root, "generated/link").toPath()
        Files.createSymbolicLink(link, File("one").toPath())
        val firstLink = fingerprint(root, listOf("generated"))
        Files.delete(link)
        Files.createSymbolicLink(link, File("two").toPath())
        assertNotEquals(firstLink, fingerprint(root, listOf("generated")))
    }

    @Test fun scopeEncodingCannotTurnNamesIntoPythonCode() = inRepository { root ->
        val name = "generated'雪"
        File(root, name).mkdirs()
        File(root, "$name/a.txt").writeText("safe")
        assertTrue(fingerprint(root, listOf(name)).isNotBlank())
        assertFalse(File(root, "injected").exists())
    }

    @Test fun directoriesLinkedOutsideWorkspaceAreRejected() = inRepository { root ->
        val outside = Files.createTempDirectory("team-external-").toFile()
        try {
            Files.createSymbolicLink(File(root, "external").toPath(), outside.toPath())
            val (code, _) = command(root, "python3", "-c", TeamFingerprintScript.build(listOf("external")))
            assertNotEquals(0, code)
        } finally { outside.deleteRecursively() }
    }

    @Test fun unrelatedTrackedWorkerCannotInvalidateScopedAcceptance() = inRepository { root ->
        val first = File(root, "one/result.txt").apply { parentFile.mkdirs(); writeText("first") }
        val second = File(root, "two/result.txt").apply { parentFile.mkdirs(); writeText("second") }
        assertEquals(0, command(root, "git", "add", "one", "two").first)
        val scoped = fingerprint(root, listOf("one"), false)
        val global = fingerprint(root, listOf("one", "two"))
        second.writeText("other worker still writing")
        assertEquals(scoped, fingerprint(root, listOf("one"), false))
        assertNotEquals(global, fingerprint(root, listOf("one", "two")))
        first.writeText("changed task output")
        assertNotEquals(scoped, fingerprint(root, listOf("one"), false))
    }

    @Test fun scopedTrackedDeletionAndIgnoredFileStillInvalidateAcceptance() = inRepository { root ->
        val tracked = File(root, "one/tracked.txt").apply { parentFile.mkdirs(); writeText("tracked") }
        assertEquals(0, command(root, "git", "add", "one").first)
        val original = fingerprint(root, listOf("one"), false)
        tracked.delete()
        assertNotEquals(original, fingerprint(root, listOf("one"), false))
        val deleted = fingerprint(root, listOf("one"), false)
        File(root, ".gitignore").appendText("one/ignored.txt\n")
        File(root, "one/ignored.txt").writeText("must count")
        assertNotEquals(deleted, fingerprint(root, listOf("one"), false))
    }

    @Test fun dependencyOutputsInvalidateDependentScopedAcceptance() = inRepository { root ->
        File(root, "one").mkdirs()
        val dependency = File(root, "base/result.txt").apply { parentFile.mkdirs(); writeText("base") }
        val first = fingerprint(root, listOf("one", "base"), false)
        dependency.writeText("dependency changed")
        assertNotEquals(first, fingerprint(root, listOf("one", "base"), false))
    }

    @Test fun literalDirectoryNamesDoNotIncludeOtherWorkersThroughGitPatterns() = inRepository { root ->
        val target = File(root, "module[one]/result.txt").apply { parentFile.mkdirs(); writeText("target") }
        val unrelated = File(root, "moduleo/result.txt").apply { parentFile.mkdirs(); writeText("unrelated") }
        assertEquals(0, command(root, "git", "--literal-pathspecs", "add", "module[one]", "moduleo").first)
        val before = fingerprint(root, listOf("module[one]"), false)
        unrelated.writeText("independent worker changed")
        assertEquals(before, fingerprint(root, listOf("module[one]"), false))
        target.writeText("target changed")
        assertNotEquals(before, fingerprint(root, listOf("module[one]"), false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun parentTraversalIsRejectedBeforeCommandConstruction() {
        TeamFingerprintScript.build(listOf("../outside"))
    }
}
