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

    /** 写文本文件并自动创建父目录（脚本写 ../xiaoshuo/{书名}/{章节}.json 时父目录常常不存在）。 */
    @JvmStatic
    @JvmOverloads
    fun writeText(file: File, text: String, charset: Charset = Charsets.UTF_8) {
        file.parentFile?.mkdirs()
        file.writeText(text, charset)
    }
}
