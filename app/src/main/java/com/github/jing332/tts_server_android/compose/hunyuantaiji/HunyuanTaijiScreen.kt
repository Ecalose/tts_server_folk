package com.github.jing332.tts_server_android.compose.hunyuantaiji

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.jing332.deepseekproxy.App
import com.github.jing332.deepseekproxy.ProxyViewModel

/**
 * 混元太极（本地 LLM 中转）入口页面。
 * 直接复用 app-proxy 的 [App] 界面（含中转 / 日志 / 浏览器三个子页）。
 * 注意：混元太极本地中转路由已并入转发器服务，共用 3331 端口（不再独立起服务 / 端口）。
 */
@Composable
fun HunyuanTaijiScreen() {
    val proxyVm: ProxyViewModel = viewModel()
    App(proxyVm)
}
