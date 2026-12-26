package com.aicode.feature.agent.domain.tool.explorer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RsliveSearchArgsTest {

    private fun invalid(raw: String): String {
        return try {
            parseRsliveSearchArgs(raw, "/home/alice")
            fail("Expected invalid rslive args: $raw")
            error("unreachable")
        } catch (error: IllegalArgumentException) {
            error.message.orEmpty()
        }
    }

    @Test
    fun fixedStringSearchMapsPatternPathAndDefaultLimit() {
        val parsed = parseRsliveSearchArgs("-F 'fun main' ~/workspace/app -n", "/root")

        assertEquals(
            listOf("find", "fun main", "/root/workspace/app", "-s", "--json", "-n", "601"),
            parsed.arguments
        )
        assertEquals(SEARCH_DEFAULT_MAX_LINES, parsed.limit)
        assertTrue(parsed.globs.isEmpty())
        assertFalse(parsed.filesOnly)
        assertFalse(parsed.count)
    }

    @Test
    fun regexSearchMapsCaseAndContextOptionsToRslive() {
        val parsed = parseRsliveSearchArgs("--regex 'fun .*' src -i -C 2", "/home/alice")

        assertEquals(
            listOf("find", "fun .*", "src", "-C", "2", "-e", "--json", "-n", "601"),
            parsed.arguments
        )
        assertEquals(SEARCH_DEFAULT_MAX_LINES, parsed.limit)
    }

    @Test
    fun regexpOptionOnlySelectsPatternAndRequiresExplicitRegexMode() {
        val parsed = parseRsliveSearchArgs("-e 'a.*b'", "/root")
        val explicitRegex = parseRsliveSearchArgs("--regex -e 'a.*b'", "/root")

        assertEquals(listOf("find", "a.*b", "-s", "--json", "-n", "601"), parsed.arguments)
        assertEquals(listOf("find", "a.*b", "-s", "-e", "--json", "-n", "601"), explicitRegex.arguments)
    }

    @Test
    fun fixedStringAndExplicitRegexCombinationIsRejected() {
        assertTrue(invalid("-F --regex 'a.*b'").contains("不能同时"))
    }

    @Test
    fun globFilteringKeepsRsliveQueryUnboundedAndHeadControlsReturnedLimit() {
        val parsed = parseRsliveSearchArgs(
            "-g '*.kt' -g '!**/generated/**' needle /root/workspace/src | head -n 12",
            "/root"
        )

        assertEquals(listOf("*.kt", "!**/generated/**"), parsed.globs)
        assertEquals(12, parsed.limit)
        assertEquals(
            listOf("find", "needle", "/root/workspace/src", "-s", "--json", "-n", "0"),
            parsed.arguments
        )
    }

    @Test
    fun globEqualsSyntaxAndMultipleHeadSegmentsUseTheTightestLimit() {
        val parsed = parseRsliveSearchArgs("--glob=src/**/*.kt needle | head -30 | head -n 8", "/root")

        assertEquals(listOf("src/**/*.kt"), parsed.globs)
        assertEquals(8, parsed.limit)
        assertEquals("0", parsed.arguments.last())
    }

    @Test
    fun quotedSinglePipeIsSearchedAsLiteralAndUnspacedPipeTruncates() {
        val pipeSearch = parseRsliveSearchArgs("-F '|' src", "/root")
        assertEquals(listOf("find", "|", "src", "-s", "--json", "-n", "601"), pipeSearch.arguments)
        assertEquals(SEARCH_DEFAULT_MAX_LINES, pipeSearch.limit)

        val unspaced = parseRsliveSearchArgs("-F foo src|head -30", "/root")
        assertEquals(listOf("find", "foo", "src", "-s", "--json", "-n", "31"), unspaced.arguments)
        assertEquals(30, unspaced.limit)
    }

    @Test
    fun rsliveFiltersAndFilesOrCountOutputAreMappedWithoutRgFlags() {
        val parsed = parseRsliveSearchArgs("needle src --and required --or alternative --exclude build -l", "/root")
        val counted = parseRsliveSearchArgs("needle src -c", "/root")

        assertEquals(
            listOf("find", "needle", "src", "--and", "required", "--or", "alternative", "--exclude", "build", "-s", "--json", "-n", "0"),
            parsed.arguments
        )
        assertTrue(parsed.filesOnly)
        assertFalse(parsed.count)
        assertEquals(SEARCH_DEFAULT_MAX_LINES, parsed.limit)
        assertTrue(counted.count)
        assertEquals("0", counted.arguments.last())
    }

    @Test
    fun rgOutputFlagsAreAcceptedOnlyWhenTheirMeaningIsEquivalent() {
        val parsed = parseRsliveSearchArgs(
            "-n --line-number --no-heading --with-filename -H --no-color needle",
            "/root"
        )

        assertEquals(listOf("find", "needle", "-s", "--json", "-n", "601"), parsed.arguments)
    }

    @Test
    fun rgFlagsWithoutRsliveEquivalentAreRejected() {
        for (option in listOf("--hidden", "--no-ignore", "-uu", "--include=*.kt", "--pcre2", "--max-count=1")) {
            val message = invalid("$option needle")
            assertTrue("$option should be rejected with an explanation", message.contains("不支持参数"))
        }
    }

    @Test
    fun malformedOrAmbiguousInputIsRejected() {
        assertTrue(invalid("-F 'unclosed").contains("未闭合"))
        assertTrue(invalid("-g").contains("缺少参数"))
        assertTrue(invalid("needle src extra").contains("一次搜索只支持一个"))
        assertTrue(invalid("needle src/*.kt").contains("真实目录或文件"))
        assertTrue(invalid("| grep needle").isNotBlank())
        assertTrue(invalid("needle | head -n -1").contains("head"))
        assertTrue(invalid("needle | sort").contains("head"))
        assertTrue(invalid("needle | head -c 100").contains("head"))
        assertTrue(invalid("").contains("查询词"))
    }

    @Test
    fun headLimitIsClampedAndZeroRemainsZero() {
        val oversized = parseRsliveSearchArgs("needle | head -n 12000", "/root")
        val zero = parseRsliveSearchArgs("needle | head -0", "/root")

        assertEquals(10_000, oversized.limit)
        assertEquals(0, zero.limit)
    }

    @Test
    fun matchesRsliveGlobsSupportsIncludeBasenameDirectoryAndExclusionPatterns() {
        val globs = listOf("*.kt", "!**/generated/**")

        assertTrue(matchesRsliveGlobs("src/Main.kt", globs))
        assertTrue(matchesRsliveGlobs("Main.kt", globs))
        assertFalse(matchesRsliveGlobs("src/Main.java", globs))
        assertFalse(matchesRsliveGlobs("src/generated/Main.kt", globs))
        assertTrue(matchesRsliveGlobs("src/generated/Main.kt", listOf("src/**/*.kt")))
        assertTrue(matchesRsliveGlobs("src/Main.kt", emptyList()))
    }
}
