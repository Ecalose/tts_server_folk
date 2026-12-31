package com.github.jing332.tts_server_android

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process 
import android.util.Log
import com.github.jing332.compose.widgets.AsyncCircleImageSettings
import com.github.jing332.common.utils.LegacyStorageMigration
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.tts_server_android.conf.SystemTtsForwarderConfig
import com.github.jing332.tts_server_android.constant.AppConst
import com.github.jing332.tts_server_android.model.hanlp.HanlpManager
import com.github.jing332.tts_server_android.service.forwarder.ForwarderServiceManager.switchSysTtsForwarder
import com.github.jing332.tts_server_android.service.forwarder.system.SysTtsForwarderService
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.crossfade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
// 👇 新增：NetConfig 配置所需的包
import com.drake.net.NetConfig
import java.util.concurrent.TimeUnit

val app: App
    inline get() = App.instance

@Suppress("DEPRECATION")
class App : Application() {
    companion object {
        const val TAG = "App"
        lateinit var instance: App
            private set

        val context: Context by lazy { instance }

        /** 应用级协程作用域：替代原来的无父 Job 的全局作用域。SupervisorJob 保证单个子任务失败不牵连其它任务。 */
        val appScope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    }

    override fun attachBaseContext(base: Context) {
        instance = this
        super.attachBaseContext(base.apply { AppLocale.setLocale(base) })
    }

    @SuppressLint("SdCardPath")
    @OptIn(DelicateCoroutinesApi::class, DelicateCoilApi::class)
    override fun onCreate() {
        super.onCreate()

        // 启动超时看门狗：独立守护线程，监测"超时后卡死"并自动重启 APP
        TtsTimeoutWatchdog.start()

        // 🛠️ 拔掉引线：暂时关闭 CrashHandler，它会触发崩溃的日志初始化
        // CrashHandler(this) 

        // 👇 新增：初始化 NetConfig 并设置全局超时时间为 300秒
        // 这将覆盖默认的 10秒 限制，适用于所有使用 Net 库的请求
        NetConfig.initialize("", this) {
            connectTimeout(300, TimeUnit.SECONDS)
            readTimeout(300, TimeUnit.SECONDS)
            writeTimeout(300, TimeUnit.SECONDS)
        }

        SystemTtsV2.Converters.json = AppConst.jsonBuilder
        AsyncCircleImageSettings.interceptor = AsyncImageInterceptor

        SingletonImageLoader.setUnsafe(
            ImageLoader
                .Builder(context)
                .crossfade(true)
                .build()
        )

        appScope.launch {
            // 旧版本数据在 /storage/emulated/0 下，新版改到应用外部目录：启动时后台补拷一次
            withContext(Dispatchers.IO) {
                runCatching { LegacyStorageMigration.migrateIfNeeded(context) }
                    .onFailure { Log.e(TAG, "legacy storage migration failed", it) }
            }

            runCatching {
                HanlpManager.initDir(
                    context.getExternalFilesDir("hanlp")?.absolutePath
                        ?: "/data/data/$packageName/files/hanlp"
                )
            }.onFailure { Log.e(TAG, "HanlpManager.initDir failed", it) }

            if (SystemTtsForwarderConfig.isAutoStart.value && !SysTtsForwarderService.isRunning) {
                switchSysTtsForwarder()
            }
        }
    }

    @SuppressLint("UnspecifiedImmutableFlag")
    fun restart() {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: run {
            Process.killProcess(Process.myPid())
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_CANCEL_CURRENT
        val restartIntent = PendingIntent.getActivity(this, 0, intent, pendingFlags)

        // 后台直接 startActivity 在 Android 10+ 会被后台启动限制拦掉（进程被杀、界面不回来），
        // 改由 AlarmManager 触发：PendingIntent 由系统投递，不受该限制。
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = System.currentTimeMillis() + 500L
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, restartIntent)
            else
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, restartIntent)
        }.onFailure {
            Log.e(TAG, "schedule restart alarm failed", it)
            runCatching { am.set(AlarmManager.RTC_WAKEUP, triggerAt, restartIntent) }
        }
        Process.killProcess(Process.myPid())
    }
}
