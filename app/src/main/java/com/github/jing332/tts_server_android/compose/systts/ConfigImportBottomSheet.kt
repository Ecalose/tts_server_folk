package com.github.jing332.tts_server_android.compose.systts

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Input
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.drake.net.utils.withMain
import com.github.jing332.common.utils.ClipboardUtils
import com.github.jing332.common.utils.HttpClients
import com.github.jing332.common.utils.FileUtils.readAllText
import com.github.jing332.common.utils.longToast
import com.github.jing332.common.utils.toJsonListString
import com.github.jing332.compose.widgets.AppDialog
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.ui.view.AppDialogs.displayErrorDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response

class ImportSource {
    companion object {
        const val CLIPBOARD = 0
        const val FILE = 1
        const val URL = 2
    }
}

val LocalImportRemoteUrl = compositionLocalOf { mutableStateOf("") }
val LocalImportFilePath = compositionLocalOf { mutableStateOf("") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigImportBottomSheet(
    content: @Composable ColumnScope.() -> Unit = {},
    onDismissRequest: () -> Unit,
    onImport: (json: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    suspend fun getConfig(
        src: Int,
        url: String? = null,
        uri: Uri? = null,
    ): String {
        return when (src) {
            ImportSource.URL -> withContext(Dispatchers.IO) {
                // 仅允许 https（本机调试除外）；不使用 trustSSLCertificate，
                // 强制严格证书校验，防止中间人篡改导入的配置（配置导入下游会执行 JS）
                val target = (url ?: "").trim()
                val isLocalDebug = target.startsWith("http://127.0.0.1") ||
                        target.startsWith("http://localhost")
                if (!target.startsWith("https://") && !isLocalDebug) {
                    throw Exception("仅支持 https 链接: $target")
                }
                // NetConfig 全局超时是 300s：导入失败会静默等 5 分钟，这里给明确的短超时
                val client = HttpClients.withTimeout(15_000, 30_000)
                val resp: Response = client.newCall(Request.Builder().url(target).build()).execute()
                val str = resp.use { it.body?.string() }
                if (resp.isSuccessful && !str.isNullOrBlank()) {
                    return@withContext str
                } else {
                    throw Exception("GET $url failed: code=${resp.code}, message=${resp.message}, body=${str}")
                }
            }

            ImportSource.FILE -> withContext(Dispatchers.IO) {
                uri?.readAllText(context) ?: throw Exception("file uri is null!")
            }

            ImportSource.CLIPBOARD -> withMain { ClipboardUtils.text.toString() } // CLIPBOARD

            else -> throw IllegalArgumentException("unknown source: $src")
        }
    }

    var source by remember { mutableIntStateOf(0) }
    var path by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var showUrlConfirm by remember { mutableStateOf(false) }

    fun doImport() {
        scope.launch {
            runCatching {
                val jsonStr =
                    getConfig(src = source, url = url, uri = Uri.parse(path))
                onImport(jsonStr.toJsonListString())
            }.onFailure {
                context.displayErrorDialog(it)
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismissRequest) {
        Column(
            Modifier
                .padding(horizontal = 8.dp)
                .fillMaxHeight()
        ) {
            Column(
                Modifier
                    .weight(weight = 1f, fill = false)
                    .align(Alignment.Start)
            ) {
                Text(
                    stringResource(id = R.string.import_config),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    style = MaterialTheme.typography.displayMedium
                )

                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    content()

                    Text(
                        stringResource(id = R.string.source),
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        style = MaterialTheme.typography.titleMedium
                    )

                    SingleChoiceSegmentedButtonRow(
                        Modifier
                            .fillMaxWidth()
                            .padding(8.dp)
                    ) {
                        val items = remember {
                            listOf(
                                R.string.clipboard to Icons.Default.ContentCopy,
                                R.string.file to Icons.Default.FileCopy,
                                R.string.url_net to Icons.Default.Link
                            )
                        }
                        items.forEachIndexed { index, item ->
                            SegmentedButton(
                                selected = source == index,
                                onClick = { source = index },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    items.size
                                ),
                                icon = { Icon(item.second, stringResource(item.first)) }
                            ) {
                                Text(stringResource(item.first), maxLines = 1)
                            }
                        }
                    }

                    if (LocalImportRemoteUrl.current.value.isNotBlank()) {
                        source = ImportSource.URL
                        url = LocalImportRemoteUrl.current.value
                        LocalImportRemoteUrl.current.value = ""
                    } else if (LocalImportFilePath.current.value.isNotBlank()) {
                        source = ImportSource.FILE
                        path = LocalImportFilePath.current.value
                        LocalImportFilePath.current.value = ""
                    }

                    AnimatedVisibility(
                        modifier = Modifier.animateContentSize(),
                        visible = source != ImportSource.CLIPBOARD
                    ) {
                        when (source) {
                            ImportSource.URL -> OutlinedTextField(
                                modifier = Modifier.fillMaxWidth(),
                                value = url,
                                onValueChange = { url = it },
                                label = { Text(stringResource(R.string.url_net)) },
                            )

                            ImportSource.FILE -> {
                                val filePicker =
                                    rememberLauncherForActivityResult(
                                        contract = ActivityResultContracts.OpenDocument()
                                    ) { uri ->
                                        uri?.let { path = it.toString() }
                                    }

                                OutlinedTextField(
                                    readOnly = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    value = path,
                                    onValueChange = { path = it },
                                    label = { Text(stringResource(R.string.file)) },
                                    trailingIcon = {
                                        IconButton(onClick = {
                                            filePicker.launch(
                                                arrayOf(
                                                    "application/json",
                                                    "application/zip",
                                                    "text/plain",
                                                    "text/*"
                                                )
                                            )
                                        }) {
                                            Icon(
                                                Icons.Default.FileOpen,
                                                stringResource(id = R.string.select_file)
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }


            Box(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.End)
                    .padding(top = 8.dp)
            ) {
                TextButton(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    onClick = {
                        if (source == ImportSource.URL && url.isNotBlank()) {
                            showUrlConfirm = true
                        } else {
                            doImport()
                        }
                    }) {
                    Row {
                        Icon(Icons.AutoMirrored.Default.Input, stringResource(R.string.import_config))
                        Text(stringResource(id = R.string.import_config))
                    }
                }
            }

            // 网络导入前二次确认（导入的配置包含 JS 脚本，会在应用内执行）
            if (showUrlConfirm) {
                AppDialog(
                    onDismissRequest = { showUrlConfirm = false },
                    title = { Text(stringResource(id = R.string.import_from_url)) },
                    content = {
                        Text(url)
                    },
                    buttons = {
                        TextButton(onClick = { showUrlConfirm = false }) {
                            Text(stringResource(id = R.string.cancel))
                        }
                        TextButton(onClick = {
                            showUrlConfirm = false
                            doImport()
                        }) {
                            Text(stringResource(id = R.string.confirm))
                        }
                    }
                )
            }
        }
    }
}

data class ConfigModel(
    val isSelected: Boolean,
    val title: String,
    val subtitle: String,
    val data: Any,
)

@Composable
fun SelectImportConfigDialog(
    onDismissRequest: () -> Unit,
    models: List<ConfigModel>,
    onSelectedList: (list: List<Any>) -> Int,
) {
    val context = LocalContext.current
    val modelsState = remember { mutableStateListOf(*models.toTypedArray()) }
    AppDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(id = R.string.select_import)) },
        content = {
            LazyColumn {
                itemsIndexed(modelsState, key = { i, _ -> i }) { index, item ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .clip(MaterialTheme.shapes.small)
                            .clickable(role = Role.Checkbox) {
                                modelsState[index] = item.copy(isSelected = !item.isSelected)
                            }
                            .padding(vertical = 4.dp)
                    ) {
                        Checkbox(
                            checked = item.isSelected,
                            onCheckedChange = null,
                            modifier = Modifier.align(Alignment.CenterVertically)
                        )
                        Column(Modifier.padding(start = 4.dp)) {
                            Text(item.title, style = MaterialTheme.typography.titleMedium)
                            Text(item.subtitle, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        buttons = {
            TextButton(onClick = {
                val count =
                    onSelectedList.invoke(modelsState.filter { it.isSelected }.map { it.data })
                if (count > 0) {
                    onDismissRequest()
                    context.longToast(R.string.config_import_success_msg, count)
                }
            }) {
                Text(stringResource(id = R.string.import_config))
            }
        }
    )
}