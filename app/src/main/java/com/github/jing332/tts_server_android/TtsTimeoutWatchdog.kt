package com.github.jing332.tts_server_android

import android.os.Process
import android.util.Log
import com.github.jing332.common.utils.TimeoutWatchdogState
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.constant.AppConst
import java.io.File
import java.io.FileWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 超时看门狗。
 *
 * 背景：合成音频时若发生超时，正常应触发重试并打印后续日志；但部分情况下流处理同步阻塞 IO 不响应协程取消，
 * 导致重试逻辑不执行、也不再打印日志，程序卡死在超时处。策略不变：
 * 出现 WARN 级「超时」日志后开始计时，阈值内再无任何新日志 → 判定卡死并重启 APP；期间有新日志 → 认为已恢复。
 *
 * 与旧实现的差异：不再起一个每秒醒一次的常驻线程。改为只有「被武装」（收到超时日志）时才向单线程调度器
 * 排一个恰好落在阈值时刻的检查任务，任何新日志都会立即取消它；空闲时进程里没有这个线程的任何唤醒。
 *
 * 阈值由设置项 [SysTtsConfig.timeoutWatchdogSeconds] 控制（单位秒）：0 = 不重启。
 * 监测点挂在 [SysttsLogger.log]，这是所有进入日志界面日志的唯一入口。
 */
object TtsTimeoutWatchdog {
    private const val TAG = "TtsTimeoutWatchdog"
    private const val TIMEOUT_KEYWORD = "超时"

    private val state = TimeoutWatchdogState(timeoutKeyword = TIMEOUT_KEYWORD)

    private val scheduler = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "TtsTimeoutWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    @Volatile
    private var pending: ScheduledFuture<*>? = null

    private val fileLock = Any()

    /** 保留为兼容入口；启动时无需任何动作（不再有常驻线程）。 */
    fun start() = Unit

    /**
     * 由 [SysttsLogger.log] 在每条日志打印时调用。非阻塞；只有真正武装/解除时才有额外开销。
     * 仅当日志级别为 WARN（黄色）且消息包含"超时"二字时才视为超时日志并开始计时。
     */
    fun onLog(level: Int, message: String) {
        val now = System.currentTimeMillis()
        state.onLog(level, message, now)

        if (state.lastTimeoutAt == now) {
            val thresholdSeconds = SysTtsConfig.timeoutWatchdogSeconds
            if (thresholdSeconds > 0) {
                pending?.cancel(false)
                pending = scheduler.schedule(
                    { runCatching { check(thresholdSeconds) }.onFailure { Log.e(TAG, "watchdog check error", it) } },
                    thresholdSeconds * 1000L,
                    TimeUnit.MILLISECONDS
                )
            }
        } else {
            // 超时之后又来了新日志 → 已恢复，撤销还没到点的检查
            pending?.cancel(false)
            pending = null
        }
    }

    private fun check(thresholdSeconds: Int) {
        val stalled = System.currentTimeMillis() - state.lastTimeoutAt
        if (!state.shouldRestart(System.currentTimeMillis(), thresholdSeconds * 1000L)) return

        Log.e(TAG, "检测到超时后 ${stalled}ms 无任何新日志（阈值 ${thresholdSeconds}s），判定卡死，重启 APP")
        state.clearTimeout()
        writeRestartLog(stalled)
        restartApp()
    }

    /** 重启前把原因写入日志文件，便于重启后日志界面可追溯。 */
    private fun writeRestartLog(stalledMs: Long) {
        runCatching {
            val time = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"))
            val logFile = File(AppConst.externalFilesDir.parentFile, "cache/log/system_tts.log")
            synchronized(fileLock) {
                FileWriter(logFile, true).use {
                    it.append("$time | ERROR | [Watchdog] 超时后 ${stalledMs}ms 无新日志，判定卡死，重启APP\n")
                }
            }
        }.onFailure { Log.e(TAG, "writeRestartLog failed", it) }
    }

    /**
     * 重启 APP：优先用 [App.restart]（startActivity 拉起主界面 + killProcess），
     * 失败则强制杀进程兜底。调度线程调用，不依赖主线程或协程。
     */
    private fun restartApp() {
        runCatching { App.instance.restart() }.onFailure {
            Log.e(TAG, "App.restart() failed, force kill process", it)
            Process.killProcess(Process.myPid())
            Runtime.getRuntime().exit(0)
        }
    }
}
