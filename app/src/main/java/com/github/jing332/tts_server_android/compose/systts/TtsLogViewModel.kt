package com.github.jing332.tts_server_android.compose.systts

import android.util.Log
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drake.net.utils.withMain
import com.github.jing332.common.LogEntry
import com.github.jing332.common.LogLevel
import com.github.jing332.common.toLogLevel
import com.github.jing332.script.runtime.console.Console
import com.github.jing332.tts_server_android.SysttsLogger
import com.github.jing332.tts_server_android.constant.AppConst
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileWriter

class TtsLogViewModel : ViewModel() {
    companion object {
        const val TAG = "TtsLogViewModel"

        // 日志总上限，超出丢最旧的（原：50 万条 + 满即清空）
        const val MAX_LOGS = 5000

        /** 日志合批刷新间隔：规则每秒可能打几十条日志，逐条投主线程 + 重组会把界面拖死。 */
        const val FLUSH_INTERVAL_MS = 120L

        // 支持的日志级别
        val LOG_LEVELS = listOf(
            LogLevel.ERROR,
            LogLevel.WARN,
            LogLevel.INFO,
            LogLevel.SUCCESS,
            LogLevel.DEBUG,
            LogLevel.TRACE
        )

        // 修改点：路径从 files/log 指向 cache/log
        // AppConst.externalFilesDir 指向 .../files，parentFile 指向 .../包名，再 resolve cache 即为 cache 目录
        val file = File(AppConst.externalFilesDir.parentFile, "cache/log/system_tts.log")
    }

    val logs = mutableStateListOf<LogEntry>()
    val searchQuery = mutableStateOf("")
    
    // 日志级别筛选（存储选中的日志级别 Int 值）
    val selectedLevels = mutableStateListOf<Int>()
    val showFilterDialog = mutableStateOf(false)
    
    // 调试模式开关 - 显示/隐藏插件日志（默认隐藏，用户手动开启）
    val showPluginLogs = mutableStateOf(false)

    // 调试模式开关 - 显示/隐藏朗读规则日志（默认隐藏，用户手动开启）
    val showSpeechRuleLogs = mutableStateOf(false)

    // 实时滚动开关 - 勾选后新日志自动滚动到底部（默认不勾选）
    val autoScrollToBottom = mutableStateOf(false)
    
    val filteredLogs: List<LogEntry>
        get() {
            var filtered = logs.toList()
            
            // 按日志级别筛选
            if (selectedLevels.isNotEmpty()) {
                filtered = filtered.filter { it.level in selectedLevels }
            }
            
            // 按搜索词筛选
            val query = searchQuery.value.trim()
            if (query.isNotEmpty()) {
                filtered = filtered.filter { log ->
                    log.message.contains(query, ignoreCase = true) ||
                    log.time.contains(query, ignoreCase = true)
                }
            }
            
            // 调试模式：控制是否显示插件日志
            if (!showPluginLogs.value) {
                filtered = filtered.filter { !it.isPluginLog }
            }
            
            // 调试模式：控制是否显示朗读规则日志
            if (!showSpeechRuleLogs.value) {
                filtered = filtered.filter { !it.isSpeechRuleLog }
            }
            
            return filtered
        }
    
    fun toggleLevel(level: Int) {
        if (level in selectedLevels) {
            selectedLevels.remove(level)
        } else {
            selectedLevels.add(level)
        }
    }
    
    fun clearFilter() {
        selectedLevels.clear()
    }

    fun clear() {
        logs.clear()
        runCatching {
            FileWriter(file, false).use { it.write(CharArray(0)) }
        }.onFailure {
            logs.add(LogEntry(level = LogLevel.ERROR, message = it.stackTraceToString()))
            Log.e(TAG, "clear: ", it) 
        }
    }


    private fun toLogEntry(line: String): LogEntry {
        // 只切前两个分隔符：日志正文本身可能含 " | "（朗读文本来自小说），不能被截断
        val parts = line.split(" | ", limit = 3)
        return if (parts.size == 3) {
            LogEntry(
                level = parts[1].toLogLevel(), time = parts[0], message = parts[2]
            )
        } else {
            // 旧格式/残缺行：整行当消息保留，不要静默丢行
            LogEntry(level = LogLevel.INFO, time = "", message = line)
        }
    }

    fun logDir(): String {
        return file.absolutePath
    }

    // 监听器实例：onCleared 要注销，避免每进一次日志页就多一个永久监听器
    private val systtsListener = SysttsLogger.LogListener { entry -> addLog(entry) }
    private val pluginLogListener: (LogEntry) -> Unit = { entry -> addLog(entry) }
    private val speechRuleLogListener: (LogEntry) -> Unit = { entry ->
        Log.d(TAG, "speechRuleLog: ${entry.message.take(120)}")
        addLog(entry)
    }

    // ---- 日志合批（可在任意线程调用 addLog） ----
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<LogEntry>()
    private val pendingLock = Any()
    private var flushScheduled = false
    private val flushRunnable = Runnable { flushPending() }

    fun addLog(entry: LogEntry) {
        synchronized(pendingLock) {
            pending.addLast(entry)
            if (!flushScheduled) {
                flushScheduled = true
                mainHandler.postDelayed(flushRunnable, FLUSH_INTERVAL_MS)
            }
        }
    }

    private fun flushPending() {
        val batch: List<LogEntry>
        synchronized(pendingLock) {
            batch = pending.toList()
            pending.clear()
            flushScheduled = false
        }
        if (batch.isEmpty()) return
        appendBatch(batch)
    }

    /** 主线程调用：超出上限时丢最旧的，再整批加入。 */
    private fun appendBatch(batch: List<LogEntry>) {
        if (batch.size >= MAX_LOGS) {
            logs.clear()
            batch.takeLast(MAX_LOGS).forEach { logs.add(it) }
            return
        }
        val overflow = logs.size + batch.size - MAX_LOGS
        if (overflow > 0) logs.removeRange(0, overflow)
        batch.forEach { logs.add(it) }
    }

    init {
        try {
            viewModelScope.launch(Dispatchers.IO) {
                pull()
                SysttsLogger.register(systtsListener)
                Console.globalPluginLogListener = pluginLogListener
                Console.globalSpeechRuleLogListener = speechRuleLogListener
            }
        } catch (e: Exception) {
            Log.e(TAG, "init: ", e)
        }
    }

    override fun onCleared() {
        super.onCleared()
        SysttsLogger.unregister(systtsListener)
        // 只有当前 VM 是自己设上去的才清空，别把新开日志页的监听器清掉
        if (Console.globalPluginLogListener === pluginLogListener) Console.globalPluginLogListener = null
        if (Console.globalSpeechRuleLogListener === speechRuleLogListener) Console.globalSpeechRuleLogListener = null
        mainHandler.removeCallbacks(flushRunnable)
        synchronized(pendingLock) { pending.clear() }
    }

    fun add(line: String) {
        try {
            val logEntry = toLogEntry(line)
            logs.add(logEntry)
        } catch (e: Exception) {
            Log.e(TAG, "add: ", e)
        }
    }

    @Suppress("DEPRECATION")
    suspend fun pull() {
        runCatching {
            if (file.exists()) {
                // 最多读取最近 1500 行
                file.readLines().takeLast(1500).apply {
                    withMain {
                        forEach { add(it) }
                    }
                }
            }
        }.onFailure {
            logs.add(LogEntry(level = LogLevel.ERROR, message = it.stackTraceToString()))
            Log.e(TAG, "pull: ", it) 
        }

    }
}
