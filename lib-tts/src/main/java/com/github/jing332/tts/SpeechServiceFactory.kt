package com.github.jing332.tts

import android.content.Context
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.source.TextToSpeechSource
import com.github.jing332.database.entities.systts.source.LocalTtsSource
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.speech.TextToSpeechProvider
import com.github.jing332.tts.speech.local.LocalTtsProvider
import com.github.jing332.tts.speech.plugin.PluginTtsProvider
import io.github.oshai.kotlinlogging.KotlinLogging

@Suppress("UNCHECKED_CAST")
object SpeechServiceFactory {
    private val logger = KotlinLogging.logger("SpeechServiceFactory")

    fun createEngine(context: Context, source: TextToSpeechSource): TextToSpeechProvider<TextToSpeechSource>? {
        logger.info { "createEngine: sourceKey=${source.getKey()}, type=${source.javaClass.simpleName}" }
        return when (source) {
            is LocalTtsSource -> LocalTtsProvider(context, source.engine)
            is PluginTtsSource -> {
                val plugin = source.plugin ?: dbm.pluginDao.getEnabled(source.pluginId) ?: return null
                logger.info {
                    "createEngine(plugin): id=${plugin.pluginId}, name=${plugin.name}, " +
                            "userVarsKeys=${plugin.userVars.keys}, userVarsSizes=${plugin.userVars.mapValues { it.value.length }}"
                }
                PluginTtsProvider(context, plugin)
            }

            else -> null
        } as TextToSpeechProvider<TextToSpeechSource>?
    }
}
