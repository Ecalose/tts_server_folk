package com.github.jing332.tts_server_android.compose.systts.plugin

import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.tts_server_android.constant.AppConst
import splitties.init.appCtx
import java.io.File

class PluginManager(private val plugin: Plugin) {
    companion object {
        // 原为 /storage/emulated/0/Download/chajian（需要全文件权限），
        // 改为应用外部目录下的 plugin_cache
        val CACHE_BASE_DIR: String by lazy {
            File(appCtx.getExternalFilesDir("plugin_cache") ?: appCtx.filesDir, "").absolutePath
        }
    }

    // 存储路径：<CACHE_BASE_DIR>/<pluginId>
    private val cacheDir = File(CACHE_BASE_DIR, plugin.pluginId)

    // 旧的存储路径：ExternalCacheDir (用于清理残留)
    private val legacyCacheDir = File(appCtx.getExternalFilesDir("plugin_cache"), plugin.pluginId)

    fun hasCache(): Boolean {
        return try {
            (cacheDir.list()?.isNotEmpty() == true) || (legacyCacheDir.list()?.isNotEmpty() == true)
        } catch (e: Exception) {
            false
        }
    }

    fun clearCache() {
        try {
            cacheDir.deleteRecursively()
            legacyCacheDir.deleteRecursively()
        } catch (_: Exception) {
        }
    }
}
