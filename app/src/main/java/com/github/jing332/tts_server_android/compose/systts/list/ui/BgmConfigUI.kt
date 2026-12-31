package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.core.net.toUri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.github.jing332.common.utils.AudioDocumentUtils.documentDisplayName
import com.github.jing332.common.utils.AudioDocumentUtils.listAudioDocuments
import com.github.jing332.common.utils.FileUtils.audioList
import com.github.jing332.common.utils.toScale
import com.github.jing332.common.utils.toast
import com.github.jing332.compose.ComposeExtensions.clickableRipple
import com.github.jing332.compose.widgets.AppSelectionDialog
import com.github.jing332.compose.widgets.LabelSlider
import com.github.jing332.database.entities.systts.BgmConfiguration
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.systts.list.ui.widgets.BasicInfoEditScreen
import com.github.jing332.tts_server_android.ui.ExoPlayerActivity
import com.github.jing332.tts_server_android.ui.view.AppDialogs.displayErrorDialog
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import java.io.File

class BgmConfigUI : IConfigUI() {
    override val showSpeechEdit: Boolean = false

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun FullEditScreen(
        modifier: Modifier,
        systemTts: SystemTtsV2,
        onSystemTtsChange: (SystemTtsV2) -> Unit,
        onSave: () -> Unit,
        onCancel: () -> Unit,
        content: @Composable () -> Unit,
    ) {
        val config = systemTts.config as BgmConfiguration

        val context = LocalContext.current

        // SAF 选择（文档/文件夹树），不再需要全文件访问权限
        fun addMusicEntry(uri: Uri) {
            // 持久化读取授权：应用重启后 BGM 仍可播放。
            // 部分 provider（三方文件管理器/网盘）不支持持久授权会抛异常，
            // 这里单独吞掉：本次会话仍可读，不能因为这一步失败就把条目丢掉。
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.onFailure {
                Log.w("BgmConfigUI", "takePersistableUriPermission failed: $uri", it)
            }

            if (config.musicList.contains(uri.toString())) return
            onSystemTtsChange(
                systemTts.copy(
                    config = config.copy(
                        musicList = config.musicList.toMutableList().apply { add(uri.toString()) }
                    )
                )
            )
        }

        val filePicker =
            rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocument()) {
                it?.let { uri -> addMusicEntry(uri) }
            }
        val dirPicker =
            rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocumentTree()) {
                it?.let { uri -> addMusicEntry(uri) }
            }

        var showMusicList by remember { mutableStateOf("") }
        if (showMusicList != "") {
            val audioEntries: List<Pair<Uri, String>> = remember(showMusicList) {
                try {
                    when {
                        // SAF 条目
                        showMusicList.startsWith("content://") -> {
                            val uri = Uri.parse(showMusicList)
                            if (DocumentsContract.isTreeUri(uri)) {
                                context.listAudioDocuments(uri)
                            } else {
                                listOf(uri to context.documentDisplayName(uri))
                            }
                        }

                        // 旧版本绝对路径
                        else -> File(showMusicList).audioList().map { it.toUri() to it.name }
                    }
                } catch (e: Exception) {
                    context.displayErrorDialog(e)
                    emptyList()
                }
            }

            if (audioEntries.isNotEmpty()) {
                val titleText = remember(showMusicList) {
                    if (showMusicList.startsWith("content://")) {
                        context.documentDisplayName(Uri.parse(showMusicList))
                    } else {
                        showMusicList
                    }
                }
                AppSelectionDialog(
                    onDismissRequest = { showMusicList = "" },
                    title = { Text(titleText) },
                    value = Any(),
                    values = audioEntries,
                    entries = audioEntries.map { it.second },
                    onClick = { value, _ ->
                        context.startActivity(Intent(context, ExoPlayerActivity::class.java).apply {
                            action = Intent.ACTION_VIEW
                            data = (value as Pair<Uri, String>).first
                        })
                    }
                )
            }
        }

        val saveSignal = remember { mutableStateOf<(() -> Unit)?>(null) }
        DefaultFullEditScreen(
            modifier,
            title = stringResource(id = R.string.edit_bgm_tts),
            verticalScrollEnabled = false,
            onCancel = onCancel,
            onSave = {
                saveSignal.value?.invoke()
                onSave()
            }
        ) {
            BasicInfoEditScreen(
                modifier = Modifier.padding(8.dp),
                systemTts = systemTts,
                onSystemTtsChange = onSystemTtsChange
            )

            ParamsEditScreen(
                modifier = Modifier
                    .fillMaxWidth(),
                systemTts = systemTts,
                onSystemTtsChange = onSystemTtsChange
            )

            OutlinedCard(
                Modifier
                    .fillMaxWidth()
                    .padding(8.dp)
            ) {
                FilesAccessPermissionContent(Modifier.fillMaxWidth())

                Row(
                    Modifier.align(Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                        filePicker.launch(arrayOf("audio/*"))
                    }) {
                        Icon(Icons.Default.AudioFile, stringResource(R.string.add_file))
                        Text(stringResource(id = R.string.add_file))
                    }
                    VerticalDivider(Modifier.height(16.dp))
                    TextButton(onClick = {
                        dirPicker.launch(null)
                    }) {
                        Icon(Icons.Default.CreateNewFolder, stringResource(R.string.add_folder))
                        Text(stringResource(id = R.string.add_folder))
                    }
                }

                LazyColumn(
                    Modifier
                        .padding(8.dp)
                ) {
                    items(config.musicList) { item ->
                        val displayName = remember(item) {
                            if (item.startsWith("content://"))
                                runCatching { context.documentDisplayName(Uri.parse(item)) }
                                    .getOrDefault(item)
                            else item
                        }
                        Row(
                            Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickableRipple {
                                    showMusicList = item
                                }
                        ) {
                            Text(
                                displayName,
                                modifier = Modifier.weight(1f),
                                lineHeight = LocalTextStyle.current.lineHeight * 0.8
                            )
                            IconButton(onClick = {
                                onSystemTtsChange(
                                    systemTts.copy(
                                        config = config.copy(
                                            musicList = config.musicList.toMutableList()
                                                .apply { remove(item) }
                                        ),
                                    )
                                )
                            }) {
                                Icon(
                                    Icons.Default.DeleteForever,
                                    stringResource(id = R.string.delete),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    override fun ParamsEditScreen(
        modifier: Modifier,
        systemTts: SystemTtsV2,
        onSystemTtsChange: (SystemTtsV2) -> Unit,
    ) {
        val config = systemTts.config as BgmConfiguration

        val volStr =
            stringResource(
                id = R.string.label_speech_volume,
                if (config.volume == 0f) stringResource(id = R.string.follow) else config.volume.toString()
            )
        LabelSlider(
            modifier = modifier.padding(vertical = 12.dp),
            text = volStr, value = config.volume.toFloat(),
            onValueChange = {
                onSystemTtsChange(systemTts.copy(config = config.copy(volume = it.toScale(2))))
            }, valueRange = 0f..1f
        )
    }

    @OptIn(ExperimentalPermissionsApi::class)
    @Composable
    private fun FilesAccessPermissionContent(modifier: Modifier = Modifier) {
        // SAF 选择（文档/文件夹树）不需要全文件访问权限（MANAGE_EXTERNAL_STORAGE）。
        // 权限仅用于兼容旧版本以绝对路径保存的 BGM：
        val context = LocalContext.current

        @Composable
        fun ColumnScope.warnButton(text: String, onClick: () -> Unit) {
            FilledTonalButton(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = 8.dp),
                onClick = onClick,
                content = {
                    Text(
                        text,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            )
        }

        Column(modifier) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { // A13+
                val audioPermission =
                    rememberPermissionState(Manifest.permission.READ_MEDIA_AUDIO)
                if (!audioPermission.status.isGranted)
                    warnButton(text = stringResource(R.string.grant_permission_audio_file)) {
                        audioPermission.launchPermissionRequest()
                    }
            } else {
                val storagePermission =
                    rememberPermissionState(Manifest.permission.READ_EXTERNAL_STORAGE)
                if (!storagePermission.status.isGranted)
                    warnButton(text = stringResource(R.string.grant_permission_storage_file)) {
                        storagePermission.launchPermissionRequest()
                    }
            }
        }
    }

}