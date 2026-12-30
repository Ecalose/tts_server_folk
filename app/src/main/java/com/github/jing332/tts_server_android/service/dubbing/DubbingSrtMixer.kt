package com.github.jing332.tts_server_android.service.dubbing

import com.github.jing332.common.audio.AudioUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 按字幕记录文件合成整条「字幕配音」wav。
 *
 * 流程：读取记录 → 逐段找对应编号的 txt / wav（wav 缺失则现场合成）→
 * 按 srt 里的开始时间把每段音频写到总时间轴的对应字节位置 → 重叠部分做混音叠加。
 *
 * 时长对齐两种模式（AppConfig.isDubbingSrtSpeedAlign）：
 * - 自然溢出：配音比字幕时长长就直接溢出，与后一段重叠处混音；
 * - 调速对齐：超出本段时间槽时做保持音高的变速压缩（最多 2 倍速），塞进槽内。
 */
object DubbingSrtMixer {

    /** 合成过程中的进度回调数据 */
    data class Progress(
        val done: Int,
        val total: Int,
        val number: Int?,
        val message: String,
    )

    /** 合成结果统计 */
    data class MixResult(
        val outFile: File?,
        /** 实际写入时间轴的段数 */
        val used: Int,
        /** 因 txt 缺失（歌曲段等）跳过的段数 */
        val skipped: Int,
        /** 现场补合成的编号数 */
        val synthesized: Int,
        /** 合成失败被跳过的编号数 */
        val failed: Int,
        /** 被调速压缩的段数 */
        val stretched: Int,
        val error: String?,
    )

    /** 单段准备结果：该段的开始时间与要写入的音频文件（可能多个，按编号顺序） */
    private data class Prepared(
        val startMs: Long,
        val numbers: List<Int>,
        val files: List<File>,
    )

    /** 最大提速倍率：超过这个倍率就不再压，允许溢出（避免语速快到听不清） */
    private const val MAX_SPEED_UP = 2.0f

    /**
     * @param map 字幕记录（目录一律按记录里的 folderPrefix 取，不受当前前缀影响）
     * @param speedAlign true=调速对齐；false=自然溢出
     * @param onProgress 进度回调（IO 线程）
     * @param isCancelled 返回 true 时中止
     */
    suspend fun mix(
        map: DubbingStore.SrtMap,
        speedAlign: Boolean,
        onProgress: (Progress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): MixResult = withContext(Dispatchers.IO) {
        val prefix = map.folderPrefix
        val entries = map.entries.filter { it.numbers.isNotEmpty() }.sortedBy { it.startMs }
        if (entries.isEmpty()) {
            return@withContext MixResult(null, 0, 0, 0, 0, 0, "记录文件里没有可用的字幕段")
        }

        // ---- 第一遍：确认每段可用的音频（缺 wav 就现场合成） ----
        val prepared = mutableListOf<Prepared>()
        var skipped = 0
        var synthesized = 0
        var failed = 0

        entries.forEachIndexed { idx, e ->
            if (isCancelled()) return@forEachIndexed
            val files = mutableListOf<File>()
            for (n in e.numbers) {
                // txt 不存在 → 这段大概率是歌曲/无需配音，跳过
                if (!DubbingStore.subtitleFileOf(prefix, n).exists()) continue
                val wav = DubbingStore.wavFileOf(prefix, n)
                if (wav.exists() && wav.length() > 44) {
                    files.add(wav)
                    continue
                }
                val lines = DubbingStore.loadLinesOf(prefix, n)
                if (lines.isEmpty()) continue
                // 无标签的台词沿用「数字更大方向最近有标签的」发音人（最多向前 40 个 txt），
                // 找不到则保持 null（旁白/默认），与编辑器点「修改/新建」时的默认标签逻辑一致。
                val inherit = DubbingStore.findForwardTag(prefix, n, 40)
                val effectiveLines = lines.map {
                    it.copy(tag = if (it.tag.isNullOrBlank()) inherit else it.tag)
                }
                onProgress(
                    Progress(idx, entries.size, n, "合成 ${DubbingStore.formatNumber(n)}")
                )
                val err = DubbingSynthesizer.synthesizeToFile(effectiveLines, wav)
                if (err != null || !wav.exists()) {
                    // 合成出错就跳过这个编号，继续下一个
                    failed++
                    continue
                }
                synthesized++
                files.add(wav)
            }
            if (files.isEmpty()) {
                skipped++
            } else {
                prepared.add(Prepared(e.startMs, e.numbers, files))
            }
            onProgress(
                Progress(idx + 1, entries.size, null, "准备 ${idx + 1}/${entries.size}")
            )
        }

        if (isCancelled()) return@withContext MixResult(null, 0, skipped, synthesized, failed, 0, "已取消")
        if (prepared.isEmpty())
            return@withContext MixResult(null, 0, skipped, synthesized, failed, 0, "没有可用音频")

        // ---- 第二遍：按时间轴混音写出 ----
        val targetRate = prepared.firstNotNullOfOrNull { p ->
            p.files.firstNotNullOfOrNull { f ->
                DubbingStore.readWavPcm(f).let { if (it.first.isEmpty()) null else it.second }
            }
        } ?: return@withContext MixResult(null, 0, skipped, synthesized, failed, 0, "读取音频失败")

        DubbingStore.srtDubDir.mkdirs()
        val base = map.srtName.substringBeforeLast('.').ifBlank { "字幕" }
        // 同名直接覆盖，不再追加时间戳（反复导出同一 srt 不再产生一堆带时间戳的音频）
        val outFile = File(DubbingStore.srtDubDir, "${base}_字幕配音.wav")

        var used = 0
        var stretched = 0
        var dataBytes = 0L
        val errorMsg: String? = runCatching {
            RandomAccessFile(outFile, "rw").use { raf ->
                raf.setLength(0)
                raf.write(ByteArray(44))   // 先占位 wav 头，最后回填

                prepared.forEachIndexed { i, p ->
                    if (isCancelled()) return@forEachIndexed
                    onProgress(
                        Progress(i + 1, prepared.size, p.numbers.firstOrNull(), "混音 ${i + 1}/${prepared.size}")
                    )

                    // 该段的音频：多个编号按顺序直接拼接（同一条字幕拆成多行的情况）
                    var pcm = ByteArray(0)
                    for (f in p.files) {
                        val (raw, rate) = DubbingStore.readWavPcm(f)
                        if (raw.isEmpty()) continue
                        pcm += if (rate == targetRate) raw else resample(raw, rate, targetRate)
                    }
                    if (pcm.isEmpty()) return@forEachIndexed

                    // 调速对齐：超出到下一段开始时间的槽位就压缩
                    if (speedAlign && i < prepared.lastIndex) {
                        val slotMs = prepared[i + 1].startMs - p.startMs
                        if (slotMs > 0) {
                            val durMs = pcm.size * 1000L / (targetRate * 2L)
                            if (durMs > slotMs) {
                                val ratio = max(slotMs.toFloat() / durMs, 1f / MAX_SPEED_UP)
                                pcm = timeStretch(pcm, ratio)
                                stretched++
                            }
                        }
                    }

                    val offset = (p.startMs * targetRate / 1000L) * 2L
                    dataBytes = mixInto(raf, offset, pcm, dataBytes)
                    used++
                }
            }
            null
        }.getOrElse { "写入失败: ${it.message}" }

        if (errorMsg != null) return@withContext MixResult(null, used, skipped, synthesized, failed, stretched, errorMsg)

        runCatching {
            RandomAccessFile(outFile, "rw").use { raf ->
                raf.seek(0)
                raf.write(
                    AudioUtils.createWavHeader(
                        sampleRate = targetRate,
                        numChannels = 1,
                        bitsPerSample = 16,
                        dataSize = dataBytes.toInt()
                    )
                )
            }
        }.onFailure {
            return@withContext MixResult(null, used, skipped, synthesized, failed, stretched, "写入头失败: ${it.message}")
        }

        MixResult(outFile, used, skipped, synthesized, failed, stretched, null)
    }

    // ---------------- 音频处理 ----------------

    /**
     * 把 [pcm] 混入 [raf] 的 44+[offset] 处：
     * 已有数据的区域按样本相加并限幅，空洞补 0，返回新的数据总长度。
     * 段按开始时间升序处理，所以 offset 只会向后走。
     */
    private fun mixInto(raf: RandomAccessFile, offset: Long, pcm: ByteArray, curLen: Long): Long {
        val headerLen = 44L
        var length = curLen
        // 与上一段之间有空档 → 补静音
        if (offset > length) {
            raf.seek(headerLen + length)
            var gap = offset - length
            val zero = ByteArray(8192)
            while (gap > 0) {
                val n = min(gap, zero.size.toLong()).toInt()
                raf.write(zero, 0, n)
                gap -= n
            }
            length = offset
        }

        // 与已有数据重叠的部分 → 读出来相加
        val overlap = min(pcm.size.toLong(), length - offset).toInt()
        if (overlap > 0) {
            val old = ByteArray(overlap)
            raf.seek(headerLen + offset)
            raf.readFully(old)
            var i = 0
            while (i + 1 < overlap) {
                val a = ((old[i + 1].toInt() shl 8) or (old[i].toInt() and 0xFF)).toShort().toInt()
                val b = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                val s = (a + b).coerceIn(-32768, 32767)
                old[i] = (s and 0xFF).toByte()
                old[i + 1] = ((s shr 8) and 0xFF).toByte()
                i += 2
            }
            raf.seek(headerLen + offset)
            raf.write(old)
        }

        // 剩余部分直接写
        if (pcm.size > overlap) {
            raf.seek(headerLen + offset + overlap)
            raf.write(pcm, overlap, pcm.size - overlap)
        }
        return max(length, offset + pcm.size)
    }

    private fun toShorts(pcm: ByteArray): ShortArray {
        val out = ShortArray(pcm.size / 2)
        var i = 0
        while (i < out.size) {
            out[i] = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort()
            i++
        }
        return out
    }

    private fun toBytes(data: ShortArray): ByteArray {
        val out = ByteArray(data.size * 2)
        var i = 0
        while (i < data.size) {
            val v = data[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            i++
        }
        return out
    }

    /** 线性插值重采样（16bit 单声道） */
    private fun resample(pcm: ByteArray, from: Int, to: Int): ByteArray {
        if (from == to || from <= 0 || to <= 0) return pcm
        val src = toShorts(pcm)
        if (src.isEmpty()) return pcm
        val outLen = (src.size.toLong() * to / from).toInt().coerceAtLeast(1)
        val dst = ShortArray(outLen)
        val step = src.size.toDouble() / outLen
        for (i in 0 until outLen) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, src.size - 1)
            val i1 = (i0 + 1).coerceAtMost(src.size - 1)
            val t = pos - i0
            dst[i] = (src[i0] * (1 - t) + src[i1] * t).roundToInt()
                .coerceIn(-32768, 32767).toShort()
        }
        return toBytes(dst)
    }

    /**
     * 保持音高的变速（重叠相加 OLA）。
     * [ratio] = 输出时长 / 输入时长，小于 1 表示加速变短。
     */
    private fun timeStretch(pcm: ByteArray, ratio: Float): ByteArray {
        if (ratio >= 0.999f) return pcm
        val src = toShorts(pcm)
        if (src.size < 1024) return pcm

        // 40ms 左右一帧，50% 合成重叠；汉宁窗 50% 重叠相加后增益恒定，无需归一化
        var frame = 1024
        while (frame * 4 < src.size && frame < 4096) frame *= 2
        val hs = frame / 2                                   // 合成步长
        val ha = (hs / ratio).roundToInt().coerceAtLeast(1)  // 分析步长

        val win = FloatArray(frame) { 0.5f - 0.5f * cos(2.0 * PI * it / (frame - 1)).toFloat() }
        val outLen = ((src.size * ratio).toInt() + frame).coerceAtLeast(frame)
        val acc = FloatArray(outLen)

        var ai = 0
        var si = 0
        while (ai + frame <= src.size && si + frame <= outLen) {
            for (k in 0 until frame) acc[si + k] += src[ai + k] * win[k]
            ai += ha
            si += hs
        }
        val realLen = min(si + frame, outLen)
        val dst = ShortArray(realLen)
        for (i in 0 until realLen) dst[i] = acc[i].roundToInt().coerceIn(-32768, 32767).toShort()
        return toBytes(dst)
    }
}
