package com.github.jing332.script.simple.ext

import com.drake.net.Net
import com.github.jing332.script.annotation.ScriptInterface
import com.github.jing332.script.runtime.ScriptResponse
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.util.concurrent.TimeUnit

open class JsNet(private val engineId: String) {
    private val groupId by lazy { engineId + hashCode() }

    companion object {
        // 对齐 J阅读 J.TTS 的默认 HTTP 超时（5 分钟）
        private const val DEFAULT_TIMEOUT_MS = 300_000L

        // 所有脚本共享连接池；newBuilder() 会复用同一连接池和 dispatcher，
        // 但每次请求仍可单独设置超时，避免每个请求重新 TCP/TLS 握手。
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    fun cancelNetwork() {
        Net.cancelGroup(groupId)
    }

    @JvmOverloads
    @ScriptInterface
    fun httpGet(
        url: CharSequence, headers: Map<CharSequence, CharSequence>? = null
    ): ScriptResponse = httpGet(url, headers, DEFAULT_TIMEOUT_MS)

    /**
     * HTTP GET
     */
    @JvmOverloads
    @ScriptInterface
    fun httpGetString(
        url: CharSequence, headers: Map<CharSequence, CharSequence>? = null
    ): String? = httpGet(url, headers).text()

    @JvmOverloads
    @ScriptInterface
    fun httpGetBytes(
        url: CharSequence, headers: Map<CharSequence, CharSequence>? = null
    ): ByteArray? = httpGet(url, headers).bytes()

    /**
     * HTTP POST
     */
    @JvmOverloads
    @ScriptInterface
    fun httpPost(
        url: CharSequence,
        body: CharSequence? = null,
        headers: Map<CharSequence, CharSequence>? = null
    ): ScriptResponse = httpPost(url, body, headers, DEFAULT_TIMEOUT_MS)

    /**
     * J阅读插件使用的带超时重载：httpGet(url, headers, timeoutMs)
     */
    @ScriptInterface
    fun httpGet(
        url: CharSequence,
        headers: Map<CharSequence, CharSequence>?,
        timeoutMs: Long,
    ): ScriptResponse {
        val client = sharedClient.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 10_000L, TimeUnit.MILLISECONDS)
            .build()
        val builder = Request.Builder().url(url.toString())
        headers?.forEach { builder.header(it.key.toString(), it.value.toString()) }
        return ScriptResponse.of(client.newCall(builder.get().build()).execute())
    }

    /**
     * J阅读插件使用的带超时重载：httpPost(url, body, headers, timeoutMs)
     */
    @ScriptInterface
    fun httpPost(
        url: CharSequence,
        body: CharSequence?,
        headers: Map<CharSequence, CharSequence>?,
        timeoutMs: Long,
    ): ScriptResponse {
        val client = sharedClient.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 10_000L, TimeUnit.MILLISECONDS)
            .build()
        val contentType = headers?.entries
            ?.firstOrNull { it.key.toString().equals("Content-Type", ignoreCase = true) }
            ?.value?.toString()
            ?: "application/json; charset=utf-8"
        val builder = Request.Builder().url(url.toString())
        headers?.forEach { builder.header(it.key.toString(), it.value.toString()) }
        val requestBody = (body?.toString() ?: "").toRequestBody(contentType.toMediaType())
        return ScriptResponse.of(client.newCall(builder.post(requestBody).build()).execute())
    }

    @Suppress("UNCHECKED_CAST")
    @ScriptInterface
    private fun postMultipart(type: String, form: Map<String, Any>): MultipartBody.Builder {
        val multipartBody = MultipartBody.Builder()
        multipartBody.setType(type.toMediaType())

        form.forEach { entry ->
            when (entry.value) {
                // 文件表单
                is Map<*, *> -> {
                    val filePartMap = entry.value as Map<String, Any>
                    val fileName = filePartMap["fileName"] as? String
                    val body = filePartMap["body"]
                    val contentType = filePartMap["contentType"] as? String

                    val mediaType = contentType?.toMediaType()
                    val requestBody = when (body) {
                        is File -> body.asRequestBody(mediaType)
                        is ByteArray -> body.toRequestBody(mediaType)
                        is String -> body.toRequestBody(mediaType)
                        else -> body.toString().toRequestBody()
                    }

                    multipartBody.addFormDataPart(entry.key, fileName, requestBody)
                }

                // 常规表单
                else -> multipartBody.addFormDataPart(entry.key, entry.value as String)
            }
        }

        return multipartBody
    }

    @JvmOverloads
    @ScriptInterface
    fun httpPostMultipart(
        url: CharSequence,
        form: Map<String, Any>,
        type: String = "multipart/form-data",
        headers: Map<CharSequence, CharSequence>? = null
    ): Response {
        return Net.post(url.toString()) {
            setGroup(groupId)
            headers?.let {
                it.forEach {
                    setHeader(it.key.toString(), it.value.toString())
                }
            }
            body = postMultipart(type, form).build()
        }.execute()
    }
}