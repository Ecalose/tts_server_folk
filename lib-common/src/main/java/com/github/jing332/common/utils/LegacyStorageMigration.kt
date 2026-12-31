package com.github.jing332.common.utils

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 旧目录数据一次性迁移。
 *
 * 旧版本把若干数据写在 /storage/emulated/0 下（当时靠"所有文件访问"权限），
 * 新版改用应用专属外部目录（Android/data/<包名>/files）后，这些文件在新路径下找不到，
 * 用户看到的就是"升级后配音素材 / 克隆音频列表 / 插件缓存全没了"。
 *
 * 启动时在后台（IO）把旧目录内容**复制**到新目录：
 *  - 只补新目录中不存在的文件，已存在的不覆盖（幂等，可重复调用）
 *  - 旧文件保留不删（用户可能还想用别的工具访问）
 *  - Android 11+ 没有存储权限时旧目录不可读（listFiles 为 null/抛异常），静默跳过
 */
object LegacyStorageMigration {
    private const val TAG = "LegacyStorageMigration"
    private const val LEGACY_ROOT = "/storage/emulated/0"

    /** 旧绝对路径 → 新目录（相对应用外部目录）的映射；null 表示新根目录本身。 */
    private val MAPPINGS: List<Pair<String, String?>> = listOf(
        // 插件脚本写入的文件：/storage/emulated/0/Download/chajian/<pluginId>
        // → getExternalFilesDir("chajian")/<pluginId>
        "Download/chajian" to "chajian",
        // 配音悬浮窗素材：/storage/emulated/0/{0txt,0zimu,00mp3}
        "0txt" to "0txt",
        "0zimu" to "0zimu",
        "00mp3" to "00mp3",
        // 克隆音频列表：/storage/emulated/0/data → getExternalFilesDir(null)/data
        "data" to "data"
    )

    @JvmStatic
    fun migrateIfNeeded(context: Context) {
        val appRoot = context.getExternalFilesDir(null) ?: context.filesDir
        val chajianRoot = context.getExternalFilesDir("chajian")
            ?: File(context.filesDir, "chajian")
        val legacyRoot = File(LEGACY_ROOT)

        for ((legacyRel, newRel) in MAPPINGS) {
            val legacyDir = File(legacyRoot, legacyRel)
            val targetDir = when (newRel) {
                null -> appRoot
                "chajian" -> chajianRoot
                else -> File(appRoot, newRel)
            }
            try {
                if (!legacyDir.isDirectory) continue
                val copied = copyMissing(legacyDir, targetDir)
                if (copied > 0) Log.i(TAG, "migrated $copied files: $legacyDir -> $targetDir")
            } catch (e: Exception) {
                // 无权限 / 中途失败：跳过，下次启动再试（已复制的文件不会重复复制）
                Log.w(TAG, "migrate failed: $legacyDir -> $targetDir", e)
            }
        }
    }

    /** 递归复制 src 中目标不存在的文件，返回复制的文件数。 */
    private fun copyMissing(src: File, dst: File): Int {
        val children = src.listFiles() ?: return 0
        var copied = 0
        for (child in children) {
            val target = File(dst, child.name)
            if (child.isDirectory) {
                copied += copyMissing(child, target)
            } else if (child.isFile && !target.exists()) {
                runCatching {
                    target.parentFile?.mkdirs()
                    child.inputStream().use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    // 保留修改时间，避免按时间排序的列表乱序
                    target.setLastModified(child.lastModified())
                }.onFailure {
                    Log.w(TAG, "copy failed: ${child.absolutePath} -> ${target.absolutePath}", it)
                }
                if (target.exists()) copied++
            }
        }
        return copied
    }
}
