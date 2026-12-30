package com.github.jing332.deepseekproxy

import android.content.Context
import android.content.SharedPreferences
import com.github.jing332.deepseekproxy.proxy.LongCatClient
import com.github.jing332.deepseekproxy.proxy.ProxyServer
import com.github.jing332.tts_server_android.conf.SystemTtsForwarderConfig

/**
 * 从 ds_proxy 存储读取混元太极所需的 Cookie / Token / 配置，并同步到 ProxyServer 单例。
 * 转发器服务与混元太极界面都依赖这套凭证，因此抽成独立对象，避免「必须进入界面」才能用。
 *
 * 合并接口（转发器 + 混元太极共用 3331 端口）后的兼容处理：
 *  - 升级兼容：旧版「混元太极」独立构建把端口存在 ds_proxy.port（默认 8800），
 *    而合并版转发器只认 SystemTtsForwarderConfig.port（默认 3331）。若合并版未显式改过端口，
 *    则沿用用户在旧版里实际使用的端口，避免客户端连不上导致「转发器出错」。
 *  - 降级兼容：合并版只从 ds_proxy.port 读取旧端口给转发器用，绝不反向覆盖它，
 *  - 凭证兼容：旧版单值 key（doubao_cookie / kimi_tokens / ...）在读取后升级为多值列表并写回，
 *    保证升级/降级反复切换时数据都不丢；降级后旧版混元太极仍可读到它自己原本的 ds_proxy.port（与转发器端口错开）。
 */
object ProxyConfigSync {
    private const val PREF_NAME = "ds_proxy"

    /** 合并版转发器默认端口（与 SystemTtsForwarderConfig 一致）。 */
    private const val MERGED_DEFAULT_PORT = 3331

    private fun loadList(prefs: SharedPreferences, key: String, legacyKey: String): List<String> {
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

    /** 把列表以 JSON 数组形式写回 ds_proxy，便于旧版独立构建直接复用。 */
    private fun saveList(editor: SharedPreferences.Editor, key: String, list: List<String>) {
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it) }
        editor.putString(key, arr.toString())
    }

    /**
     * 端口兼容迁移。合并版转发器端口以 SystemTtsForwarderConfig.port 为准；
     * 旧版独立构建把端口存在 ds_proxy.port（默认 8800），与转发器端口（3331）天然是两个独立端口。
     *  - 升级场景：若合并版端口仍是默认值，但 ds_proxy.port 是用户真实用过的端口 -> 采用旧端口，避免客户端连不上。
     *  - 关键：绝不反向把转发器端口写回 ds_proxy.port。保留旧版原本的 ds_proxy.port，
     *    这样降级后旧版转发器读 systts_forwarder.port、旧版混元太极读 ds_proxy.port，
     *    两个端口天然错开，不会抢端口冲突。
     */
    private fun migratePort(prefs: SharedPreferences) {
        val legacyPort = if (prefs.contains("port")) prefs.getInt("port", MERGED_DEFAULT_PORT) else -1
        val forwarderPort = SystemTtsForwarderConfig.port.value

        if (forwarderPort == MERGED_DEFAULT_PORT && legacyPort > 0 && legacyPort != MERGED_DEFAULT_PORT) {
            // 升级场景：沿用旧版实际端口，避免客户端连不上（仅读取 ds_proxy.port，不回写覆盖它）
            SystemTtsForwarderConfig.port.value = legacyPort
        }
        // 注意：此处不调用 prefs.edit().putInt("port", ...) 回写，保留旧版端口供降级使用。
    }

    fun sync(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

        // 端口兼容迁移（升级 / 降级）
        migratePort(prefs)

        val doubao = loadList(prefs, "doubao_cookies", "doubao_cookie")
        val kimi = loadList(prefs, "kimi_cookies", "kimi_tokens")
        val qwen = loadList(prefs, "qwen_cookies", "qwen_cookie")
        val deepseek = loadList(prefs, "deepseek_tokens", "deepseek_token")
        val longcat = loadList(prefs, "longcat_configs", "longcat_config")
        val longcatSelected = prefs.getInt("longcat_config_selected", 0).coerceIn(0, longcat.lastIndex)

        // 把升级读取到的单值 key 固化成多值列表并写回，保证反复升级/降级数据一致
        prefs.edit().apply {
            saveList(this, "doubao_cookies", doubao)
            saveList(this, "kimi_cookies", kimi)
            saveList(this, "qwen_cookies", qwen)
            saveList(this, "deepseek_tokens", deepseek)
            saveList(this, "longcat_configs", longcat)
            // 保留旧版单值 key，供降级后的旧版独立构建读取
            if (doubao.first().isNotEmpty()) putString("doubao_cookie", doubao.first())
            if (kimi.first().isNotEmpty()) putString("kimi_tokens", kimi.first())
            if (qwen.first().isNotEmpty()) putString("qwen_cookie", qwen.first())
            if (deepseek.first().isNotEmpty()) putString("deepseek_token", deepseek.first())
            if (longcat.first().isNotEmpty()) putString("longcat_config", longcat.first())
            apply()
        }

        ProxyServer.setDoubaoCookieList(doubao)
        ProxyServer.setKimiCookieList(kimi)
        ProxyServer.setQwenCookieList(qwen)
        ProxyServer.setDeepSeekTokenList(deepseek)
        ProxyServer.setLongCatConfigList(longcat)
        LongCatClient.applyConfig(longcat.getOrNull(longcatSelected) ?: "")
    }
}
