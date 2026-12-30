package com.github.jing332.tts_server_android.service.dubbing

import android.content.Context
import com.drake.net.utils.withMain
import com.github.jing332.common.utils.StringUtils
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.tts.ConfigType
import com.github.jing332.tts.MixSynthesizer
import com.github.jing332.tts.SynthesizerConfig
import com.github.jing332.tts.SynthesizerContext
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.ITextProcessor
import com.github.jing332.tts.synthesizer.SynthesisCallback
import com.github.jing332.tts.synthesizer.SystemParams
import com.github.jing332.tts.synthesizer.TextSegment
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.jing332.database.dbm
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/**
 * 配音合成：逐行按各自发音人合成，文本用中文双引号括起来，
 * 拼接所有行的 PCM 后写为一个 wav 文件。
 */
object DubbingSynthesizer {
    private val logger = KotlinLogging.logger("DubbingSynthesizer")

    // 串行锁：试听与正式合成共用同一个 synthesizer 实例，避免并发 init/synthesize 互相干扰
    private val synthLock = Mutex()

    /**
     * 单行语速覆盖值（最终语速）。非 null 时覆盖配置里的语速，用于文本前缀 <<x.xx>> 标记。
     * 仅在 synthLock 内、单次 synthesize 前后临时设置并恢复。
     *
     * 注：音量标记 <<vx.xx>> 不走这里，而是在拿到 PCM 后直接做增益（见 [applyGain]），
     * 因此改音量不需要重新 init synthesizer。
     */
    private var speedOverride: Float? = null

    /**
     * 有效的全局语速：配置里 0 表示"跟随默认 1.0"，计算倍率时必须先归一到 1.0，
     * 否则 0 × 倍率 = 0，下游再把 0 当作默认 1.0，导致 <<x.xx>> 标记完全失效。
     */
    private val effectiveGlobalSpeed: Float
        get() = SysTtsConfig.audioParamsSpeed.takeIf { it > 0f } ?: 1f

    /** 行首标记解析结果 */
    private data class LineMarkers(
        /** 去掉所有标记后的纯净文本 */
        val text: String,
        /** 语速倍率，无标记为 null */
        val speed: Float? = null,
        /** 音量倍率，无标记为 null */
        val volume: Float? = null,
    )

    /**
     * 行首标记正则：
     * - `<<1.15>>`  纯数字 → 语速倍率（兼容旧写法）
     * - `<<v0.80>>` v 前缀 → 音量倍率（大小写均可）
     */
    private val MARKER_REGEX = Regex("^<<\\s*([vV])?\\s*([0-9]+(?:\\.[0-9]+)?)\\s*>>")

    /** 音量倍率允许范围：超过 4 倍基本只剩削波噪音，没有实用价值 */
    private val VOLUME_RANGE = 0.1f..4.0f

    /** 语速倍率允许范围 */
    private val SPEED_RANGE = 0.01f..9.99f

    /**
     * 解析文本开头连续的标记，支持任意顺序组合，例如：
     * `<<1.15>><<v0.8>>台词` 或 `<<v0.8>><<1.15>>台词`。
     * 数值越界的标记视为普通文本，不再继续剥离。
     */
    private fun parseMarkers(raw: String): LineMarkers {
        var rest = raw
        var speed: Float? = null
        var volume: Float? = null
        while (true) {
            val m = MARKER_REGEX.find(rest) ?: break
            val value = m.groupValues[2].toFloatOrNull() ?: break
            val isVolume = m.groupValues[1].isNotEmpty()
            val valid = if (isVolume) value in VOLUME_RANGE else value in SPEED_RANGE
            if (!valid) break
            if (isVolume) volume = value else speed = value
            rest = rest.removePrefix(m.value)
        }
        return LineMarkers(rest, speed, volume)
    }

    /**
     * 对 16bit 小端 PCM 应用音量增益，硬限幅防止整数溢出回绕。
     *
     * 配音链路拿到的是裸 PCM 且自己写 wav，直接在这里做增益比交给引擎可靠：
     * 本地引擎的 KEY_PARAM_VOLUME 只支持 0~1 的衰减，无法放大；
     * 各插件引擎对 volume 的语义也不统一。
     */
    private fun applyGain(pcm: ByteArray, gain: Float): ByteArray {
        if (gain == 1f || pcm.isEmpty()) return pcm
        val sampleCount = pcm.size / 2
        val out = ByteArray(pcm.size)
        var clipped = 0
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt() // 保留符号位，shl 后即为有符号样本
            val sample = (hi shl 8) or lo
            val scaled = (sample * gain).roundToInt()
            val clamped = scaled.coerceIn(-32768, 32767)
            if (scaled != clamped) clipped++
            out[i * 2] = (clamped and 0xFF).toByte()
            out[i * 2 + 1] = ((clamped shr 8) and 0xFF).toByte()
        }
        // 分块回调理论上可能切出奇数字节，尾字节原样保留，避免拼接后错位
        if (pcm.size % 2 != 0) out[pcm.size - 1] = pcm[pcm.size - 1]
        if (sampleCount > 0 && clipped * 100 / sampleCount >= 1) {
            logger.warn { "音量增益 $gain 导致 ${clipped * 100 / sampleCount}% 采样点削波，音频可能失真" }
        }
        return out
    }

    private val synthesizer by lazy {
        MixSynthesizer(
            SynthesizerContext(
                androidContext = appCtx,
                logger = logger,
                cfg = SynthesizerConfig(
                    requestTimeout = { SysTtsConfig.requestTimeout.toLong() },
                    maxRetryTimes = { SysTtsConfig.maxRetryCount },
                    // 悬浮窗配音必须拿到 PCM 数据保存文件，禁用直接播放/BGM
                    streamPlayEnabled = { false },
                    bgmEnabled = { false },
                    audioParams = {
                        AudioParams(
                            speed = speedOverride ?: effectiveGlobalSpeed,
                            volume = SysTtsConfig.audioParamsVolume,
                            pitch = SysTtsConfig.audioParamsPitch
                        )
                    },
                )
            )
        ).apply {
            // 关键：用配音专用文本处理器替换默认的随机处理器，
            // 否则 forceConfigId 会被默认的 TextProcessor 丢弃、导致随机选音。
            textProcessor = dubbingTextProcessor
        }
    }

    /**
     * 配音专用文本处理器：严格按传入的 forceConfig（由标签定位到的配置）合成，
     * 不做随机、不加载朗读规则引擎，确保同一个标签永远对应同一个发音人。
     */
    private val dubbingTextProcessor = object : ITextProcessor {
        private var configs: Map<Long, TtsConfiguration> = mapOf()

        override fun init(
            context: Context,
            configs: Map<Long, TtsConfiguration>,
        ): Result<Unit, TextProcessorError> {
            this.configs = configs
            return Ok(Unit)
        }

        override fun process(
            text: String,
            forceConfig: TtsConfiguration?,
        ): Result<List<TextSegment>, TextProcessorError> {
            // 指定了配置（标签定位成功）→ 严格使用该配置，不随机
            val cfg = forceConfig ?: configs.values.firstOrNull()
                ?: return Err(
                    TextProcessorError.MissingConfig(
                        ConfigType.SINGLE_VOICE,
                        "无可用发音人配置"
                    )
                )
            return Ok(
                StringUtils.splitSentences(text).map {
                    TextSegment(text = it, tts = cfg)
                }
            )
        }
    }

    /**
     * 把标签解析为当前数据库里的配置 id。
     * 优先按真正的标签 speechRule.tag 匹配（标签稳定、不随 id 变化，即使配置重建也能定位）；
     * 找不到再按 displayName 兜底（兼容无标签配置）；最后兼容旧版数字 id。
     * 找不到返回 null（使用默认发音人）。
     */
    private fun resolveConfigId(tag: String?): Long? {
        if (tag.isNullOrBlank()) return null
        val all = dbm.systemTtsV2.getAllGroupWithTts().flatMap { it.list }
        // 1) 按真正的标签 speechRule.tag 定位
        all.firstOrNull { (it.config as? TtsConfigurationDTO)?.speechRule?.tag == tag }?.id?.let { return it }
        // 2) 兜底：按 displayName 匹配（用于没有 speechRule.tag 的配置）
        all.firstOrNull { it.displayName == tag }?.id?.let { return it }
        // 3) 兼容旧版：前缀是数字 id
        tag.toLongOrNull()?.let { id -> all.firstOrNull { it.id == id }?.id?.let { return it } }
        return null
    }

    /**
     * 合成多行台词到 [outFile] (wav)。
     * @return null 表示成功，否则返回错误信息
     */
    suspend fun synthesizeToFile(lines: List<DubbingStore.Line>, outFile: File): String? =
        synthLock.withLock {
            withContext(Dispatchers.IO) {
            val validLines = lines.filter { it.text.isNotBlank() }
            if (validLines.isEmpty()) return@withContext "台词为空"

            val pcmStream = ByteArrayOutputStream()
            var sampleRate = 16000
            var errorMsg: String? = null
            // 记录上一次 init 时使用的语速覆盖值；语速变化时才重新 init，
            // 否则沿用上次的配置（init 会把全局语速固化进每个发音人配置）
            var lastInitSpeed: Float? = "first".hashCode().toFloat()

            for ((index, line) in validLines.withIndex()) {
                var lineHasAudio = false
                val markers = parseMarkers(line.text)
                speedOverride = markers.speed?.let { effectiveGlobalSpeed * it }
                if (speedOverride != lastInitSpeed) {
                    synthesizer.init()
                    lastInitSpeed = speedOverride
                }
                // 逐块应用增益：多行共用一个 pcmStream，各行倍率不同，不能等拼完再统一处理
                val gain = markers.volume ?: 1f
                try {
                val text = "“${markers.text.trim()}”"
                // 用标签定位发音人（稳定），不再依赖会变化的 id
                val configId = resolveConfigId(line.tag)
                val result = synthesizer.synthesize(
                    params = SystemParams(
                        text = text,
                        requestTimeout = SysTtsConfig.requestTimeout.toLong()
                    ),
                    forceConfigId = configId,
                    callback = object : SynthesisCallback {
                        override fun onSynthesizeStart(rate: Int) {
                            sampleRate = rate
                        }

                        override fun onSynthesizeAvailable(audio: ByteArray) {
                            lineHasAudio = true
                            pcmStream.write(applyGain(audio, gain))
                        }
                    }
                )
                result.onFailure {
                    errorMsg = "合成失败: $it"
                }
                if (errorMsg != null) break
                if (!lineHasAudio) {
                    errorMsg = "未获取到音频（发音人配置可能不可用）"
                    break
                }
                // 多行之间插入 0.5 秒静音，便于后期切割
                // 16bit 单声道：0.5s 字节数 = sampleRate * 0.5 * 2 = sampleRate（取偶数对齐）
                if (index < validLines.size - 1) {
                    pcmStream.write(ByteArray((sampleRate / 2) * 2))
                }
                } finally {
                    // 单行合成结束保持 speedOverride，直到下一行按需要重新 init
                }
            }

            speedOverride = null
            runCatching { withMain { synthesizer.destroy() } }

            if (errorMsg != null) return@withContext errorMsg

            val pcm = pcmStream.toByteArray()
            if (pcm.isEmpty()) return@withContext "合成结果为空"

            runCatching {
                DubbingStore.writeWav(outFile, pcm, sampleRate)
                // 删除同编号旧 mp3，避免新旧并存
                File(
                    outFile.parentFile,
                    outFile.nameWithoutExtension + ".mp3"
                ).delete()
            }.onFailure {
                return@withContext "写入文件失败: ${it.message}"
            }

            null
            }
        }

    /**
     * 试听单个配置：用 [configId] 定位发音人，合成 [text]（配置列表里的试听文本），
     * 写入 [outFile] (wav)。返回 null 表示成功，否则返回错误信息。
     */
    suspend fun auditionToFile(configId: Long, text: String, outFile: File): String? =
        synthLock.withLock {
            withContext(Dispatchers.IO) {
                if (text.isBlank()) return@withContext "试听文本为空"

                synthesizer.init()
                val pcmStream = ByteArrayOutputStream()
                var sampleRate = 16000
                var errorMsg: String? = null
                val result = synthesizer.synthesize(
                    params = SystemParams(
                        text = text,
                        requestTimeout = SysTtsConfig.requestTimeout.toLong()
                    ),
                    forceConfigId = configId,
                    callback = object : SynthesisCallback {
                        override fun onSynthesizeStart(rate: Int) {
                            sampleRate = rate
                        }

                        override fun onSynthesizeAvailable(audio: ByteArray) {
                            pcmStream.write(audio)
                        }
                    }
                )
                result.onFailure { errorMsg = "试听合成失败: $it" }

                runCatching { withMain { synthesizer.destroy() } }

                if (errorMsg != null) return@withContext errorMsg

                val pcm = pcmStream.toByteArray()
                if (pcm.isEmpty()) return@withContext "试听未获取到音频"
                runCatching {
                    DubbingStore.writeWav(outFile, pcm, sampleRate)
                }.onFailure {
                    return@withContext "写入试听文件失败: ${it.message}"
                }
                null
            }
        }

    // ---- 单行合成 / 多文件拼接 ----

    /** 合成单行台词到 [outFile]（wav），文本按配音规则加引号包裹 */
    suspend fun synthesizeLine(line: DubbingStore.Line, outFile: File): String? =
        synthLock.withLock {
            withContext(Dispatchers.IO) {
                if (line.text.isBlank()) return@withContext "文本为空"
                val markers = parseMarkers(line.text)
                speedOverride = markers.speed?.let { effectiveGlobalSpeed * it }
                val gain = markers.volume ?: 1f
                synthesizer.init()
                try {
                val pcmStream = ByteArrayOutputStream()
                var sampleRate = 16000
                var errorMsg: String? = null
                val text = "“${markers.text.trim()}”"
                val configId = resolveConfigId(line.tag)
                val result = synthesizer.synthesize(
                    params = SystemParams(
                        text = text,
                        requestTimeout = SysTtsConfig.requestTimeout.toLong()
                    ),
                    forceConfigId = configId,
                    callback = object : SynthesisCallback {
                        override fun onSynthesizeStart(rate: Int) {
                            sampleRate = rate
                        }

                        override fun onSynthesizeAvailable(audio: ByteArray) {
                            pcmStream.write(applyGain(audio, gain))
                        }
                    }
                )
                result.onFailure { errorMsg = "合成失败: $it" }
                runCatching { withMain { synthesizer.destroy() } }
                if (errorMsg != null) return@withContext errorMsg
                val pcm = pcmStream.toByteArray()
                if (pcm.isEmpty()) return@withContext "合成结果为空"
                runCatching {
                    DubbingStore.writeWav(outFile, pcm, sampleRate)
                }.onFailure {
                    return@withContext "写入文件失败: ${it.message}"
                }
                null
                } finally {
                    speedOverride = null
                }
            }
        }

    /**
     * 把多个已合成的 wav [files] 按序拼接为一个 wav 写入 [outFile]，
     * 行与行之间插入 0.5 秒静音（与正式合成一致）。采样率取首个文件。
     */
    suspend fun concatenateWavs(files: List<File>, outFile: File): String? =
        withContext(Dispatchers.IO) {
            if (files.isEmpty()) return@withContext "无音频"
            val pcms = files.map { DubbingStore.readWavPcm(it) }
            val sampleRate = pcms.first().second
            val out = ByteArrayOutputStream()
            pcms.forEachIndexed { i, (pcm, _) ->
                out.write(pcm)
                if (i < pcms.lastIndex) out.write(ByteArray((sampleRate / 2) * 2))
            }
            val pcm = out.toByteArray()
            if (pcm.isEmpty()) return@withContext "拼接结果为空"
            runCatching {
                DubbingStore.writeWav(outFile, pcm, sampleRate)
                File(outFile.parentFile, outFile.nameWithoutExtension + ".mp3").delete()
            }.onFailure {
                return@withContext "写入文件失败: ${it.message}"
            }
            null
        }
}
