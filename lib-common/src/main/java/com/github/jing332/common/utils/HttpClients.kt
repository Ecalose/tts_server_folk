package com.github.jing332.common.utils

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全应用共享的 OkHttpClient。
 *
 * 之前每次下载备份/拉取远程音频都 `OkHttpClient()`，每次都会新建连接池和 Dispatcher 线程池，
 * 而且默认 readTimeout 只有 10 秒（大文件备份必超时）。这里统一配置一份；
 * 其它场景用 [withTimeout] 派生，OkHttp 的 newBuilder() 会复用同一个 dispatcher 和 connectionPool。
 */
object HttpClients {

    /** 通用客户端：建连 20s、读 60s、写 60s。 */
    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 派生一个只改超时的客户端，复用 [shared] 的连接池与线程池。 */
    fun withTimeout(connectMs: Long, readMs: Long): OkHttpClient =
        shared.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()
}
