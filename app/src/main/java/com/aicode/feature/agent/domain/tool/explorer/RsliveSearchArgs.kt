package com.aicode.feature.agent.domain.tool.explorer

internal data class RsliveSearchArgs(
    val arguments: List<String>,
    val limit: Int,
    val globs: List<String>,
    val filesOnly: Boolean,
    val count: Boolean
)

internal fun parseRsliveSearchArgs(raw: String, home: String): RsliveSearchArgs {
    val (words, pipes) = parseShellWordsAndPipes(raw) ?: throw IllegalArgumentException(
        if (parseShellWords(raw) == null) "args 中的引号未闭合。" else "args 管道格式无效（仅支持末尾 | head [-n N] 截断）。"
    )
    val head = pipes.map { headLinesOf(it) ?: throw IllegalArgumentException("只支持末尾 | head [-n N] 截断。") }.minOrNull()
    val globs = mutableListOf<String>()
    val options = mutableListOf<String>()
    var pattern: String? = null
    var scope: String? = null
    var sensitive = true
    var regex = false
    var fixed = false
    var filesOnly = false
    var count = false
    var positional = false
    var i = 0
    fun nextValue(option: String): String {
        i++
        return words.getOrNull(i) ?: throw IllegalArgumentException("$option 缺少参数。")
    }
    fun number(option: String, value: String): String {
        val n = value.toIntOrNull()
        require(n != null && n in 0..10_000) { "$option 需要 0 至 10000 的整数。" }
        return n.toString()
    }
    while (i < words.size) {
        val word = words[i]
        when {
            !positional && word == "--" -> positional = true
            !positional && word in setOf("-n", "--line-number", "--no-heading", "--with-filename", "-H", "--no-color") -> Unit
            !positional && word in setOf("-i", "--ignore-case") -> sensitive = false
            !positional && word in setOf("-s", "--case-sensitive", "--case") -> sensitive = true
            !positional && word in setOf("-F", "--fixed-strings") -> fixed = true
            !positional && word == "--regex" -> regex = true
            !positional && word in setOf("-e", "--regexp") -> {
                require(pattern == null) { "多模式搜索请使用 --or，或 --regex 后写正则。" }
                pattern = nextValue(word)
            }
            !positional && word in setOf("-g", "--glob") -> globs += nextValue(word)
            !positional && word.startsWith("--glob=") -> globs += word.substringAfter('=')
            !positional && word in setOf("-C", "-A", "-B") -> options += listOf(word, number(word, nextValue(word)))
            !positional && word.matches(Regex("-[CAB][0-9]+")) -> options += listOf(word.take(2), number(word.take(2), word.drop(2)))
            !positional && word in setOf("--and", "--or", "--exclude") -> options += listOf(word, nextValue(word))
            !positional && word in setOf("-l", "--files-with-matches") -> filesOnly = true
            !positional && word in setOf("-c", "--count") -> count = true
            !positional && word.startsWith('-') -> throw IllegalArgumentException("rslive 不支持参数 $word。支持 -i、-s、-F、--regex、-e、-g、-C/-A/-B、--and/--or/--exclude、-l、-c；隐藏文件与索引范围由 rslive 配置决定。")
            pattern == null -> pattern = word
            scope == null -> scope = expandTilde(word, home)
            else -> throw IllegalArgumentException("一次搜索只支持一个目录或文件路径。")
        }
        i++
    }
    require(!(regex && fixed)) { "--regex 与 -F 不能同时使用。" }
    require(!pattern.isNullOrEmpty()) { "缺少查询词（例：-F 'fun main' ~/workspace/app）。" }
    require(scope?.any { it in "*?[" } != true) { "路径请写真实目录或文件，按文件名过滤请用 -g。" }
    val limit = (head ?: SEARCH_DEFAULT_MAX_LINES).coerceAtMost(10_000)
    val arguments = mutableListOf("find", requireNotNull(pattern))
    scope?.let { arguments += it }
    arguments += options
    if (sensitive) arguments += "-s"
    if (regex && !fixed) arguments += "-e"
    arguments += listOf("--json", "-n", if (globs.isEmpty() && !count && !filesOnly) (limit + 1).toString() else "0")
    return RsliveSearchArgs(arguments, limit, globs, filesOnly, count)
}

internal fun matchesRsliveGlobs(path: String, globs: List<String>): Boolean {
    val includes = globs.filterNot { it.startsWith('!') }
    fun matches(glob: String): Boolean {
        val value = glob.trimStart('/')
        val regex = buildString {
            append('^')
            var i = 0
            while (i < value.length) {
                when (val c = value[i]) {
                    '*' -> {
                        if (value.getOrNull(i + 1) == '*') {
                            i++
                            if (value.getOrNull(i + 1) == '/') { i++; append("(?:.*/)?") } else append(".*")
                        } else append("[^/]*")
                    }
                    '?' -> append("[^/]")
                    else -> append(Regex.escape(c.toString()))
                }
                i++
            }
            append('$')
        }.toRegex()
        return regex.matches(if ('/' in value) path else path.substringAfterLast('/'))
    }
    return (includes.isEmpty() || includes.any(::matches)) && globs.filter { it.startsWith('!') }.none { matches(it.drop(1)) }
}
