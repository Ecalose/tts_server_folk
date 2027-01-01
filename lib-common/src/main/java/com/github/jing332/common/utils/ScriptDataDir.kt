package com.github.jing332.common.utils

import java.io.File
import java.nio.charset.Charset

/**
 * 脚本数据文件的路径/写盘工具（朗读规则、插件共用；纯逻辑，不依赖 Android）。
 *
 * 背景：d9fd819 把脚本数据根目录从 /storage/emulated/0/Download/chajian/<engineId>
 * 迁到 <externalFilesDir>/chajian/<engineId>（免存储权限）。旧规则里写死的相对路径
 * `../xiaoshuo/...`、`data.json` 因此读不到/写不进，见 T1/T2 的注释。
 */
object ScriptDataDir {

    /** 迁移前的脚本数据根目录（旧版 Download/chajian）。 */
    const val LEGACY_ROOT = "/storage/emulated/0/Download/chajian"

    /** 旧根目录下 <engineId> 子目录；engineId 为空时是旧根目录本身。 */
    @JvmStatic
    @JvmOverloads
    fun legacyEngineDir(engineId: String, legacyRoot: String = LEGACY_ROOT): File =
        if (engineId.isEmpty()) File(legacyRoot) else File(legacyRoot, engineId)

    /**
     * 把脚本传入的 path 解析到 baseDir 下，语义与原 JsExtensions.getFile 完全一致：
     *  - path 以 "/" 开头 → baseDir.absolutePath + path（当相对路径拼接，不会变成系统根）
     *  - 否则 → File(baseDir, path)
     */
    @JvmStatic
    fun resolve(baseDir: File, path: String): File =
        if (path.startsWith(File.separator)) File(baseDir.absolutePath + path)
        else File(baseDir, path)

    /**
     * 读文件：先看新目录；新目录没有、且旧目录存在该文件时返回旧文件（只读回退）。
     * 两处都没有时返回新目录目标（与原行为一致，调用方据此 exists()）。
     */
    @JvmStatic
    fun resolveRead(newBaseDir: File, legacyBaseDir: File?, path: String): File {
        val primary = resolve(newBaseDir, path)
        if (primary.exists()) return primary
        if (legacyBaseDir != null && legacyBaseDir.isDirectory) {
            val legacy = resolve(legacyBaseDir, path)
            if (legacy.exists()) return legacy
        }
        return primary
    }

    /** 写文本文件并自动创建父目录（脚本写 ../xiaoshuo/{书名}/{章节}.json 时父目录常常不存在）。 */
    @JvmStatic
    @JvmOverloads
    fun writeText(file: File, text: String, charset: Charset = Charsets.UTF_8) {
        file.parentFile?.mkdirs()
        file.writeText(text, charset)
    }
}
