package com.aicode.feature.agent.domain.tool.file

import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * readFile 的二进制探测。
 *
 * 背景：模型常把 .so/.elf/.png/.zip/.dex 当文本整读，既占满上下文（审计里最大一次 139KB），
 * 又因为压缩流/机器码里没有可读文本，读进来也拿不到信息。这里只看文件头部
 * [PROBE_BYTES] 字节，按「已知魔数 → UTF-8 可解码性 → NUL/控制字符占比」判定，
 * 代价是一次有界读取，与文件大小无关。
 */
internal object BinaryFileProbe {

    /** 参与判定的头部字节数；覆盖全部魔数，也足够统计可打印占比。 */
    const val PROBE_BYTES = 8192

    /**
     * 控制字符占比超过此值即视为二进制。文本（含中文 UTF-8）该比例接近 0，
     * 压缩流/机器码远高于 30%。NUL 单独判死，因为文本文件不会含 NUL。
     */
    private const val NON_PRINTABLE_RATIO = 0.30

    /** [binary] 为 true 时只填 [kind]；[magicLabel] 是给模型看的判断依据。 */
    data class Verdict(
        val binary: Boolean,
        val kind: String? = null,
        val magicLabel: String? = null
    )

    private class Magic(val kind: String, val label: String, val prefix: IntArray, val offset: Int = 0)

    private fun ascii(s: String) = s.map { it.code }.toIntArray()

    private val MAGICS = listOf(
        Magic("png", "PNG 图像", intArrayOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)),
        Magic("jpeg", "JPEG 图像", intArrayOf(0xFF, 0xD8, 0xFF)),
        Magic("webp", "WebP/RIFF 容器", ascii("RIFF")),
        Magic("gif", "GIF 图像", ascii("GIF8")),
        Magic("bmp", "BMP 图像", intArrayOf(0x42, 0x4D)),
        Magic("elf", "ELF 可执行文件/共享库", intArrayOf(0x7F, 0x45, 0x4C, 0x46)),
        Magic("zip", "ZIP/JAR/APK 压缩包", intArrayOf(0x50, 0x4B, 0x03, 0x04)),
        Magic("zip", "ZIP 空归档", intArrayOf(0x50, 0x4B, 0x05, 0x06)),
        Magic("dex", "DEX（Android 字节码）", ascii("dex\n")),
        Magic("gzip", "GZIP 压缩流", intArrayOf(0x1F, 0x8B)),
        Magic("xz", "XZ 压缩流", intArrayOf(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)),
        Magic("bzip2", "BZIP2 压缩流", ascii("BZh")),
        Magic("7z", "7z 压缩包", intArrayOf(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)),
        Magic("rar", "RAR 压缩包", intArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)),
        Magic("wasm", "WebAssembly 模块", intArrayOf(0x00, 0x61, 0x73, 0x6D)),
        Magic("pdf", "PDF 文档", ascii("%PDF")),
        Magic("font", "TrueType 字体", intArrayOf(0x00, 0x01, 0x00, 0x00)),
        Magic("font", "OpenType 字体", ascii("OTTO")),
        Magic("sqlite", "SQLite 数据库", ascii("SQLite format 3\u0000")),
        Magic("class", "Java class 文件", intArrayOf(0xCA, 0xFE, 0xBA, 0xBE))
    )

    /** MP4/ISOBMFF：第 4~7 字节是 box 类型，光看 4 字节全零前缀会误伤别的文件，单独判。 */
    private val MP4_BOXES = setOf("ftyp", "moov", "mdat", "free", "wide")

    fun detect(head: ByteArray): Verdict {
        if (head.isEmpty()) return Verdict(binary = false)
        for (magic in MAGICS) {
            if (matches(head, magic)) return Verdict(binary = true, kind = magic.kind, magicLabel = magic.label)
        }
        if (isMp4(head)) return Verdict(binary = true, kind = "mp4", magicLabel = "MP4/ISOBMFF 媒体")
        val text = decodeUtf8(head) ?: return Verdict(binary = true, kind = "binary", magicLabel = "含非法 UTF-8 字节序列")
        if (text.indexOf('\u0000') >= 0) return Verdict(binary = true, kind = "binary", magicLabel = "包含 NUL 字节")
        val controls = text.count { it.isISOControl() && it !in "\n\r\t\u000C" }
        val ratio = if (text.isEmpty()) 0.0 else controls.toDouble() / text.length
        return if (ratio > NON_PRINTABLE_RATIO) {
            Verdict(binary = true, kind = "binary", magicLabel = "控制字符占 %.0f%%".format(ratio * 100))
        } else {
            Verdict(binary = false)
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String? {
        val sample = if (bytes.size > PROBE_BYTES) bytes.copyOf(PROBE_BYTES) else bytes
        // 截断可能切在多字节序列中间，丢掉末尾那个不完整序列再解码，避免把普通中文文本误判成二进制。
        val end = trimIncompleteTail(sample)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(sample, 0, end)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    /** 从中段回退到最后一个完整 UTF-8 序列边界；最多回退 3 字节。 */
    private fun trimIncompleteTail(bytes: ByteArray): Int {
        var i = bytes.size - 1
        var back = 0
        while (i >= 0 && back < 4) {
            val b = bytes[i].toInt() and 0xFF
            if (b and 0xC0 == 0x80) {
                // 续字节，继续往前找首字节
                i--
                back++
                continue
            }
            val need = when {
                b and 0x80 == 0 -> 1
                b and 0xE0 == 0xC0 -> 2
                b and 0xF0 == 0xE0 -> 3
                b and 0xF8 == 0xF0 -> 4
                else -> return bytes.size
            }
            return if (bytes.size - i >= need) bytes.size else i
        }
        return bytes.size
    }

    private fun isMp4(head: ByteArray): Boolean {
        if (head.size < 8) return false
        return String(head, 4, 4, StandardCharsets.US_ASCII) in MP4_BOXES
    }

    private fun matches(head: ByteArray, magic: Magic): Boolean {
        if (head.size < magic.offset + magic.prefix.size) return false
        return magic.prefix.withIndex().all { (i, v) -> (head[magic.offset + i].toInt() and 0xFF) == v }
    }

    /** 从头部字节里抽「可打印行」预览：跳过机器码/压缩流残片，最多 [maxLines] 行。 */
    fun printablePreview(head: ByteArray, maxLines: Int = 20, maxLineChars: Int = 200): List<String> {
        val text = String(head, StandardCharsets.UTF_8)
        val out = mutableListOf<String>()
        for (line in text.lineSequence()) {
            if (out.size >= maxLines) break
            // 二进制里的「行」往往是到下一个 \n，先剥掉控制字符再判断这一行是否有实际内容。
            val printable = line.filter { it == '\t' || (!it.isISOControl() && it != '\uFFFD') }
            val meaningful = printable.count { it.isLetterOrDigit() || it in " \t{}()<>[]=:;,.\"'/*-#@" }
            // 少于 4 个有意义字符的行基本是字节噪声，跳过
            if (meaningful < 4) continue
            out.add(if (printable.length > maxLineChars) printable.take(maxLineChars) + "…" else printable)
        }
        return out
    }

    /**
     * 解析 ELF 头给出架构判断依据。只读前 20 字节：section 表定位与名字解析需要读文件尾，
     * 对「告诉模型这是什么」没有增量价值，故不做。
     */
    fun describeElf(head: ByteArray): String? {
        if (head.size < 20) return null
        if (head[0] != 0x7F.toByte() || head[1] != 'E'.code.toByte() ||
            head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte()
        ) return null
        val bits = when (head[4].toInt()) { 2 -> "64 位"; 1 -> "32 位"; else -> "未知位数" }
        val littleEndian = head[5].toInt() == 1
        fun u16(off: Int): Int =
            if (littleEndian) (head[off].toInt() and 0xFF) or ((head[off + 1].toInt() and 0xFF) shl 8)
            else ((head[off].toInt() and 0xFF) shl 8) or (head[off + 1].toInt() and 0xFF)
        val machine = u16(18)
        val arch = when (machine) {
            0xB7 -> "AArch64 (ARM64)"
            0x28 -> "ARM"
            0x3E -> "x86-64"
            0x03 -> "x86"
            0xF3 -> "RISC-V"
            0x08 -> "MIPS"
            else -> "machine=0x%X".format(machine)
        }
        val type = when (u16(16)) {
            1 -> "可重定位目标文件"
            2 -> "可执行文件"
            3 -> "共享库/动态链接对象"
            4 -> "核心转储"
            else -> "type=${u16(16)}"
        }
        return "ELF，$bits，${if (littleEndian) "小端" else "大端"}，$arch，$type"
    }
}
