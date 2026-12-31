package com.github.jing332.common.utils

import com.github.jing332.common.LogLevel

/**
 * 超时看门狗状态机（纯逻辑，不依赖 Android，方便单测）。
 *
 * 语义（与原 TtsTimeoutWatchdog 保持一致）：
 *  - onLog：任何日志都刷新 lastAnyLogAt；仅当日志级别为 WARN 且消息含 [timeoutKeyword] 才记录 lastTimeoutAt（即「武装」）。
 *  - shouldRestart：已武装、之后没有任何新日志、且静默时长 ≥ thresholdMs → true。
 *  - 超时之后又来了新日志说明已恢复，此时清除武装状态。
 *  - thresholdMs <= 0 表示功能关闭：不重启，但保留状态。
 */
class TimeoutWatchdogState(
    private val timeoutKeyword: String = "超时",
    private val warnLevel: Int = LogLevel.WARN,
) {
    @Volatile
    var lastTimeoutAt: Long = 0L
        private set

    @Volatile
    var lastAnyLogAt: Long = 0L
        private set

    fun onLog(level: Int, message: String, now: Long) {
        lastAnyLogAt = now
        if (level == warnLevel && message.contains(timeoutKeyword)) {
            lastTimeoutAt = now
        }
    }

    fun shouldRestart(now: Long, thresholdMs: Long): Boolean {
        val t = lastTimeoutAt
        if (t <= 0L) return false
        if (thresholdMs <= 0L) return false
        if (lastAnyLogAt > t) {
            lastTimeoutAt = 0L
            return false
        }
        return now - t >= thresholdMs
    }

    fun clearTimeout() {
        lastTimeoutAt = 0L
    }
}
