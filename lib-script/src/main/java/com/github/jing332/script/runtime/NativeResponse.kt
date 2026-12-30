package com.github.jing332.script.runtime

import androidx.annotation.Keep
import com.github.jing332.script.PropertyGetter
import com.github.jing332.script.definePrototypeMethod
import com.github.jing332.script.definePrototypePropertys
import com.github.jing332.script.exception.runScriptCatching
import com.github.jing332.script.toNativeArrayBuffer
import okhttp3.Response
import org.mozilla.javascript.Context
import org.mozilla.javascript.LambdaConstructor
import org.mozilla.javascript.ScriptRuntime
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.json.JsonParser
import org.mozilla.javascript.typedarrays.NativeBuffer
import java.io.ByteArrayInputStream
import java.io.InputStream

class NativeResponse private constructor(val rawResponse: Response? = null) :
    ScriptableObject() {
    override fun getClassName(): String = CLASS_NAME

    // 一次性缓存响应体，避免 JS 多次调用 text()/bytes()/body() 时抛 "closed"
    private var bodyBytes: ByteArray? = null
    private fun cachedBytes(): ByteArray =
        bodyBytes ?: (rawResponse?.body?.bytes() ?: ByteArray(0)).also { bodyBytes = it }

    companion object {
        const val CLASS_NAME = "Response"

        @JvmStatic
        val serialVersionUID: Long = 3110411773054879588L

        fun of(cx: Context, scope: Scriptable, resp: Response?): Scriptable {
            return cx.newObject(scope, CLASS_NAME, arrayOf(resp))
        }

        @JvmStatic
        fun init(cx: Context, scope: Scriptable, sealed: Boolean) {
            val constructor =
                LambdaConstructor(
                    scope,
                    CLASS_NAME,
                    1,
                    LambdaConstructor.CONSTRUCTOR_NEW
                ) { cx: Context, scope: Scriptable, args: Array<Any?> ->
                    NativeResponse(args.getOrNull(0) as? Response)
                }
            constructor.setPrototypePropertyAttributes(DONTENUM or READONLY or PERMANENT)

            constructor.definePrototypePropertys<NativeResponse>(
                cx, scope,
                listOf(
                    "status" to PropertyGetter { it.rawResponse?.code ?: 0 },
                    "statusText" to PropertyGetter { it.rawResponse?.message ?: "" },
                    "headers" to PropertyGetter {
                        it.rawResponse?.headers?.toMap() ?: Undefined.instance
                    },
                    "url" to PropertyGetter { it.rawResponse?.request?.url?.toString() ?: "" },
                    "redirected" to PropertyGetter { it.rawResponse?.isRedirect == true },
                    "ok" to PropertyGetter { it.rawResponse?.isSuccessful == true },
                )
            )

            constructor.definePrototypeMethod<NativeResponse>(
                scope, "json", 0, { cx, scope, thisObj, args ->
                    thisObj.js_json(ScriptRuntime.toBoolean(args.getOrNull(0)))
                }
            )
            constructor.definePrototypeMethod<NativeResponse>(
                scope,
                "text",
                0,
                { cx, scope, thisObj, args ->
                    thisObj.js_text(
                        ScriptRuntime.toBoolean(
                            args.getOrNull(0)
                        )
                    )
                }
            )
            constructor.definePrototypeMethod<NativeResponse>(
                scope,
                "bytes",
                0,
                { cx, scope, thisObj, args ->
                    thisObj.js_bytes(
                        cx, scope,
                        ScriptRuntime.toBoolean(args.getOrNull(0))
                    )
                }
            )

            // 兼容 J阅读 / 第三方插件常用的 Response API
            constructor.definePrototypeMethod<NativeResponse>(
                scope, "code", 0, { _, _, thisObj, _ -> thisObj.rawResponse?.code ?: 0 }
            )
            constructor.definePrototypeMethod<NativeResponse>(
                scope, "isSuccessful", 0, { _, _, thisObj, _ ->
                    thisObj.rawResponse?.isSuccessful == true
                }
            )
            constructor.definePrototypeMethod<NativeResponse>(
                scope, "message", 0, { _, _, thisObj, _ -> thisObj.rawResponse?.message ?: "" }
            )
            constructor.definePrototypeMethod<NativeResponse>(
                scope, "string", 0, { _, _, thisObj, _ ->
                    thisObj.cachedBytes().toString(Charsets.UTF_8)
                }
            )
            constructor.definePrototypeMethod<NativeResponse>(
                scope, "body", 0, { _, _, thisObj, _ -> ScriptResponse.Body(thisObj.cachedBytes()) }
            )

            defineProperty(scope, CLASS_NAME, constructor, DONTENUM)
            if (sealed) constructor.sealObject()
        }


        private fun js_constructor(
            cx: Context,
            scope: Scriptable,
            args: Array<out Any?>,
        ): NativeResponse {
            val resp = args.getOrNull(0) as? Response
            val obj = NativeResponse(resp)
            return obj
        }

        private fun NativeResponse.js_json(force: Boolean): Any = runScriptCatching {
            // 503 等错误响应可能解析失败，runScriptCatching 会接住，不会闪退
            JsonParser(Context.getCurrentContext(), this).parseValue(
                cachedBytes().toString(Charsets.UTF_8)
            )
        }

        private fun NativeResponse.js_text(force: Boolean): Any = runScriptCatching {
            cachedBytes().toString(Charsets.UTF_8)
        }

        private fun NativeResponse.js_bytes(cx: Context, scope: Scriptable, force: Boolean): Any =
            runScriptCatching {
                val buffer = cachedBytes().toNativeArrayBuffer()
                NativeBuffer.of(cx, scope, buffer)
            }
    }
}

/**
 * J阅读插件使用的响应对象：对齐参考 APP 的 SimpleResponse。
 * 响应体在构造时一次性读出，避免 JS 多次调用时抛 “closed”。
 */
@Keep
class ScriptResponse private constructor(
    private val statusCode: Int,
    private val statusMessage: String,
    private val responseBytes: ByteArray,
    private val responseHeaders: Map<String, List<String>>,
) {
    fun code(): Int = statusCode
    fun status(): Int = statusCode
    fun message(): String = statusMessage
    fun isSuccessful(): Boolean = statusCode in 200..299
    fun ok(): Boolean = isSuccessful()
    fun text(): String = responseBytes.toString(Charsets.UTF_8)
    fun string(): String = text()
    fun bytes(): ByteArray = responseBytes
    fun body(): Body = Body(responseBytes)
    fun headers(): Map<String, List<String>> = responseHeaders

    /** 对齐 J.TTS SimpleResponse.header(name[, default])：忽略大小写取第一个 header */
    @JvmOverloads
    fun header(name: String, defaultValue: String? = null): String? =
        responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull() ?: defaultValue

    /** 对齐 J.TTS SimpleResponse.contentType() */
    fun contentType(): String =
        java.net.URLConnection.guessContentTypeFromStream(
            java.io.ByteArrayInputStream(responseBytes)
        ).orEmpty()

    /** 对齐 Rhino Response.json()，返回原生 JS 对象；解析失败返回 null。 */
    fun json(): Any? = runCatching {
        val cx = Context.getCurrentContext()
        JsonParser(cx, cx.initStandardObjects()).parseValue(text())
    }.getOrNull()

    @Keep
    class Body(private val value: ByteArray) {
        fun bytes(): ByteArray = value
        fun string(): String = value.toString(Charsets.UTF_8)
        fun text(): String = string()
        /** 兼容原生插件的 resp.body().byteStream() 写法。 */
        fun byteStream(): InputStream = ByteArrayInputStream(value)
    }

    companion object {
        fun of(response: Response): ScriptResponse = ScriptResponse(
            statusCode = response.code,
            statusMessage = response.message,
            responseBytes = response.body?.bytes() ?: ByteArray(0),
            responseHeaders = response.headers.toMultimap(),
        )
    }
}
