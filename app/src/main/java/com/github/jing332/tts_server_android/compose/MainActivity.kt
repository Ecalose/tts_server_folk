@file:Suppress("DEPRECATION")

package com.github.jing332.tts_server_android.compose

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.util.Log // 👈 使用原生日志
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.github.jing332.common.utils.toast
import com.github.jing332.tts_server_android.constant.AppConst
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.ShortCuts
import com.github.jing332.tts_server_android.compose.nav.NavRoutes
import com.github.jing332.tts_server_android.compose.systts.list.ui.widgets.TtsEditContainerScreen
import com.github.jing332.tts_server_android.compose.theme.AppTheme
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.service.dubbing.DubbingFloatingService
import com.github.jing332.tts_server_android.service.systts.SystemTtsService
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState

val LocalNavController = compositionLocalOf<NavHostController> { error("No nav controller") }
val LocalDrawerState = compositionLocalOf<DrawerState> { error("No drawer state") }
val LocalUpdateCheckTrigger =
    staticCompositionLocalOf<MutableState<Boolean>> { mutableStateOf(false) }

fun Context.asAppCompatActivity(): AppCompatActivity {
    return this as? AppCompatActivity ?: error("Context is not an AppCompatActivity")
}

fun Context.asActivity(): Activity {
    return this as? Activity ?: error("Context is not an Activity")
}


class MainActivity : ComposeActivity() {
    companion object {
        private const val TAG = "MainActivity"
        // 👈 删除了 logger 定义，避免类加载时崩溃

        /** 配音悬浮窗长按「选择标签」后，带此 extra 把 APP 提到前台并打开对应发音人配置编辑 */
        const val EXTRA_TTS_EDIT_ID = "tts_edit_id"
    }

    // 长按悬浮窗标签按钮传入、需要打开编辑的配置 id（由 Compose 观察，导航后清空）
    private val pendingEditIdState = mutableStateOf<Long?>(null)

    @OptIn(ExperimentalPermissionsApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 从 intent 中取出长按编辑的配置 id（若由悬浮窗发起）
        consumeEditIdFromIntent(intent)

        ShortCuts.buildShortCuts(this)

        // 配音悬浮窗：开关开启且已授权时自动拉起
        if (AppConfig.isDubbingFloatEnabled.value &&
            !DubbingFloatingService.isRunning &&
            DubbingFloatingService.canDrawOverlays(this)
        ) {
            DubbingFloatingService.start(this)
        }

        // 自动申请管理全部文件权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } catch (e: Exception) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                startActivity(intent)
            }
        }

        setContent {
            AppTheme {
                var showAutoCheckUpdaterDialog by remember { mutableStateOf(false) }

                MainScreen(pendingEditIdState = pendingEditIdState, finish = { finish() })
                val updateCheckTrigger = LocalUpdateCheckTrigger.current
                if (showAutoCheckUpdaterDialog) {
                    // 👈 改用原生 Log
                    Log.i(TAG, "Check for update") 
                    AutoUpdateCheckerDialog(updateCheckTrigger.value, fromGithubAction = true) {
                        showAutoCheckUpdaterDialog = false
                        updateCheckTrigger.value = false
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { // A13
                    val notificationPermission =
                        rememberPermissionState(permission = Manifest.permission.POST_NOTIFICATIONS)
                    if (!notificationPermission.status.isGranted) {
                        LaunchedEffect(notificationPermission) {
                            notificationPermission.launchPermissionRequest()
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    showAutoCheckUpdaterDialog = AppConfig.isAutoCheckUpdateEnabled.value
                }

                val excludeFromRecent by AppConfig.isExcludeFromRecent
                LaunchedEffect(excludeFromRecent) {
                    (application.getSystemService(ACTIVITY_SERVICE) as ActivityManager).let { manager ->
                        manager.appTasks.forEach { task ->
                            task?.setExcludeFromRecents(excludeFromRecent)
                        }
                    }
                }

                LaunchedEffect(updateCheckTrigger.value) {
                    if (updateCheckTrigger.value) showAutoCheckUpdaterDialog = true
                }
            }
        }
    }

    /** 复用单例 Activity 时（SINGLE_TOP），从新 intent 取出编辑配置 id */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeEditIdFromIntent(intent)
    }

    /** 从 intent 解析长按编辑的配置 id；有效则写入 state 供 Compose 观察 */
    private fun consumeEditIdFromIntent(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_TTS_EDIT_ID, -1L) ?: -1L
        if (id != -1L) pendingEditIdState.value = id
    }
}

@Composable
private fun MainScreen(pendingEditIdState: MutableState<Long?>, finish: () -> Unit) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val entryState by navController.currentBackStackEntryAsState()

    var lastBackDownTime by remember { mutableLongStateOf(0L) }
    BackHandler(enabled = drawerState.isClosed) {
        val duration = 2000
        SystemClock.elapsedRealtime().let {
            if (it - lastBackDownTime <= duration) {
                finish()
            } else {
                lastBackDownTime = it
                context.toast(R.string.app_down_again_to_exit)
            }
        }
    }

    CompositionLocalProvider(
        LocalNavController provides navController,
        LocalDrawerState provides drawerState,
    ) {
        val sharedVM: SharedViewModel = viewModel()

        // 配音悬浮窗长按「选择标签」后，把 APP 提到前台并打开对应发音人配置编辑。
        // 打开后清空 pendingEditIdState，避免配置旋转/重入时重复跳转。
        // editFromDubbing 标记本次编辑是否由悬浮窗长按发起，供 TtsEdit 决定是否保存后移后台。
        var editFromDubbing by remember { mutableStateOf(false) }
        LaunchedEffect(pendingEditIdState.value) {
            val id = pendingEditIdState.value ?: return@LaunchedEffect
            editFromDubbing = true
            val systts = runCatching { dbm.systemTtsV2.get(id) }.getOrNull()
            if (systts != null) {
                sharedVM.put(NavRoutes.TtsEdit.DATA, systts)
                navController.navigate(NavRoutes.TtsEdit.id)
            }
            // 无论是否成功，都清空，避免下次同值再次触发
            pendingEditIdState.value = null
        }

        NavHost(
            navController = navController,
            startDestination = NavRoutes.MainPager.id
        ) {
            composable(NavRoutes.MainPager.id) { MainPager(sharedVM) }


            composable(NavRoutes.TtsEdit.id) {
                var stateSystemTts by rememberSaveable {
                    mutableStateOf(
                        checkNotNull(sharedVM.getOnce<SystemTtsV2>(NavRoutes.TtsEdit.DATA)) {
                            "Not found systemTts from sharedVM"
                        }
                    )
                }
                // 本次编辑是否由悬浮窗长按发起：进入时捕获并立即重置标记，避免影响后续普通打开
                var fromDubbing by rememberSaveable { mutableStateOf(editFromDubbing) }
                LaunchedEffect(Unit) { editFromDubbing = false }

                // 仅在长按悬浮窗发起的编辑中，系统返回键才移回后台 + 恢复悬浮窗
                BackHandler(enabled = true) {
                    navController.popBackStack()
                    if (fromDubbing) {
                        context.asActivity().moveTaskToBack(true)
                        AppConst.localBroadcast.sendBroadcast(
                            Intent(DubbingFloatingService.ACTION_RESTORE_FLOAT)
                        )
                    }
                }

                TtsEditContainerScreen(
                    modifier = Modifier
                        .fillMaxSize(),
                    systts = stateSystemTts,
                    onSysttsChange = {
                        stateSystemTts = it
                        println("UpdateSystemTTS: $it")
                    },
                    onSave = {
                        navController.popBackStack()
                        dbm.systemTtsV2.insert(stateSystemTts)
                        if (stateSystemTts.isEnabled) SystemTtsService.notifyUpdateConfig()
                        // 仅长按悬浮窗发起的编辑：保存后把 APP 移回后台并恢复隐藏的悬浮窗；
                        // 普通列表打开的编辑按原始逻辑，不移动后台。
                        if (fromDubbing) {
                            context.asActivity().moveTaskToBack(true)
                            AppConst.localBroadcast.sendBroadcast(
                                Intent(DubbingFloatingService.ACTION_RESTORE_FLOAT)
                            )
                        }
                    },
                    onCancel = {
                        navController.popBackStack()
                        // 仅长按悬浮窗发起的编辑：取消后移回后台 + 恢复悬浮窗
                        if (fromDubbing) {
                            context.asActivity().moveTaskToBack(true)
                            AppConst.localBroadcast.sendBroadcast(
                                Intent(DubbingFloatingService.ACTION_RESTORE_FLOAT)
                            )
                        }
                    }
                )
            }
        }
    }
}
