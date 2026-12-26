package com.aicode.feature.agent.domain.tool.explorer

/**
 * explorer 工具（search/list）共用的 shell 参数解析与安全白名单逻辑。
 *
 * 模型常把 `| head -30` 这类 shell 管道直接写进工具 args（如 `search(args="-n \"foo\" src | head -30")`）。
 * 这里把 `|` 从 rg/ls 参数中分离出来单独解析：**只放行 head 行数截断**，其余管道命令一律拒绝，
 * 防止借管道语法在容器里执行任意命令。
 */

/** 按 shell 词法把 args 拆成 tokens；引号未闭合返回 null。`\|`/`|` 解析为独立 token `|`，引号内的 `|` 是字面量。 */
fun parseShellWords(input: String): List<String>? {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var tokenStarted = false
    var i = 0
    while (i < input.length) {
        val c = input[i]
        when {
            quote == '\'' -> {
                if (c == '\'') quote = null else current.append(c)
                tokenStarted = true
            }
            quote == '"' -> {
                when (c) {
                    '"' -> quote = null
                    '\\' -> {
                        if (i + 1 < input.length) {
                            i++
                            current.append(input[i])
                        } else {
                            current.append(c)
                        }
                    }
                    else -> current.append(c)
                }
                tokenStarted = true
            }
            c.isWhitespace() -> {
                if (tokenStarted) {
                    result.add(current.toString())
                    current.clear()
                    tokenStarted = false
                }
            }
            c == '\'' || c == '"' -> {
                quote = c
                tokenStarted = true
            }
            c == '\\' -> {
                if (i + 1 < input.length) {
                    i++
                    current.append(input[i])
                } else {
                    current.append(c)
                }
                tokenStarted = true
            }
            else -> {
                current.append(c)
                tokenStarted = true
            }
        }
        i++
    }
    if (quote != null) return null
    if (tokenStarted) result.add(current.toString())
    return result
}

/**
 * 把 tokens 按独立的 `|` 拆为 (管道前的 tokens, 管道段列表)。
 * 无管道返回 (tokens, 空列表)；`|` 前没有任何参数返回 null。
 * 引号内（如 `"a|b"`）的 `|` 属于 token 本身，不会触发拆分。
 */
fun splitPipes(tokens: List<String>): Pair<List<String>, List<List<String>>>? {
    val pipeIndex = tokens.indexOf("|")
    if (pipeIndex < 0) return tokens to emptyList()
    val headTokens = tokens.subList(0, pipeIndex)
    if (headTokens.isEmpty()) return null
    val segments = mutableListOf<List<String>>()
    var i = pipeIndex
    while (i < tokens.size) {
        if (tokens[i] != "|") return null
        i++
        val segStart = i
        while (i < tokens.size && tokens[i] != "|") i++
        segments += tokens.subList(segStart, i)
    }
    return headTokens to segments
}

/**
 * 单次扫描同时拆出参数词与管道段：只有引号外、未转义的 `|` 才是管道分隔符，
 * 支持 `src|head` 无空格写法。引号未闭合、管道前无参数或存在空管道段时返回 null。
 */
fun parseShellWordsAndPipes(input: String): Pair<List<String>, List<List<String>>>? {
    val words = mutableListOf<String>()
    val pipes = mutableListOf<MutableList<String>>()
    val current = StringBuilder()
    var quote: Char? = null
    var tokenStarted = false
    var i = 0

    fun flushWord() {
        if (tokenStarted) {
            val target = pipes.lastOrNull() ?: words
            target.add(current.toString())
            current.clear()
            tokenStarted = false
        }
    }

    while (i < input.length) {
        val c = input[i]
        when {
            quote == '\'' -> {
                if (c == '\'') quote = null else current.append(c)
                tokenStarted = true
            }
            quote == '"' -> {
                when (c) {
                    '"' -> quote = null
                    '\\' -> {
                        if (i + 1 < input.length) {
                            i++
                            current.append(input[i])
                        } else {
                            current.append(c)
                        }
                    }
                    else -> current.append(c)
                }
                tokenStarted = true
            }
            c == '\\' -> {
                if (i + 1 < input.length) {
                    i++
                    current.append(input[i])
                } else {
                    current.append(c)
                }
                tokenStarted = true
            }
            c == '\'' || c == '"' -> {
                quote = c
                tokenStarted = true
            }
            c == '|' -> {
                flushWord()
                if (pipes.isNotEmpty() && pipes.last().isEmpty()) return null
                if (pipes.isEmpty() && words.isEmpty()) return null
                pipes.add(mutableListOf())
            }
            c.isWhitespace() -> flushWord()
            else -> {
                current.append(c)
                tokenStarted = true
            }
        }
        i++
    }
    if (quote != null) return null
    flushWord()
    if (pipes.isNotEmpty() && pipes.last().isEmpty()) return null
    return words to pipes.map { it.toList() }
}

/**
 * head 管道段白名单：仅 `head`（默认 10 行）、`head -N`、`head -n N`，N 必须纯数字。
 * 返回该段允许输出的行数；命令不是 head、或带其它参数（含 `;`、重定向、`head -c` 等）返回 null。
 */
fun headLinesOf(seg: List<String>): Int? = when {
    seg.isEmpty() -> null
    seg[0] != "head" -> null
    seg.size == 1 -> 10
    seg.size == 2 -> {
        val n = seg[1]
        if (n.length > 1 && n[0] == '-' && n.drop(1).all(Char::isDigit)) n.drop(1).toInt() else null
    }
    seg.size == 3 && seg[1] == "-n" -> {
        val n = seg[2]
        if (n.isNotEmpty() && n.all(Char::isDigit)) n.toInt() else null
    }
    else -> null
}

/**
 * 组装传给容器的 rg 搜索命令：基础参数 + 全部参数 token（单引号转义、`~/` 展开为 [home]），
 * 若带管道则原样追加白名单校验过的 `| head ...` 段。管道段含非 head 命令/非法参数时返回 null。
 *
 * [home] 为命令执行环境的 home（本地 PRoot 容器为 /root，远程 SSH 为远程用户 home），
 * 用于展开 `~/` 参数——quote 后 shell 不会自动展开 `~`，故在构造命令时显式展开。
 */
fun buildSearchCommand(tokens: List<String>, home: String = "/root"): String? {
    val command = buildSearchCommandDetailed(tokens, home) ?: return null
    return command.first
}

/**
 * 同 [buildSearchCommand]，但返回 (命令, 生效的 head 行数)。
 * 生效行数供调用方做总量上限：`| head -N` 时 N 就是模型自己要的上限，不再另外截。
 */
fun buildSearchCommandDetailed(tokens: List<String>, home: String = "/root"): Pair<String, Int?>? {
    val (rgTokens, pipeSegments) = splitPipes(tokens) ?: return null
    val args = mutableListOf(
        "rg",
        "--line-number",
        "--no-heading",
        "--with-filename",
        "--color",
        "never"
    )
    args.addAll(rgTokens.map { shellQuote(expandTilde(it, home)) })
    var command = args.joinToString(" ")
    var headLimit: Int? = null
    for (seg in pipeSegments) {
        val lines = headLinesOf(seg) ?: return null
        // 多段管道时取最紧的上限
        headLimit = if (headLimit == null) lines else minOf(headLimit, lines)
        command += " | " + seg.joinToString(" ")
    }
    return command to headLimit
}

/**
 * 把用户写的 rg 参数 token 规范化成 rg 真正认识的写法，并收集提示。
 *
 * 模型经常按 grep 的习惯写参数（审计中最常见的是 `--include=*.py`）或把 shell 通配符写进路径
 * （`src/**/*.kt`）。这两种 rg 都不接受（前者报 unrecognized flag，后者报 IO error），
 * 加起来是一大块失败量。这里做等价改写并返回一句「改成了什么」，模型下一轮就不必重试。
 *
 * @return (改写后的 tokens, 提示列表)。输入不改动，返回新列表。
 */
fun normalizeRgTokens(tokens: List<String>): Pair<List<String>, List<String>> {
    // 只在第一个 `--` 之前做改写；`--` 之后是模式和路径，原样保留，避免把模式里的 `--include=` 改掉。
    val separator = tokens.indexOf("--")
    if (separator >= 0) {
        val (options, rest) = normalizeOptions(tokens.subList(0, separator))
        return (options + tokens.subList(separator, tokens.size)) to rest
    }
    return normalizeOptions(tokens)
}

private fun normalizeOptions(tokens: List<String>): Pair<List<String>, List<String>> {
    val out = mutableListOf<String>()
    val notes = mutableListOf<String>()
    var killed = false
    var i = 0
    while (i < tokens.size) {
        val token = tokens[i]
        when {
            killed -> Unit
            token == "--" -> {
                // `--` 之后全是路径/模式，不再当参数处理
                out.add(token)
                killed = true
            }
            token.startsWith("--include=") -> {
                out.add("-g")
                out.add(token.removePrefix("--include="))
                notes.add("--include=X 是 grep 写法，已按 rg 的 -g X 等价改写。")
                i++
            }
            token == "--include" && i + 1 < tokens.size -> {
                out.add("-g")
                out.add(tokens[i + 1])
                notes.add("--include X 是 grep 写法，已按 rg 的 -g X 等价改写。")
                i += 2
            }
            token == "--exclude-dir" && i + 1 < tokens.size -> {
                out.add("-g")
                out.add("!${tokens[i + 1].trimEnd('/')}/**")
                notes.add("--exclude-dir X 已按 rg 的 -g '!X/**' 等价改写。")
                i += 2
            }
            token.startsWith("--exclude-dir=") -> {
                val dir = token.removePrefix("--exclude-dir=").trimEnd('/')
                out.add("-g")
                out.add("!$dir/**")
                notes.add("--exclude-dir=X 已按 rg 的 -g '!X/**' 等价改写。")
                i++
            }
            token.startsWith("--exclude=") -> {
                out.add("-g")
                out.add("!${token.removePrefix("--exclude=")}")
                notes.add("--exclude=X 已按 rg 的 -g '!X' 等价改写。")
                i++
            }
            token == "--exclude" && i + 1 < tokens.size -> {
                out.add("-g")
                out.add("!${tokens[i + 1]}")
                notes.add("--exclude X 是 grep 写法，已按 rg 的 -g '!X' 等价改写。")
                i += 2
            }
            token == "--exclude-from" || token.startsWith("--exclude-from=") -> {
                // rg 没有从文件读排除列表的等价参数，显式告知该换成什么，避免白跑一次
                notes.add("rg 不支持 --exclude-from，改用多个 -g '!模式' 逐个排除。")
                i += if (token == "--exclude-from") 2 else 1
            }
            else -> {
                out.add(token)
                i++
            }
        }
    }
    val trimmed = out
    if (notes.isNotEmpty()) return trimmed to notes
    // 路径里的 shell 通配符：rg 不展开，会报 IO error。提示模型改用 -g。
    val wildcardPath = wildcardPathToken(trimmed)
    if (wildcardPath != null) {
        val dir = wildcardPath.substringBeforeLast('/', "").ifEmpty { "." }
        notes.add("路径 $wildcardPath 含 shell 通配符，rg 不做 shell 展开、会报 IO error；按文件名过滤请用 -g '${wildcardPath.substringAfterLast('/')}' $dir。")
    }
    return trimmed to notes
}

/** 找出带 `*`/`?`/`[` 且不像正则参数的 token（排除 -e/--regexp 后面的模式）。 */
fun wildcardPathToken(tokens: List<String>): String? {
    var skipNext = false
    for (token in tokens) {
        if (skipNext) {
            skipNext = false
            continue
        }
        if (token == "-e" || token == "--regexp" || token == "-g" || token == "--glob" || token == "-t" || token == "-T") {
            skipNext = true
            continue
        }
        if (token.startsWith("-") || token == "--") continue
        if (token.any { it == '*' || it == '?' } || (token.contains('[') && !token.startsWith("["))) {
            return token
        }
    }
    return null
}

/** search 命令实际使用的行数上限：模型用 `| head -N` 自己限过了就不再额外截。 */
const val SEARCH_DEFAULT_MAX_LINES = 600

/** 把 `~`/`~/` 开头的路径参数展开为 [home] 路径，避免被单引号包裹后 shell 不展开 `~`。 */
fun expandTilde(arg: String, home: String = "/root"): String =
    when {
        arg == "~" -> home
        arg.startsWith("~/") -> home.trimEnd('/') + arg.removePrefix("~")
        else -> arg
    }

/** 单引号包裹，shell 命令安全。 */
fun shellQuote(value: String): String {
    return "'" + value.replace("'", "'\"'\"'") + "'"
}
