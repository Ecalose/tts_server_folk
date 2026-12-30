package com.github.jing332.script.runtime

import android.util.Log
import com.github.jing332.script.ensureArgumentsLength
import com.github.jing332.script.exception.runScriptCatching
import com.github.jing332.script.toMap
import io.github.oshai.kotlinlogging.KotlinLogging
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.mozilla.javascript.Context
import org.mozilla.javascript.ScriptRuntime
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Wrapper
import org.mozilla.javascript.typedarrays.NativeArrayBuffer
import org.mozilla.javascript.typedarrays.NativeTypedArrayView
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

class GlobalHttp : ScriptableObject() {
    companion object {
        const val NAME = "http"
        private val TAG = "GlobalHttp"
        private val logger = KotlinLogging.logger(TAG)

        private const val MAX_RETRY_COUNTS = 150
        private const val RETRY_INTERVAL_MS = 2000L

        // 与 J阅读 J.TTS 的 okHttpClient 对齐：自动补 UA 与连接相关 header
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        // 直接用 OkHttp 构造请求，绕过 drake.net 默认的 FORM mediaType 覆盖 Content-Type
        private val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val request = chain.request()
                val builder = request.newBuilder()
                if (request.header("User-Agent") == null) {
                    builder.header("User-Agent", DEFAULT_USER_AGENT)
                }
                builder.header("Keep-Alive", "300")
                builder.header("Connection", "Keep-Alive")
                builder.header("Cache-Control", "no-cache")
                chain.proceed(builder.build())
            }
            .build()

        @JvmStatic
        fun init(cx: Context, scope: Scriptable, sealed: Boolean) {
            val obj = GlobalHttp()
            obj.prototype = getObjectPrototype(scope)
            obj.parentScope = scope
            obj.defineProperty(scope, "get", 2, ::get, DONTENUM, DONTENUM or READONLY)
            obj.defineProperty(scope, "post", 3, ::post, DONTENUM, DONTENUM or READONLY)
            defineProperty(scope, NAME, obj, DONTENUM or READONLY)
            if (sealed) obj.sealObject()
        }

        /** 对齐 J.TTS anyToBytes：JS 传入的 body 可能是字符串 / ByteArray / TypedArray / InputStream */
        private fun anyToBytes(value: Any?): ByteArray {
            val unwrapped = (value as? Wrapper)?.unwrap() ?: value
            return when (unwrapped) {
                null -> ByteArray(0)
                is ByteArray -> unwrapped
                is InputStream -> unwrapped.use { it.readBytes() }
                is NativeArrayBuffer -> unwrapped.buffer
                is NativeTypedArrayView<*> -> unwrapped.buffer.buffer
                is org.mozilla.javascript.NativeJavaArray -> {
                    when (val raw = unwrapped.unwrap()) {
                        is ByteArray -> raw
                        is Array<*> -> raw.map { (it as? Number)?.toByte() ?: 0 }.toByteArray()
                        else -> raw.toString().toByteArray(Charsets.UTF_8)
                    }
                }
                else -> unwrapped.toString().toByteArray(Charsets.UTF_8)
            }
        }

        /** JS 对象字面量在 Rhino 里是 ScriptableObject，不是 Map，需要显式转换 */
        @Suppress("UNCHECKED_CAST")
        private fun headersFrom(arg: Any?): Map<CharSequence, CharSequence>? = when (arg) {
            is Map<*, *> -> arg.map { it.key.toString() to it.value.toString() }.toMap()
            is ScriptableObject -> arg.toMap<Any, Any>().map {
                ScriptRuntime.toString(it.key) to ScriptRuntime.toString(it.value)
            }.toMap()
            else -> null
        }

        private fun returnErrorResponse(url: String, msg: String): Response {
            return Response.Builder()
                .request(Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message(msg)
                .body(msg.toResponseBody(null))
                .build()
        }

        private fun executeWithRetry(url: String, block: () -> Response): Response {
            var currentRetry = 0
            var lastError: Exception? = null

            // 🛠️ 关键修复：增加 !Thread.currentThread().isInterrupted 检查
            while (currentRetry < MAX_RETRY_COUNTS && !Thread.currentThread().isInterrupted) {
                try {
                    val resp = block()
                    if (resp.isSuccessful) return resp
                    else throw RuntimeException("HTTP Code ${resp.code}")
                } catch (e: Exception) {
                    if (e is InterruptedException || Thread.currentThread().isInterrupted) break

                    lastError = e
                    currentRetry++
                    if (currentRetry % 5 == 1) Log.w(TAG, "网络异常, 正在重试 ($currentRetry): ${e.message}")

                    try {
                        // 🛠️ 关键修复：使用 TimeUnit 休眠，它能感应中断
                        TimeUnit.MILLISECONDS.sleep(RETRY_INTERVAL_MS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt() 
                        break
                    }
                }
            }
            return returnErrorResponse(url, "Request Interrupted or Failed: ${lastError?.message}")
        }

        @Suppress("UNCHECKED_CAST")
        @JvmStatic
        private fun get(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<Any>): Any = ensureArgumentsLength(args, 1..2) {
            val url = args[0] as CharSequence
            val headers = headersFrom(args.getOrNull(1))
            runScriptCatching {
                val resp = executeWithRetry(url.toString()) {
                    val builder = Request.Builder().url(url.toString())
                    headers?.forEach { builder.header(it.key.toString(), it.value.toString()) }
                    client.newCall(builder.get().build()).execute()
                }
                NativeResponse.of(cx, scope, resp)
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun postMultipart(type: String, form: Map<CharSequence, Any>): MultipartBody.Builder {
            val multipartBody = MultipartBody.Builder().setType(type.toMediaType())
            form.forEach { entry ->
                when (entry.value) {
                    is Map<*, *> -> {
                        val filePartMap = entry.value as Map<CharSequence, Any>
                        val fileName = filePartMap["fileName"] as? CharSequence
                        val body = filePartMap["body"]
                        val contentType = filePartMap["contentType"] as? CharSequence
                        val mediaType = contentType?.toString()?.toMediaType()
                        val requestBody = when (body) {
                            is File -> body.asRequestBody(mediaType)
                            is ByteArray -> body.toRequestBody(mediaType)
                            is String -> body.toRequestBody(mediaType)
                            else -> body.toString().toRequestBody()
                        }
                        multipartBody.addFormDataPart(entry.key.toString(), fileName.toString(), requestBody)
                    }
                    else -> multipartBody.addFormDataPart(entry.key.toString(), entry.value as String)
                }
            }
            return multipartBody
        }

        @Suppress("UNCHECKED_CAST")
        @JvmStatic
        private fun post(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<Any>): Any = ensureArgumentsLength(args, 1..3) {
            val url = args[0] as CharSequence
            val body = args.getOrNull(1)
            val headers = headersFrom(args.getOrNull(2))
            val contentType = headers?.entries
                ?.firstOrNull { it.key.toString().equals("Content-Type", ignoreCase = true) }
                ?.value?.toString()?.toMediaType()
            runScriptCatching {
                val resp = executeWithRetry(url.toString()) {
                    val builder = Request.Builder().url(url.toString())
                    headers?.forEach { builder.header(it.key.toString(), it.value.toString()) }
                    val requestBody = if (body is Map<*, *>) {
                        postMultipart("multipart/form-data", body as Map<CharSequence, Any>).build()
                    } else {
                        anyToBytes(body).toRequestBody(
                            contentType ?: "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
                        )
                    }
                    client.newCall(builder.post(requestBody).build()).execute()
                }
                NativeResponse.of(cx, scope, resp)
            }
        }
    }
    override fun getClassName(): String = "Http"
}
