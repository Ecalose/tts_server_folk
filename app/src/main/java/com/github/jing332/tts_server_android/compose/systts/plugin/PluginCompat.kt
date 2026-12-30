package com.github.jing332.tts_server_android.compose.systts.plugin

import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.tts_server_android.constant.AppConst
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 插件导入兼容层。
 *
 * 兼容 TTS Server 原生格式与 J阅读（iyuedu / jread_voice_plugin_bundle）格式，
 * 包括：单对象 / 数组 / {plugins:[...]} / {items:[...]} / bundle / @js: 内联脚本 /
 * 声明式 URL 模板插件，以及两边的字段别名差异。
 */
internal object PluginCompat {
    private val json get() = AppConst.jsonBuilder
    private val jsObjectRegex = Regex("(var|let|const)\\s+PluginJS\\b")

    /** 从输入文本解析出插件列表 */
    fun parse(input: String): List<Plugin> {
        var trimmed = input.trim()
        if (trimmed.isEmpty()) return emptyList()

        // ConfigImportBottomSheet 用 toJsonListString() 简单加 []，不做转义。
        // 纯 JS 脚本被包裹后无法解析为 JSON，这里先还原原始脚本。
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (looksLikeJs(inner)) trimmed = inner
        }

        if (!looksLikeJson(trimmed) && looksLikeJs(trimmed)) {
            return listOf(pluginFromCode(trimmed, "插件", "", ""))
        }

        val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return if (looksLikeJs(trimmed)) listOf(pluginFromCode(trimmed, "插件", "", "")) else emptyList()

        val objects = mutableListOf<JsonObject>()
        collectPluginObjects(element, objects)

        // toJsonListString 可能把 JS 源包成 JSON 字符串数组
        if (objects.isEmpty() && element is JsonArray) {
            val js = element.firstOrNull { it is JsonPrimitive }?.jsonPrimitive?.contentOrNull
            if (!js.isNullOrBlank() && looksLikeJs(js)) {
                return listOf(pluginFromCode(js, "插件", "", ""))
            }
        }

        return objects.mapNotNull { parsePluginObject(it) }
    }

    private fun looksLikeJson(s: String) = s.startsWith("[") || s.startsWith("{")

    private fun looksLikeJs(s: String): Boolean {
        val v = stripJsPrefix(s)
        return jsObjectRegex.containsMatchIn(v) || v.contains("getAudio") && v.contains("PluginJS")
    }

    private fun stripJsPrefix(s: String): String =
        if (s.startsWith("@js:", ignoreCase = true)) s.substringAfter("@js:").trimStart() else s

    /** 递归展开 plugins / items / voices / configs 等容器 */
    private fun collectPluginObjects(element: JsonElement, out: MutableList<JsonObject>) {
        when (element) {
            is JsonArray -> element.forEach { collectPluginObjects(it, out) }
            is JsonObject -> {
                val nested = listOf("plugins", "items", "voices").firstOrNull {
                    element[it] is JsonArray
                }
                if (nested != null) {
                    element[nested]!!.jsonArray.forEach { collectPluginObjects(it, out) }
                } else if (looksLikePlugin(element)) {
                    out.add(element)
                }
            }
            else -> Unit
        }
    }

    private fun looksLikePlugin(obj: JsonObject): Boolean {
        if (text(obj, "code", "pluginCode", "urlTemplate", "url", "requestUrl", "audioUrl").isNotBlank()) {
            return true
        }
        return jsObjectRegex.containsMatchIn(text(obj, "code", "pluginCode"))
    }

    private fun parsePluginObject(obj: JsonObject): Plugin? {
        val name = text(obj, "name", "displayName", "pluginName")
        val pluginId = text(obj, "pluginId", "id", "sourcePluginId")
        if (name.isBlank() && pluginId.isBlank()) return null

        val rawCode = text(obj, "code", "pluginCode", "urlTemplate", "url", "requestUrl", "audioUrl")
        val author = text(obj, "author", "creator")
        val defVarsFromJson = convertDefVars(obj["defVars"] ?: obj["vars"])
        val code = when {
            rawCode.startsWith("@js:", ignoreCase = true) -> stripJsPrefix(rawCode)
            jsObjectRegex.containsMatchIn(rawCode) || rawCode.contains("PluginJS") -> rawCode
            hasUrlTemplate(obj) -> buildDeclarativeCode(obj, name, pluginId, author, defVarsFromJson)
            else -> rawCode
        }
        if (code.isBlank()) return null
        // 很多 J阅读插件把变量定义写在 JS 的 PluginJS.vars 里，JSON 的 defVars 为空
        val defVars = if (defVarsFromJson.isNotEmpty()) defVarsFromJson else extractJsVars(code)

        return Plugin(
            name = name.ifBlank { "未命名插件" },
            pluginId = pluginId.ifBlank { name },
            author = author,
            iconUrl = text(obj, "iconUrl", "icon"),
            code = code,
            version = parseVersion(obj),
            isEnabled = bool(obj, "isEnabled", "enabled", default = false),
            order = obj["order"]?.jsonPrimitive?.intOrNull ?: 0,
            defVars = defVars,
            userVars = convertUserVars(obj["userVars"]),
        )
    }

    private fun pluginFromCode(code: String, name: String, pluginId: String, author: String): Plugin {
        val clean = stripJsPrefix(code)
        val obj = runCatching { textFromJsObject(clean, "name") }.getOrNull().orEmpty()
        val id = runCatching { textFromJsObject(clean, "id") }.getOrNull().orEmpty()
        val au = runCatching { textFromJsObject(clean, "author") }.getOrNull().orEmpty()
        return Plugin(
            name = obj.ifBlank { name },
            pluginId = id.ifBlank { pluginId.ifBlank { obj } },
            author = au.ifBlank { author },
            code = clean,
            isEnabled = true,
        )
    }

    private fun textFromJsObject(code: String, key: String): String {
        val m = Regex("""["']?$key["']?\s*:\s*(['"])(.*?)\1""").find(code) ?: return ""
        return m.groupValues[2]
    }

    private fun hasUrlTemplate(obj: JsonObject) =
        text(obj, "urlTemplate", "url", "requestUrl", "audioUrl").isNotBlank()

    private fun parseVersion(obj: JsonObject): Int {
        val v = text(obj, "version", "versionName")
        return v.toIntOrNull() ?: 0
    }

    private fun bool(obj: JsonObject, vararg keys: String, default: Boolean = false): Boolean {
        for (key in keys) {
            val p = obj[key] as? JsonPrimitive ?: continue
            p.contentOrNull?.toBooleanStrictOrNull()?.let { return it }
        }
        return default
    }

    private fun text(obj: JsonObject, vararg keys: String): String {
        for (key in keys) {
            val value = obj[key] ?: continue
            val s = when (value) {
                is JsonPrimitive -> value.contentOrNull
                else -> null
            }
            if (!s.isNullOrBlank()) return s
        }
        return ""
    }

    private fun convertDefVars(element: JsonElement?): Map<String, Map<String, String>> {
        val obj = element as? JsonObject ?: return emptyMap()
        val result = mutableMapOf<String, Map<String, String>>()
        for ((key, value) in obj) {
            val inner = value as? JsonObject ?: continue
            val converted = mutableMapOf<String, String>()
            for ((k, v) in inner) {
                val content = (v as? JsonPrimitive)?.contentOrNull ?: continue
                converted[if (k == "name") "label" else k] = content
            }
            if (converted.isNotEmpty()) result[key] = converted
        }
        return result
    }

    private fun convertUserVars(element: JsonElement?): Map<String, String> {
        val obj = element as? JsonObject ?: return emptyMap()
        val result = mutableMapOf<String, String>()
        for ((key, value) in obj) {
            (value as? JsonPrimitive)?.contentOrNull?.let { result[key] = it }
        }
        return result
    }

    /**
     * 从 JS 源码的 PluginJS.vars 中提取变量定义。
     * 支持单/双引号、无引号 key，不执行插件代码。
     */
    fun extractJsVars(code: String): Map<String, Map<String, String>> {
        val m = Regex("""['"]?vars['"]?\s*:\s*\{""").find(code) ?: return emptyMap()
        val open = m.range.last
        val close = matchBrace(code, open) ?: return emptyMap()
        val body = code.substring(open + 1, close)

        val result = mutableMapOf<String, Map<String, String>>()
        var i = 0
        while (i < body.length) {
            while (i < body.length && (body[i].isWhitespace() || body[i] == ',')) i++
            if (i >= body.length) break
            val keyStart = i
            if (body[i] == '\'' || body[i] == '"') {
                val q = body[i]; i++
                while (i < body.length && body[i] != q) i++
                if (i < body.length) i++
            } else {
                while (i < body.length && (body[i].isLetterOrDigit() || body[i] == '_' || body[i] == '-')) i++
            }
            val key = body.substring(keyStart, i).trim('\'', '"').trim()
            while (i < body.length && (body[i].isWhitespace() || body[i] == ':')) i++
            if (i >= body.length || body[i] != '{') break
            val innerClose = matchBrace(body, i) ?: break
            result[key] = parseJsStringMap(body.substring(i + 1, innerClose))
            i = innerClose + 1
        }
        return result
    }

    private fun matchBrace(s: String, open: Int): Int? {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (i in open until s.length) {
            val c = s[i]
            if (quote != null) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) quote = null
                continue
            }
            when (c) {
                '\'', '"', '`' -> quote = c
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return null
    }

    private fun parseJsStringMap(s: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        var i = 0
        while (i < s.length) {
            while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++
            if (i >= s.length) break
            val keyStart = i
            if (s[i] == '\'' || s[i] == '"') {
                val q = s[i]; i++
                while (i < s.length && s[i] != q) i++
                if (i < s.length) i++
            } else {
                while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '-')) i++
            }
            val key = s.substring(keyStart, i).trim('\'', '"').trim()
            while (i < s.length && (s[i].isWhitespace() || s[i] == ':')) i++
            if (i >= s.length) break
            if (s[i] == '\'' || s[i] == '"') {
                val q = s[i]; i++
                val sb = StringBuilder()
                while (i < s.length && s[i] != q) {
                    if (s[i] == '\\' && i + 1 < s.length) {
                        i++
                        when (s[i]) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            else -> sb.append(s[i])
                        }
                    } else sb.append(s[i])
                    i++
                }
                if (i < s.length) i++
                map[key] = sb.toString()
            } else {
                val valueStart = i
                while (i < s.length && s[i] != ',' && s[i] != '}') i++
                map[key] = s.substring(valueStart, i).trim()
            }
        }
        return map
    }

    /** 将 J阅读的声明式 URL 模板插件转换为 PluginJS 脚本 */
    private fun buildDeclarativeCode(
        obj: JsonObject,
        name: String,
        pluginId: String,
        author: String,
        defVars: Map<String, Map<String, String>>,
    ): String {
        val method = text(obj, "method").ifBlank { "GET" }.uppercase()
        val url = text(obj, "urlTemplate", "url", "requestUrl", "audioUrl")
        val headers = text(obj, "headersText", "headers")
        val body = text(obj, "bodyTemplate", "body", "requestBody")
        val audioPath = text(obj, "responseAudioPath", "audioPath", "audioUrlPath")

        fun js(value: String) = json.encodeToString(value)
        val headersJs = headers.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null else {
                    val k = line.substring(0, idx).trim()
                    val v = line.substring(idx + 1).trim().trim('"')
                    if (k.isEmpty()) null else "${js(k)}: ${js(renderPlaceholders(v))}"
                }
            }
            .joinToString(", ", "{", "}")

        return """
let PluginJS = {
  name: ${js(name)},
  id: ${js(pluginId)},
  author: ${js(author)},
  version: 1,
  vars: ${json.encodeToString(defVars)},
  getAudio: function(text, locale, voice, rate, volume, pitch) {
    function render(t) {
      var s = String(t);
      s = s.replace(/\{text\}/g, encodeURIComponent(String(text)));
      s = s.replace(/\{rawText\}/g, String(text));
      s = s.replace(/\{voice\}/g, encodeURIComponent(String(voice || '')));
      s = s.replace(/\{rawVoice\}/g, String(voice || ''));
      s = s.replace(/\{voiceTag\}/g, encodeURIComponent(String(locale || '')));
      s = s.replace(/\{rawVoiceTag\}/g, String(locale || ''));
      s = s.replace(/\{speed\}/g, String(rate));
      s = s.replace(/\{volume\}/g, String(volume));
      s = s.replace(/\{pitch\}/g, String(pitch));
      s = s.replace(/\{requestId\}/g, encodeURIComponent(ttsrv.randomUUID()));
      return s;
    }
    var hs = $headersJs;
    var resp;
    if (${js(method)} === 'POST') {
      resp = ttsrv.httpPost(render(${js(url)}), render(${js(body)}), hs);
    } else {
      resp = ttsrv.httpGet(render(${js(url)}), hs);
    }
    var bytes = resp.body().bytes();
    var path = ${js(renderPlaceholders(audioPath))};
    if (!path) return bytes;
    var root = JSON.parse(new java.lang.String(bytes, "UTF-8"));
    var val = root;
    var parts = path.split('.');
    for (var i = 0; i < parts.length; i++) val = val ? val[parts[i]] : null;
    var str = String(val == null ? '' : val);
    if (str.indexOf('http://') === 0 || str.indexOf('https://') === 0) {
      return ttsrv.httpGet(str).body().bytes();
    }
    var comma = str.indexOf(',');
    return ttsrv.base64DecodeToBytes(comma >= 0 ? str.substring(comma + 1) : str);
  }
}
""".trimIndent()
    }

    private fun renderPlaceholders(s: String): String = s
        .replace("{speed}", "1")
        .replace("{volume}", "1")
        .replace("{pitch}", "1")
}
