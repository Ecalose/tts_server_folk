package com.github.jing332.tts.speech.plugin

import android.content.Context
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.tts.speech.plugin.engine.TtsPluginUiEngineV2
import com.github.jing332.tts.util.AbstractCachedManager
import io.github.oshai.kotlinlogging.KotlinLogging

object TtsPluginEngineManager : AbstractCachedManager<String, TtsPluginUiEngineV2>(
    timeout = 1000L * 60L * 10L, // 10 min
    delay = 1000L * 60L * 1L, // 1 min
) {
    private val logger = KotlinLogging.logger("TtsPluginEngineManager")

    fun get(context: Context, plugin: Plugin): TtsPluginUiEngineV2 {
        val cachedEngine = cache.get(plugin.pluginId)
        if (cachedEngine != null) {
            val codeSame = cachedEngine.plugin.code == plugin.code
            val userVarsSame = cachedEngine.plugin.userVars == plugin.userVars
            logger.info {
                "engine cache hit: id=${plugin.pluginId}, codeSame=$codeSame, userVarsSame=$userVarsSame, " +
                        "cachedUserVars=${cachedEngine.plugin.userVars.keys}, newUserVars=${plugin.userVars.keys}"
            }
            // 检查缓存的引擎是否使用了相同的代码和变量
            // （变量在「设置变量」中保存后需立即生效，否则缓存的旧引擎仍持有旧的 userVars）
            if (codeSame && userVarsSame) {
                return cachedEngine
            }

            // 代码或变量已更改，销毁旧引擎并创建新引擎
            logger.info { "engine cache invalid (codeChanged=${!codeSame}, userVarsChanged=${!userVarsSame}), rebuild: ${plugin.pluginId}" }
            cachedEngine.destroy()
        } else {
            logger.info { "engine cache miss: id=${plugin.pluginId}, create engine, userVars=${plugin.userVars.keys}" }
        }

        val engine = TtsPluginUiEngineV2(context, plugin)
        engine.eval()
        cache.put(plugin.pluginId, engine)
        return engine
    }

    fun remove(pluginId: String) {
        logger.info { "engine removed: $pluginId" }
        cache.remove(pluginId)
    }
}
