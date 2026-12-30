package com.github.jing332.tts_server_android.service.dubbing

import com.github.jing332.common.audio.AudioUtils
import com.github.jing332.tts_server_android.conf.AppConfig
import org.json.JSONArray
import org.json.JSONObject
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 配音悬浮窗的文件与编号管理。
 *
 * 目录约定（沿用旧脚本，兼容已有素材）：
 * - {ROOT}/0txt/   原始台词文本、导出的合并字幕 zimu.txt
 * - {ROOT}/0zimu/  每条台词一个文件 NNN.txt（三位数字编号）
 * - {ROOT}/00mp3/  合成音频 NNN.wav / NNN.mp3
 *
 * 说明：ROOT 原为 /storage/emulated/0（需要 MANAGE_EXTERNAL_STORAGE 全文件权限），
 * 已改为应用外部目录 Android/data/<包名>/files，无需任何存储权限即可读写。
 *
 * 编号从大到小递减（默认从 999 开始），与旧脚本一致。
 */
object DubbingStore {
    private val ROOT: String by lazy {
        (appCtx.getExternalFilesDir(null) ?: appCtx.filesDir).absolutePath
    }
    /** 源文本 / 字幕统一放 0txt（各前缀系列共用，不随前缀切换） */
    val txtDir = File("$ROOT/0txt")

    /**
     * 三个输出文件夹的前缀，可配置（默认 "00"）。
     * 切换为 "01" 后保存路径变为 01zimu / 01mp3 / 01mp3linshi，
     * 便于在 00 系列装满后另开一套、保留旧记录。
     */
    var folderPrefix: String
        get() = AppConfig.dubbingFolderPrefix.value.ifBlank { "00" }
        set(v) {
            val clean = v.trim().replace("/", "").replace("\\", "").take(8)
            AppConfig.dubbingFolderPrefix.value = clean.ifBlank { "00" }
        }

    val subtitleDir get() = File("$ROOT/${folderPrefix}zimu")
    val audioDir get() = File("$ROOT/${folderPrefix}mp3")
    /** 每行逐次合成的历史缓存目录（与成品 mp3 分开，避免干扰挑选音频） */
    val lineCacheRoot get() = File("$ROOT/${folderPrefix}mp3linshi")

    /** 整条字幕配音成品目录（各前缀系列共用，不随前缀切换） */
    val srtDubDir = File("$ROOT/0zimupy")

    // ---- 指定前缀的路径（用于"合成字幕"：必须按记录文件里的前缀取，不受当前前缀影响） ----

    fun subtitleDirOf(prefix: String): File = File("$ROOT/${prefix}zimu")
    fun audioDirOf(prefix: String): File = File("$ROOT/${prefix}mp3")
    fun subtitleFileOf(prefix: String, number: Int): File =
        File(subtitleDirOf(prefix), "${formatNumber(number)}.txt")

    fun wavFileOf(prefix: String, number: Int): File =
        File(audioDirOf(prefix), "${formatNumber(number)}.wav")

    /** 指定前缀下该编号已有的音频（优先 wav），不存在返回 null */
    fun audioFileOf(prefix: String, number: Int): File? {
        val name = formatNumber(number)
        val dir = audioDirOf(prefix)
        File(dir, "$name.wav").takeIf { it.exists() }?.let { return it }
        File(dir, "$name.mp3").takeIf { it.exists() }?.let { return it }
        return null
    }

    fun loadLinesOf(prefix: String, number: Int): List<Line> {
        val f = subtitleFileOf(prefix, number)
        if (!f.exists()) return emptyList()
        return runCatching { parseLines(f.readText()) }.getOrDefault(emptyList())
    }

    /** 一行台词：tag 为发音人标签（= 配置的 displayName，稳定不变），null=默认发音人 */
    data class Line(val tag: String?, val text: String)

    fun ensureDirs() {
        txtDir.mkdirs()
        subtitleDir.mkdirs()
        audioDir.mkdirs()
        lineCacheRoot.mkdirs()
        srtDubDir.mkdirs()
    }

    fun formatNumber(n: Int): String =
        if (n in 0..999) String.format("%03d", n) else n.toString()

    private fun File.threeDigitAudioNumbers(): List<Int> =
        listFiles { _, name ->
            val base = name.substringBeforeLast('.', "")
            val ext = name.substringAfterLast('.', "").lowercase()
            base.matches(Regex("^\\d{3}$")) && (ext == "mp3" || ext == "wav")
        }?.mapNotNull { it.name.substringBeforeLast('.').toIntOrNull() } ?: emptyList()

    /** 扫描已有音频，取最小编号-1；无文件时为 999 */
    fun scanCurrentNumber(): Int {
        ensureDirs()
        val nums = audioDir.threeDigitAudioNumbers()
        return if (nums.isEmpty()) 999 else (nums.min() - 1).coerceAtLeast(0)
    }

    /** 当前编号对应的音频文件（优先 wav），不存在返回 null */
    fun audioFile(number: Int): File? {
        val name = formatNumber(number)
        val wav = File(audioDir, "$name.wav")
        if (wav.exists()) return wav
        val mp3 = File(audioDir, "$name.mp3")
        if (mp3.exists()) return mp3
        return null
    }

    fun subtitleFile(number: Int): File = File(subtitleDir, "${formatNumber(number)}.txt")

    fun wavFile(number: Int): File = File(audioDir, "${formatNumber(number)}.wav")

    // ------------ 台词行的序列化 ------------
    // 存储格式：每行 "tag|文本"，tag 为发音人标签（displayName），默认发音人时 tag 为空，即 "|文本"。
    // 兼容旧格式：旧版前缀是数字 id，parse 时保留为 tag 字符串，合成时再按 id 兼容匹配。

    fun serializeLines(lines: List<Line>): String =
        lines.joinToString("\n") { "${it.tag?.replace("|", "_") ?: ""}|${it.text.replace("\n", " ")}" }

    fun parseLines(raw: String): List<Line> =
        raw.split("\n").filter { it.isNotBlank() }.map { line ->
            val idx = line.indexOf('|')
            if (idx >= 0) {
                // 前缀为标签：可能是 displayName，也可能是旧版的数字 id
                val prefix = line.substring(0, idx).trim()
                val tag = if (prefix.isEmpty()) null else prefix
                Line(tag, line.substring(idx + 1))
            } else {
                // 兼容旧脚本格式 "tag★text" 或纯文本
                Line(null, line.substringAfter('★', line))
            }
        }

    fun loadLines(number: Int): List<Line> {
        val f = subtitleFile(number)
        if (!f.exists()) return emptyList()
        return runCatching { parseLines(f.readText()) }.getOrDefault(emptyList())
    }

    /**
     * 读取与 currentNumber 相邻的台词文件（0zimu/NNN.txt），
     * 仅扫描 [currentNumber - window, currentNumber + window] 范围内的文件（默认 ±60，
     * 避免全量 listFiles 太卡），按与当前序号的距离升序排序（距离相同则更小序号优先，
     * 即向后/更早），提取每行标签去重，最多返回 limit 个最近标签（不够则有多少算多少）。
     * 用于配音时快速复用相邻集数用过的发音人。
     */
    fun loadRecentTags(currentNumber: Int, limit: Int = 10, window: Int = 60): List<String> {
        // 直接按编号探测文件，避免一次性扫描整个 0zimu 目录
        val candidates = (currentNumber - window..currentNumber + window)
            .map { n -> n to subtitleFile(n) }
            .filter { it.second.exists() }
        // 距离升序；距离相同则序号小的（向后）优先
        val sorted = candidates.sortedWith(
            compareBy({ Math.abs(it.first - currentNumber) }, { it.first })
        )

        val result = LinkedHashSet<String>()
        for ((_, f) in sorted) {
            if (result.size >= limit) break
            runCatching { parseLines(f.readText()) }.getOrDefault(emptyList())
                .forEach { line ->
                    val t = line.tag
                    if (!t.isNullOrBlank()) result.add(t)
                }
        }
        return result.take(limit)
    }

    fun saveLines(number: Int, lines: List<Line>) {
        ensureDirs()
        subtitleFile(number).writeText(serializeLines(lines))
    }

    /**
     * 向「数字更大」（已配音、倒序时更早配过）方向最多找 [maxSteps] 个 txt，
     * 返回找到的第一个 txt 中最后一行（最近说话）的非空标签；找不到返回 null。
     * 配音时常遇到某几段没标发音人（如纯旁白），需要沿用上一个说话人的标签来定位发音人。
     *
     * @param prefix 字幕/台词所在前缀系列（合成字幕时可能是记录文件里记的前缀，不一定等于当前前缀）
     */
    fun findForwardTag(prefix: String, currentNumber: Int, maxSteps: Int = 40): String? {
        for (i in 1..maxSteps) {
            val n = currentNumber + i
            if (n > 999) break
            val f = subtitleFileOf(prefix, n)
            if (!f.exists()) continue
            val tag = runCatching { parseLines(f.readText()) }.getOrDefault(emptyList())
                .lastOrNull { !it.tag.isNullOrBlank() }?.tag
            if (!tag.isNullOrBlank()) return tag
        }
        return null
    }

    // ------------ 字幕导出 / 清理 ------------

    /** 把 0zimu 中所有 NNN.txt 按编号从大到小合并（纯文本，去掉标签）写入 0txt/zimu.txt */
    fun exportSubtitles(): File {
        ensureDirs()
        val files = subtitleDir.listFiles { _, name -> name.endsWith(".txt") }
            ?.sortedByDescending { it.name } ?: emptyList()
        val sb = StringBuilder()
        files.forEach { f ->
            val text = runCatching { parseLines(f.readText()) }.getOrDefault(emptyList())
                .joinToString("，") { it.text.trim() }
            sb.append('\n').append(text)
        }
        val out = File(txtDir, "zimu.txt")
        out.writeText(sb.toString())
        return out
    }

    fun clearSubtitles() {
        subtitleDir.listFiles()?.forEach { it.deleteRecursively() }
        ensureDirs()
    }

    fun clearAudio() {
        audioDir.listFiles()?.forEach { it.deleteRecursively() }
        lineCacheRoot.listFiles()?.forEach { it.deleteRecursively() }
        ensureDirs()
    }

    /**
     * 删除某个编号的全部产物：台词 txt、成品 wav / mp3、以及该编号下所有行的历史缓存。
     * @return true 表示至少删掉了一个文件（false = 该编号本来就是空的）
     */
    fun deleteNumber(number: Int): Boolean {
        val name = formatNumber(number)
        var deleted = false
        listOf(
            subtitleFile(number),
            File(audioDir, "$name.wav"),
            File(audioDir, "$name.mp3"),
            File(lineCacheRoot, name), // 该编号下的 row0/row1… 历史缓存目录
        ).forEach {
            if (it.exists() && it.deleteRecursively()) deleted = true
        }
        return deleted
    }

    /**
     * 只删除某个编号的音频产物：成品 wav / mp3、以及该编号下所有行的历史缓存。
     * 保留台词 txt，便于之后重新合成而不用重新输入文本。
     * @return true 表示至少删掉了一个文件（false = 该编号本来就没有音频）
     */
    fun deleteWavOnly(number: Int): Boolean {
        val name = formatNumber(number)
        var deleted = false
        listOf(
            File(audioDir, "$name.wav"),
            File(audioDir, "$name.mp3"),
            File(lineCacheRoot, name), // 该编号下的 row0/row1… 历史缓存目录
        ).forEach {
            if (it.exists() && it.deleteRecursively()) deleted = true
        }
        return deleted
    }

    // ------------ 外部 wav 导入 ------------

    /** 把 00mp3 中最新修改的、文件名不是三位数字的 wav 重命名为当前编号 NNN.wav */
    fun importLatestWav(number: Int): Boolean {
        val candidates = audioDir.listFiles { _, name ->
            name.lowercase().endsWith(".wav") &&
                    !name.substringBeforeLast('.').matches(Regex("^\\d{3}$"))
        } ?: return false
        val latest = candidates.maxByOrNull { it.lastModified() } ?: return false
        val target = wavFile(number)
        if (target.exists()) target.delete()
        File(audioDir, "${formatNumber(number)}.mp3").delete()
        return latest.renameTo(target)
    }

    // ------------ 文本切割 ------------

    /** 列出 0txt 下可用于"切割/提取"的源文件：普通 txt 与 srt/ass/ssa 字幕 */
    fun listSourceFiles(): List<File> =
        txtDir.listFiles { _, name ->
            name.endsWith(".txt", true) ||
                    name.endsWith(".srt", true) ||
                    name.endsWith(".ass", true) ||
                    name.endsWith(".ssa", true)
        }?.sortedBy { it.name } ?: emptyList()

    // ------------ SRT 解析 ------------

    /** 一条 srt 字幕：序号、起止时间（毫秒）、文本行（一条内可能多行） */
    data class SrtSegment(
        val index: Int,
        val startMs: Long,
        val endMs: Long,
        val textLines: List<String>,
    )

    private val srtTimeRegex =
        Regex("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})")

    private fun toMs(h: String, m: String, s: String, ms: String): Long =
        h.toLong() * 3600_000 + m.toLong() * 60_000 + s.toLong() * 1000 +
                ms.padEnd(3, '0').toLong()

    /**
     * 去掉 srt/ass 文本里的样式标签，返回“可朗读”的纯文本：
     *  - ASS 覆盖串：{...}（如 {\an8}、{\b1}、{\c&H...}）
     *  - HTML 式尖括号标签：<font ...>、</font>、<i>、<b> 等
     * 同时压缩多余空白（含全角空格）。只动文本，不影响时间轴。
     */
    fun cleanSrtText(text: String): String {
        return text
            .replace(Regex("\\{[^}]*\\}"), "")   // 去 ASS 覆盖码
            .replace(Regex("<[^>]*>"), "")        // 去 HTML 样式标签
            .replace(Regex("[ \\t　]+"), " ")     // 压缩空白（含全角空格）
            .trim()
    }

    /** 字幕组署名 / 压制信息等“非对白”行特征；命中即视为应跳过的字段 */
    private val CREDIT_KEYWORDS = listOf(
        "字幕组", "字幕由", "仅供交流", "交流学习", "下载后", "时轴:",
        "校对:", "压制:", "翻译:", "交流使用", "保留追究", "学习 请于",
        "转载请", "禁止转载", "交流请"
    )

    /** 该行是否为字幕组署名/制作信息等非台词内容（提取/合成时跳过） */
    fun isCreditLine(text: String): Boolean {
        val t = text.lowercase()
        return CREDIT_KEYWORDS.any { t.contains(it.lowercase()) }
    }

    /**
     * 解析 .srt，返回所有字幕段（保留每段的起止时间与多行文本）。
     * 兼容 BOM、CRLF、时间分隔符为 , 或 . 的写法；无时间轴的块会被忽略。
     * 文本会先 [cleanSrtText] 去除样式标签，并跳过字幕组署名等非台词行。
     */
    fun parseSrt(file: File): List<SrtSegment> {
        val raw = file.readText().removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        val result = mutableListOf<SrtSegment>()
        var cur: SrtSegment? = null
        val buf = mutableListOf<String>()

        fun flush() {
            cur?.let { seg ->
                result.add(seg.copy(textLines = buf.filter { it.isNotBlank() }))
            }
            cur = null
            buf.clear()
        }

        for (rawLine in raw.split("\n")) {
            val line = rawLine.trim()
            val m = srtTimeRegex.find(line)
            if (m != null) {
                flush()
                val g = m.groupValues
                cur = SrtSegment(
                    index = result.size + 1,
                    startMs = toMs(g[1], g[2], g[3], g[4]),
                    endMs = toMs(g[5], g[6], g[7], g[8]),
                    textLines = emptyList()
                )
                continue
            }
            if (cur == null) continue
            if (line.isEmpty()) continue
            // 下一条的纯数字序号行：结束当前段
            if (line.matches(Regex("^\\d+$"))) {
                flush()
                continue
            }
            // 去样式标签；署名/压制信息等非台词行直接跳过
            val cleaned = cleanSrtText(line)
            if (cleaned.isNotEmpty() && !isCreditLine(cleaned)) buf.add(cleaned)
        }
        flush()
        return result.filter { it.textLines.isNotEmpty() }
    }

    // ------------ ASS / SSA 解析（转换为 SRT 段） ------------

    /**
     * ASS/SSA 的 `Dialogue:` 行字段（标准 10 字段布局）：
     *   Dialogue: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
     * Text 字段位于最后且本身可能含逗号（如 {\fad(400,600)}），
     * 因此必须按 `Format:` 行定位 Text 字段下标，把该字段及其后所有内容重新拼回文本，
     * 保留属于字幕文本的逗号。
     */
    fun parseAss(file: File): List<SrtSegment> {
        val raw = file.readText()
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n").replace("\r", "\n")
        val lines = raw.split("\n")
        // 定位 [Events] 段 Format 行里的 Text 字段下标
        val textFieldIndex = findAssTextFieldIndex(lines)

        val result = mutableListOf<SrtSegment>()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val body = line.substringAfter(":", "").trim()
            val fields = body.split(",")
            // 至少需要 Start(index=1)、End(index=2) 与 Text(textFieldIndex)
            if (fields.size <= textFieldIndex) continue

            val startMs = parseAssTimeMs(fields[1].trim()) ?: continue
            val endMs = parseAssTimeMs(fields[2].trim()) ?: endMsFromStart(startMs)

            val text = cleanAssText(
                fields.subList(textFieldIndex, fields.size).joinToString(",")
            )
            if (text.isBlank()) continue
            if (isCreditLine(text)) continue

            result.add(
                SrtSegment(
                    index = result.size + 1,
                    startMs = startMs,
                    endMs = endMs,
                    textLines = listOf(text)
                )
            )
        }
        return result
    }

    /** 找到 [Events] 段 `Format:` 行中 "Text" 字段的下标；找不到时回退标准布局 9。 */
    private fun findAssTextFieldIndex(lines: List<String>): Int {
        var inEvents = false
        for (raw in lines) {
            val l = raw.trim()
            if (l.equals("[Events]", ignoreCase = true)) {
                inEvents = true
                continue
            }
            // 遇到下一个括号标题，视为离开 [Events] 段
            if (l.startsWith("[") && l.endsWith("]")) {
                inEvents = false
                continue
            }
            if (inEvents && l.startsWith("Format:", ignoreCase = true)) {
                val names = l.substringAfter(":").split(",").map { it.trim() }
                val idx = names.indexOfFirst { it.equals("Text", ignoreCase = true) }
                if (idx >= 0) return idx
            }
        }
        return 9
    }

    /** 解析 ASS 时间 "H:MM:SS.cc"（厘秒）为毫秒；解析失败返回 null。 */
    private fun parseAssTimeMs(value: String): Long? {
        val parts = value.split(":")
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val secFraction = parts[2].toDoubleOrNull() ?: return null
        if (h < 0 || m < 0 || secFraction < 0) return null
        return ((h * 3600 + m * 60 + secFraction) * 1000).toLong()
    }

    /** End 缺失或非法时，兜底为 Start（时长 0，交由上层按段落处理）。 */
    private fun endMsFromStart(startMs: Long): Long = startMs

    /** 清理 ASS 文本：转义换行、去覆盖码/HTML 标签、还原 HTML 实体、压缩空白。 */
    private fun cleanAssText(value: String): String {
        return value
            .replace("\\N", " ")
            .replace("\\n", " ")
            .replace("\\h", " ")
            .replace(Regex("\\{[^}]*\\}"), "")
            .replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** srt 提取结果：生成的 txt 文件、字幕段、每个 txt 行对应的段下标（0 起） */
    data class SrtExtractResult(
        val txtFile: File,
        val segments: List<SrtSegment>,
        /** 与 txtFile 的非空行一一对应，值为 segments 的下标 */
        val lineSegIndex: List<Int>,
    )

    /**
     * 读取字幕（.srt 或 .ass/.ssa）：去掉序号与时间轴，提取每条文本（一条字幕内的多行保留为多行），
     * 按原文件名保存为同目录的 .txt（若已存在同名 txt 则加 _srt 后缀避免覆盖）。
     * ASS/SSA 会先解析为 SRT 段再走同样的后续处理。
     * @return 提取结果；未提取到文本时返回 null
     */
    fun extractSrtToTxtWithMap(file: File): SrtExtractResult? {
        ensureDirs()
        val segments = if (file.extension.equals("ass", true) || file.extension.equals("ssa", true)) {
            parseAss(file)
        } else {
            parseSrt(file)
        }
        if (segments.isEmpty()) return null
        val out = mutableListOf<String>()
        val lineSegIndex = mutableListOf<Int>()
        segments.forEachIndexed { si, seg ->
            seg.textLines.forEach { t ->
                out.add(t)
                lineSegIndex.add(si)
            }
        }
        if (out.isEmpty()) return null
        val base = file.name.substringBeforeLast('.')
        var target = File(txtDir, "$base.txt")
        if (target.exists()) target = File(txtDir, "${base}_srt.txt")
        target.writeText(out.joinToString("\n"))
        return SrtExtractResult(target, segments, lineSegIndex)
    }

    /** 兼容旧调用：只返回提取的行数（0 表示未提取到） */
    fun extractSrtToTxt(file: File): Int =
        extractSrtToTxtWithMap(file)?.lineSegIndex?.size ?: 0

    /**
     * 按行切割 txt，从 startNumber 开始编号递减，每行写为 {prefix}zimu/NNN.txt（默认发音人）。
     * @return 每个非空行对应的编号（顺序与文件里的非空行一致）
     */
    fun splitTxtToSubtitlesMapped(file: File, startNumber: Int): List<Int> {
        ensureDirs()
        val lines = file.readText()
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val numbers = mutableListOf<Int>()
        lines.forEachIndexed { i, text ->
            val n = startNumber - i
            if (n < 0) return@forEachIndexed
            saveLines(n, listOf(Line(null, text)))
            numbers.add(n)
        }
        return numbers
    }

    /** 兼容旧调用：只返回切出的行数 */
    fun splitTxtToSubtitles(file: File, startNumber: Int): Int =
        splitTxtToSubtitlesMapped(file, startNumber).size

    // ------------ 字幕记录文件（srt 段 ↔ txt 编号） ------------

    const val SRT_MAP_SUFFIX = ".zimumap.json"

    /** 记录文件里的一条：某段字幕 → 若干个 txt 编号（一段多行会切成多个编号） */
    data class SrtMapEntry(
        val srtIndex: Int,
        val startMs: Long,
        val endMs: Long,
        val numbers: List<Int>,
        val text: String,
    )

    /**
     * 字幕切割记录：把 srt 的每一段与切出来的 txt 编号绑定。
     * [folderPrefix] 必须记录，否则之后改了前缀就会找错 zimu / mp3 目录。
     */
    data class SrtMap(
        val srtName: String,
        val srtPath: String,
        val txtName: String,
        val folderPrefix: String,
        val startNumber: Int,
        val createdAt: String,
        val entries: List<SrtMapEntry>,
        /** 记录文件自身，load 时填充 */
        val file: File? = null,
    ) {
        val zimuDir: File get() = DubbingStore.subtitleDirOf(folderPrefix)
        val mp3Dir: File get() = DubbingStore.audioDirOf(folderPrefix)
    }

    /**
     * 由 srt 提取结果 + 切割结果生成记录并写入 0txt/{base}.zimumap.json。
     * @param lineNumbers splitTxtToSubtitlesMapped 的返回值（与 extract 的非空行一一对应）
     */
    fun buildAndSaveSrtMap(
        srtFile: File,
        extract: SrtExtractResult,
        lineNumbers: List<Int>,
        startNumber: Int,
        prefix: String = folderPrefix,
    ): File {
        ensureDirs()
        // 段下标 → 编号列表（按行顺序）
        val segNumbers = HashMap<Int, MutableList<Int>>()
        val count = minOf(extract.lineSegIndex.size, lineNumbers.size)
        for (i in 0 until count) {
            segNumbers.getOrPut(extract.lineSegIndex[i]) { mutableListOf() }.add(lineNumbers[i])
        }
        val entries = extract.segments.mapIndexed { si, seg ->
            SrtMapEntry(
                srtIndex = seg.index,
                startMs = seg.startMs,
                endMs = seg.endMs,
                numbers = segNumbers[si].orEmpty(),
                text = seg.textLines.joinToString(" ")
            )
        }
        val map = SrtMap(
            srtName = srtFile.name,
            srtPath = srtFile.absolutePath,
            txtName = extract.txtFile.name,
            folderPrefix = prefix,
            startNumber = startNumber,
            createdAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()),
            entries = entries
        )
        val base = srtFile.name.substringBeforeLast('.')
        // 同名直接覆盖，不再追加时间戳（避免同一 srt 反复切割后产生一堆带时间戳的垃圾文件）
        val out = File(txtDir, "$base-$prefix$SRT_MAP_SUFFIX")
        out.writeText(serializeSrtMap(map))
        return out
    }

    private fun serializeSrtMap(map: SrtMap): String {
        val arr = JSONArray()
        map.entries.forEach { e ->
            arr.put(JSONObject().apply {
                put("srtIndex", e.srtIndex)
                put("startMs", e.startMs)
                put("endMs", e.endMs)
                put("numbers", JSONArray().also { a -> e.numbers.forEach { a.put(it) } })
                put("text", e.text)
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("srtName", map.srtName)
            put("srtPath", map.srtPath)
            put("txtName", map.txtName)
            put("folderPrefix", map.folderPrefix)
            put("zimuDir", map.zimuDir.absolutePath)
            put("mp3Dir", map.mp3Dir.absolutePath)
            put("startNumber", map.startNumber)
            put("createdAt", map.createdAt)
            put("entries", arr)
        }.toString(2)
    }

    /** 列出 0txt 下所有字幕记录文件（按修改时间倒序，新的在前） */
    fun listSrtMaps(): List<File> =
        txtDir.listFiles { _, name -> name.endsWith(SRT_MAP_SUFFIX, true) }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    /** 读取字幕记录文件；解析失败返回 null */
    fun loadSrtMap(file: File): SrtMap? = runCatching {
        val o = JSONObject(file.readText())
        val arr = o.optJSONArray("entries") ?: JSONArray()
        val entries = (0 until arr.length()).map { i ->
            val e = arr.getJSONObject(i)
            val nums = e.optJSONArray("numbers") ?: JSONArray()
            SrtMapEntry(
                srtIndex = e.optInt("srtIndex", i + 1),
                startMs = e.optLong("startMs"),
                endMs = e.optLong("endMs"),
                numbers = (0 until nums.length()).map { nums.getInt(it) },
                text = e.optString("text")
            )
        }
        SrtMap(
            srtName = o.optString("srtName"),
            srtPath = o.optString("srtPath"),
            txtName = o.optString("txtName"),
            folderPrefix = o.optString("folderPrefix").ifBlank { "00" },
            startNumber = o.optInt("startNumber", 999),
            createdAt = o.optString("createdAt"),
            entries = entries,
            file = file
        )
    }.getOrNull()

    // ------------ 单行缓存（按行 id 存历史版本） ------------

    /** 每行最多保留的历史合成版本数 */
    const val MAX_LINE_CACHE_VERSIONS = 10

    /** 某行缓存目录：00mp3/NNN/row{id} */
    fun lineCacheDir(number: Int, rowId: Int): File =
        File(lineCacheRoot, "${formatNumber(number)}/row$rowId")

    fun lineCacheFile(number: Int, rowId: Int, version: Int): File =
        File(lineCacheDir(number, rowId), "v$version.wav")

    /** 该行列已有的历史版本号（升序），空列表表示无缓存 */
    fun lineCacheVersions(number: Int, rowId: Int): List<Int> {
        val dir = lineCacheDir(number, rowId)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { _, name -> name.endsWith(".wav") }
            ?.mapNotNull { it.name.substringBefore('.').removePrefix("v").toIntOrNull() }
            ?.sorted() ?: emptyList()
    }

    /** 最新一版版本号；无缓存返回 null */
    fun lineLatestVersion(number: Int, rowId: Int): Int? =
        lineCacheVersions(number, rowId).lastOrNull()

    /** 指定版本的缓存文件，不存在返回 null */
    fun lineCacheFileByVersion(number: Int, rowId: Int, version: Int): File? {
        val f = lineCacheFile(number, rowId, version)
        return if (f.exists()) f else null
    }

    /**
     * 把合成好的 wav [srcFile] 作为该行最新一版缓存存入（版本号递增）。
     * 超过 [MAX_LINE_CACHE_VERSIONS] 时删除最旧的版本。返回新版本号。
     */
    fun addLineCacheVersion(number: Int, rowId: Int, srcFile: File): Int {
        val next = (lineLatestVersion(number, rowId) ?: -1) + 1
        val target = lineCacheFile(number, rowId, next)
        target.parentFile?.mkdirs()
        srcFile.copyTo(target, overwrite = true)
        val all = lineCacheVersions(number, rowId)
        if (all.size > MAX_LINE_CACHE_VERSIONS) {
            all.take(all.size - MAX_LINE_CACHE_VERSIONS).forEach {
                lineCacheFile(number, rowId, it).delete()
            }
        }
        return next
    }

    /**
     * 读取 wav 文件的 PCM 数据（去除头部）与采样率。
     * 支持标准 RIFF/WAVE，自动定位 data 块；找不到 data 块返回空数组。
     */
    fun readWavPcm(file: File): Pair<ByteArray, Int> {
        val bytes = file.readBytes()
        if (bytes.size < 12 || bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) != "RIFF")
            return ByteArray(0) to 16000
        var pos = 12
        var sampleRate = 16000
        var dataOffset = -1
        var dataSize = 0
        while (pos + 8 <= bytes.size) {
            val id = bytes.copyOfRange(pos, pos + 4).toString(Charsets.US_ASCII)
            val size = bytes[pos + 4].toInt() and 0xFF or
                    ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                    ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
                    ((bytes[pos + 7].toInt() and 0xFF) shl 24)
            when (id) {
                "fmt " -> {
                    sampleRate = bytes[pos + 8 + 4].toInt() and 0xFF or
                            ((bytes[pos + 8 + 5].toInt() and 0xFF) shl 8) or
                            ((bytes[pos + 8 + 6].toInt() and 0xFF) shl 16) or
                            ((bytes[pos + 8 + 7].toInt() and 0xFF) shl 24)
                }
                "data" -> {
                    dataOffset = pos + 8
                    dataSize = size
                }
            }
            pos += 8 + size + (size and 1)
        }
        val pcm = if (dataOffset >= 0)
            bytes.copyOfRange(dataOffset, (dataOffset + dataSize).coerceAtMost(bytes.size))
        else ByteArray(0)
        return pcm to sampleRate
    }

    // ------------ WAV 写入 ------------

    /** 把 16bit 单声道 PCM 写为 wav 文件 */
    fun writeWav(file: File, pcm: ByteArray, sampleRate: Int) {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { fos ->
            fos.write(
                AudioUtils.createWavHeader(
                    sampleRate = sampleRate,
                    numChannels = 1,
                    bitsPerSample = 16,
                    dataSize = pcm.size
                )
            )
            fos.write(pcm)
        }
    }
}
