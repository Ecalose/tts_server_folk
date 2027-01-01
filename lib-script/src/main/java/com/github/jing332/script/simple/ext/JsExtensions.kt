package com.github.jing332.script.simple.ext

import android.content.Context
import cn.hutool.core.lang.UUID
import com.github.jing332.common.audio.AudioDecoder
import com.github.jing332.common.utils.FileUtils
import com.github.jing332.common.utils.ScriptDataDir
import com.github.jing332.common.utils.TextFileCache
import com.github.jing332.script.annotation.ScriptInterface
import java.io.File
import java.io.InputStream

@Suppress("unused")
open class JsExtensions(open val context: Context, open val engineId: String = "") :
    JsNet(engineId),
    JsCrypto,
    JsUserInterface {

    @Suppress("MemberVisibilityCanBePrivate")
    @ScriptInterface
    fun getAudioSampleRate(audio: ByteArray): Int {
        return AudioDecoder.getSampleRateAndMime(audio).first
    }

    @ScriptInterface
    fun getAudioSampleRate(ins: InputStream): Int {
        return getAudioSampleRate(ins.readBytes())
    }

    /* Str转ByteArray */
    @ScriptInterface
    fun strToBytes(str: String): ByteArray {
        return str.toByteArray(charset("UTF-8"))
    }

    @ScriptInterface
    fun strToBytes(str: String, charset: String): ByteArray {
        return str.toByteArray(charset(charset))
    }

    @ScriptInterface
            /* ByteArray转Str */
    fun bytesToStr(bytes: ByteArray): String {
        return String(bytes, charset("UTF-8"))
    }

    @ScriptInterface
    fun bytesToStr(bytes: ByteArray, charset: String): String {
        return String(bytes, charset(charset))
    }

    //****************文件操作******************//
    /** 新的数据根：<externalFilesDir>/chajian/<engineId>（免存储权限）。 */
    private fun newBaseDir(): File = File(scriptBaseDir(context), engineId)

    /** 旧根（只读回退）：/storage/emulated/0/Download/chajian/<engineId>；不存在/不可读时为 null。 */
    private fun legacyBaseDirOrNull(): File? =
        ScriptDataDir.legacyEngineDir(engineId).takeIf { it.isDirectory }

    /**
     * 获取本地文件
     * @param path 相对路径
     * @return File
     */
    @ScriptInterface
    fun getFile(path: String): File {
        // 插件文件根目录：应用专属外部目录 <externalFilesDir>/chajian/<engineId>（免存储权限）。
        // 原为 /storage/emulated/0/Download/chajian/<engineId>，Android 11+ 没有 MANAGE_EXTERNAL_STORAGE 会 EACCES。
        val base = newBaseDir()
        if (!FileUtils.exists(base.absolutePath)) base.mkdirs()
        return ScriptDataDir.resolve(base, path)
    }

    /** 读目标：新目录没有就回退旧目录（兼容升级前 / 外部工具写到旧目录的 data.json、../xiaoshuo）。 */
    private fun getReadFile(path: String): File =
        ScriptDataDir.resolveRead(newBaseDir(), legacyBaseDirOrNull(), path)

    /**
     * 读Bytes文件
     */
    @ScriptInterface
    fun readFile(path: String): ByteArray? {
        val file = getReadFile(path)
        if (file.exists()) {
            return file.readBytes()
        }
        return null
    }

    /**
     * 读取文本文件
     */
    @ScriptInterface
    fun readTxtFile(path: String): String {
        val file = getReadFile(path)
        if (!file.exists()) return ""
        textFileCache.get(file)?.let { return it }
        val text = String(file.readBytes(), charset(charsetDetect(file)))
        textFileCache.put(file, text)
        return text
    }

    /**
     * 获取文件编码
     */
    @ScriptInterface
    fun charsetDetect(f: File): String = FileUtils.getFileCharsetSimple(f)

    @ScriptInterface
    fun readTxtFile(path: String, charsetName: String): String {
        val file = getReadFile(path)
        if (file.exists()) {
            return String(file.readBytes(), charset(charsetName))
        }
        return ""
    }

    @JvmOverloads
    @ScriptInterface
    fun writeTxtFile(path: String, text: String, charset: String = "UTF-8") {
        // 规则会写 ../xiaoshuo/{书名}/{章节}.json 这类多级相对路径，父目录不存在时
        // File.writeText 直接抛 FileNotFoundException，脚本 catch 吞掉 → 缓存永远存不上。
        val file = getFile(path)
        ScriptDataDir.writeText(file, text, charset(charset))
        textFileCache.invalidate(file)
        if (charset.equals("UTF-8", ignoreCase = true)) textFileCache.put(file, text)
    }

    @ScriptInterface
    fun fileExist(path: String): Boolean {
        return FileUtils.exists(getReadFile(path))
    }

    /**
     * 删除本地文件
     * @return 操作是否成功
     */
    @ScriptInterface
    fun deleteFile(path: String): Boolean {
        val file = getFile(path)
        val deleted = file.delete()
        textFileCache.invalidate(file)
        return deleted
    }

    /** 让脚本阻塞休眠 ms 毫秒（给规则作者用；忙等循环会占满一个核）。 */
    @ScriptInterface
    fun sleep(ms: Long) {
        if (ms > 0) Thread.sleep(ms)
    }

    @ScriptInterface
    fun randomUUID(): String = UUID.randomUUID().toString()

    companion object {
        /** 所有脚本共用的文本文件缓存（key 为绝对路径）。 */
        private val textFileCache by lazy { TextFileCache() }

        /** 插件脚本文件根目录（应用专属外部目录，免存储权限）；外部存储不可用时退回内部 filesDir。 */
        @JvmStatic
        fun scriptBaseDir(context: Context): File =
            context.getExternalFilesDir("chajian") ?: File(context.filesDir, "chajian")
    }
}
