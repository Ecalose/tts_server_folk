package com.github.jing332.tts.speech.plugin.engine

import android.content.Context
import android.util.Log
import com.drake.net.Net
import com.github.jing332.common.utils.HttpClients
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.script.engine.RhinoScriptEngine
import com.github.jing332.script.runtime.NativeResponse
import com.github.jing332.script.runtime.ScriptResponse
import com.github.jing332.script.runtime.console.Console
import com.github.jing332.script.simple.CompatScriptRuntime
import com.github.jing332.script.source.toScriptSource
import com.github.jing332.tts.speech.EmptyInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.typedarrays.NativeArrayBuffer
import org.mozilla.javascript.typedarrays.NativeTypedArrayView
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.Executors

open class TtsPluginEngineV2(val context: Context, var plugin: Plugin) {
    companion object {
        const val OBJ_PLUGIN_JS = "PluginJS"
        const val FUNC_GET_AUDIO = "getAudio"
        const val FUNC_GET_AUDIO_V2 = "getAudioV2"
        const val FUNC_ON_LOAD = "onLoad"
        const val FUNC_ON_STOP = "onStop"

        private val executor = Executors.newCachedThreadPool()

        /**
         * 在独立线程中执行 block，并通过 CompletableDeferred + withTimeout 确保：
         * 1. 无论底层是否响应中断，最多等待 timeoutMs 后一定返回。
         * 2. 外层协程取消时，future.cancel(true) 会被立即调用，尝试中断后台线程。
         */
        private suspend fun <T> runWithTimeout(timeoutMs: Long, block: () -> T): T {
            val deferred = CompletableDeferred<T>()
            val future = executor.submit {
                try {
                    deferred.complete(block())
                } catch (e: Throwable) {
                    deferred.completeExceptionally(e)
                }
            }

            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                future.cancel(true)
            }

            return try {
                withTimeout(timeoutMs) { deferred.await() }
            } finally {
                handle?.dispose()
                future.cancel(true) // 确保超时或协程取消时中断后台线程
            }
        }
    }

    var console: Console
        get() = engine.runtime.console
        set(value) { engine.runtime.console = value }

    protected val ttsrv = TtsEngineContext(PluginTtsSource(), plugin.userVars.toMutableMap(), context, plugin.pluginId)
    val runtime = CompatScriptRuntime(ttsrv)
    var source: PluginTtsSource
        get() = ttsrv.tts
        set(value) { ttsrv.tts = value }

    protected val pluginJsObj: ScriptableObject
        get() = (engine.get(OBJ_PLUGIN_JS) as? ScriptableObject) ?: throw IllegalStateException("Object `$OBJ_PLUGIN_JS` not found")

    private fun hasFunction(name: String): Boolean = runCatching {
        val value = ScriptableObject.getProperty(pluginJsObj, name)
        value != null && value !is Undefined
    }.getOrDefault(false)

    protected var engine: RhinoScriptEngine = RhinoScriptEngine(runtime)

    open protected fun execute(script: String): Any? = engine.execute(script.toScriptSource(sourceName = plugin.pluginId))

    /** 同步最新插件变量到 JS 上下文，避免引擎持有旧快照。 */
    fun refreshUserVars(vars: Map<String, String>) {
        ttsrv.userVars.clear()
        ttsrv.userVars.putAll(vars)
    }

    fun eval() {
        refreshUserVars(plugin.userVars)
        // J阅读等 APP 的插件代码可能带 @js: 前缀，执行前剥离
        val code = if (plugin.code.startsWith("@js:", ignoreCase = true))
            plugin.code.substringAfter("@js:").trimStart()
        else plugin.code
        execute(code)
        pluginJsObj.apply {
            // 很多第三方插件的 PluginJS 只暴露函数，不带 name/id/author 等元数据。
            // 缺失时保留导入时从 JSON 解析出的值，避免 NPE 或把已有信息清空。
            fun jsText(key: String): String? {
                val value = get(key)
                if (value == null || value is Undefined) return null
                return value.toString().takeIf { it.isNotBlank() }
            }

            plugin.name = jsText("name") ?: plugin.name
            plugin.pluginId = jsText("id") ?: plugin.pluginId
            plugin.author = jsText("author") ?: plugin.author
            plugin.iconUrl = jsText("iconUrl") ?: plugin.iconUrl
            val vars = runCatching { get("vars") as? Map<String, Map<String, String>> }.getOrNull()
            if (!vars.isNullOrEmpty()) plugin.defVars = vars
            val versionValue = get("version")
            if (versionValue != null && versionValue !is Undefined) {
                runCatching { org.mozilla.javascript.Context.toNumber(versionValue).toInt() }
                    .getOrNull()?.let { plugin.version = it }
            }
        }
    }

    fun onLoad(): Any? = runCatching { engine.invokeMethod(pluginJsObj, FUNC_ON_LOAD) }.getOrNull()
    fun onStop(): Any? = runCatching { engine.invokeMethod(pluginJsObj, FUNC_ON_STOP) }.getOrNull()

    open fun destroy() {
        onStop()
        engine.destroy()
    }

    private fun handleAudioResult(result: Any?, timeoutMs: Long): InputStream? {
        if (result == null || result is Undefined) return null
        return when (result) {
            is NativeArrayBuffer -> ByteArrayInputStream(result.buffer)
            is NativeTypedArrayView<*> -> ByteArrayInputStream(result.buffer.buffer)
            is InputStream -> result
            is ByteArray -> result.inputStream()
            is NativeResponse -> {
                if (result.rawResponse?.isSuccessful == false) throw RuntimeException("HTTP Error: ${result.rawResponse?.code}")
                result.rawResponse?.body?.byteStream()
            }
            is ScriptResponse -> {
                if (!result.isSuccessful()) throw RuntimeException("HTTP Error: ${result.code()}")
                result.bytes().inputStream()
            }
            is CharSequence -> {
                val str = result.toString()
                if (str.startsWith("http")) {
                    val client = HttpClients.withTimeout(timeoutMs, timeoutMs)
                    val resp = client.newCall(Request.Builder().url(str).build()).execute()
                    if (!resp.isSuccessful) {
                        resp.close()
                        throw RuntimeException("URL Fetch Error: ${resp.code}")
                    }
                    resp.body?.byteStream()
                } else throw IllegalStateException(str)
            }
            else -> throw IllegalArgumentException("Unsupported return type: ${result.javaClass.name}")
        }
    }

    private val mMutex by lazy { Mutex() }

    /**
     * 上一次调用超时/被取消后置位：后台脚本线程可能仍在 Rhino 里跑（解释器不响应中断），
     * 该引擎实例不能再被复用，否则新旧两次调用会并发进入同一个 ScriptableObject。
     */
    @Volatile
    private var abandoned = false

    private suspend fun getAudioV2Internal(request: Map<String, Any>, timeoutMs: Long): InputStream {
        val callback = AudioCallback()
        return ByteArrayInputStream(runWithTimeout(timeoutMs) {
            val result = engine.invokeMethod(pluginJsObj, FUNC_GET_AUDIO_V2, request, callback)
            handleAudioResult(result, timeoutMs)?.readBytes() ?: callback.awaitBytes(timeoutMs)
        })
    }

    suspend fun getAudio(
        text: String, locale: String, voice: String,
        rate: Float = 1f, volume: Float = 1f, pitch: Float = 1f,
        timeoutMs: Long = 30000L
    ): InputStream {
        val r = (rate * 50f).toInt(); val v = (volume * 50f).toInt(); val p = (pitch * 50f).toInt()
        Log.d("TtsPluginEngineV2", "getAudio: rate=$rate->$r, volume=$volume->$v, pitch=$pitch->$p, timeout=$timeoutMs")

        val v2Request = mapOf(
            "text" to text, "locale" to locale, "voice" to voice,
            "rate" to r, "volume" to v, "pitch" to p
        )

        return try {
            mMutex.withLock {
                if (abandoned)
                    throw IllegalStateException("Plugin engine abandoned after timeout: ${plugin.pluginId}")

                // 插件已明确只提供 getAudioV2 时，跳过必然失败的 getAudio 调用。
                if (!hasFunction(FUNC_GET_AUDIO) && hasFunction(FUNC_GET_AUDIO_V2)) {
                    return@withLock getAudioV2Internal(v2Request, timeoutMs)
                }

                val result = try {
                    runWithTimeout(timeoutMs) {
                        engine.invokeMethod(pluginJsObj, FUNC_GET_AUDIO, text, locale, voice, r, v, p)
                    }
                } catch (_: NoSuchMethodException) {
                    return@withLock getAudioV2Internal(v2Request, timeoutMs)
                }
                val audioStream = runWithTimeout(timeoutMs) {
                    handleAudioResult(result, timeoutMs)
                }
                return@withLock audioStream ?: throw RuntimeException("Synthesis Result is Empty")
            }
        } catch (e: CancellationException) {
            // 超时/取消：标记弃用，交由上层（PluginTtsProvider）从缓存移除后重建
            abandoned = true
            throw e
        }
    }
}
