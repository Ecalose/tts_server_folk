package com.github.jing332.deepseekproxy

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.github.jing332.deepseekproxy.proxy.DeepSeekPowWebView
import com.github.jing332.deepseekproxy.proxy.LogStore
import com.github.jing332.deepseekproxy.proxy.ProxyServer
import com.github.jing332.tts_server_android.service.forwarder.system.SysTtsForwarderService

/**
 * 桥接服务：混元太极不再单独起一个本地 Ktor 服务 / 前台服务，
 * 而是复用转发器（SysTtsForwarderService）已有的 Ktor(Netty) 实例与 3331 端口。
 *
 * 本服务仅负责：
 *  1. 初始化 DeepSeek PoW（WebView / wasm）；
 *  2. 把保存的混元太极配置同步到 ProxyServer 单例；
 *  3. 启动 / 停止转发器服务（转发器会一并挂载混元太极路由）。
 *
 * 这样整个 APP 只保留「一个前台服务 + 一个本地端口」，消除双本地接口导致的闪退。
 */
class ProxyService : Service() {
    companion object {
        const val EXTRA_PORT = "port"
        const val EXTRA_DOUBAO_COOKIES = "doubao_cookies"
        const val EXTRA_KIMI_COOKIES = "kimi_cookies"
        const val EXTRA_QWEN_COOKIES = "qwen_cookies"
        const val EXTRA_STREAM = "stream"

        /** 混元太极是否处于「已开启」状态（供 App 重启后自动恢复判断）。 */
        fun isSavedRunning(context: Context): Boolean =
            context.getSharedPreferences("ds_proxy", Context.MODE_PRIVATE)
                .getBoolean("running", false)

        /**
         * 按上次保存的配置恢复混元太极（实际是启动转发器服务，由它统一承载 3331 端口）。
         * 先从 "ds_proxy" 读取端口、各凭证列表、流式与模式，完整还原到 ProxyServer 后拉起转发器。
         */
        fun startFromSaved(context: Context) {
            val prefs = context.getSharedPreferences("ds_proxy", Context.MODE_PRIVATE)
            val doubao = loadList(prefs, "doubao_cookies", "doubao_cookie")
            val kimi = loadList(prefs, "kimi_cookies", "kimi_tokens")
            val qwen = loadList(prefs, "qwen_cookies", "qwen_cookie")
            val deepseek = loadList(prefs, "deepseek_tokens", "deepseek_token")
            val longcat = loadList(prefs, "longcat_configs", "longcat_config")
            val stream = prefs.getBoolean("stream_mode", true)
            val mode = prefs.getString("deepseek_mode", "default") ?: "default"
            val imageSize = prefs.getString("image_size", "9:16") ?: "9:16"

            // 先把配置还原到 ProxyServer（deepseek token 只能经此设置）
            ProxyServer.streamMode = stream
            ProxyServer.defaultImageSize = imageSize
            ProxyServer.deepseekMode = mode
            ProxyServer.setDoubaoCookieList(doubao)
            ProxyServer.setKimiCookieList(kimi)
            ProxyServer.setQwenCookieList(qwen)
            ProxyServer.setDeepSeekTokenList(deepseek)
            ProxyServer.setLongCatConfigList(longcat)

            // 避免与转发器自动启动重复拉起同一个服务（重复 start 会导致端口绑定冲突）
            if (!SysTtsForwarderService.isRunning) {
                context.startService(Intent(context, SysTtsForwarderService::class.java))
            }
            LogStore.i("Proxy", "↻ App 重启后自动恢复混元太极（已并入转发器 3331 端口）")
        }

        /** 与 ProxyViewModel.loadList 一致：读取 JSON 列表，兼容旧的单值 key。 */
        private fun loadList(
            prefs: android.content.SharedPreferences,
            key: String,
            legacyKey: String
        ): List<String> {
            val legacy = prefs.getString(legacyKey, null)
            val raw = prefs.getString(key, null)
            return if (raw != null) {
                try {
                    val arr = org.json.JSONArray(raw)
                    val list = (0 until arr.length()).map { arr.optString(it, "") }
                    if (list.isEmpty()) listOf("") else list
                } catch (_: Exception) {
                    listOf(legacy ?: "")
                }
            } else if (!legacy.isNullOrEmpty()) {
                listOf(legacy)
            } else {
                listOf("")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 初始化 DeepSeek PoW：用 App 内 WebView 直接加载官方 wasm 计算签名。
        try {
            val wasmBytes = assets.open("sha3_wasm_bg.wasm").use { it.readBytes() }
            DeepSeekPowWebView.init(this, wasmBytes)
            LogStore.i("DeepSeek", "PoW WebView 初始化完成（wasm ${wasmBytes.size} 字节）")
        } catch (e: Exception) {
            LogStore.e("DeepSeek", "PoW WebView 初始化失败: ${e.stackTraceToString()}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val doubaoCookies = intent?.getStringArrayListExtra(EXTRA_DOUBAO_COOKIES) ?: arrayListOf()
        val kimiCookies = intent?.getStringArrayListExtra(EXTRA_KIMI_COOKIES) ?: arrayListOf()
        val qwenCookies = intent?.getStringArrayListExtra(EXTRA_QWEN_COOKIES) ?: arrayListOf()
        val stream = intent?.getBooleanExtra(EXTRA_STREAM, true) ?: true

        val lcPrefs = getSharedPreferences("ds_proxy", Context.MODE_PRIVATE)
        val longcat = loadList(lcPrefs, "longcat_configs", "longcat_config")
        ProxyServer.setLongCatConfigList(longcat)

        ProxyServer.streamMode = stream
        ProxyServer.setDoubaoCookieList(doubaoCookies)
        ProxyServer.setKimiCookieList(kimiCookies)
        ProxyServer.setQwenCookieList(qwenCookies)

        // 转发给转发器服务，由其统一在 3331 端口承载转发 + 混元太极路由
        // 若转发器已在运行（如自动启动已拉起），仅同步配置，不重复 start（避免端口冲突）
        if (!SysTtsForwarderService.isRunning) {
            startService(Intent(this, SysTtsForwarderService::class.java))
        }
        LogStore.i("Proxy", "▶ 已委托转发器服务启动（混元太极并入 3331 端口，流式=$stream）")

        // 桥接完成，自身退出，避免多一个常驻 Service
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        DeepSeekPowWebView.destroy()
        LogStore.i("Proxy", "■ 桥接服务已销毁")
        super.onDestroy()
    }
}
