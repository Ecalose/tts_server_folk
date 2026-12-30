package com.github.jing332.tts_server_android.compose.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.github.jing332.compose.widgets.DenseTextField
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.SystemTtsConfig

/**
 * 快节奏播放（去除静音）设置弹窗内容。
 * 顶部为总开关，下方为「最小静音时长」一个可调参数输入框。
 * 由 [PreferenceDialog] 承载弹窗容器。
 */
@Composable
fun SilenceSkipAudioDialogContent() {
    var enabled by remember { SystemTtsConfig.isSilenceSkipAudio }
    var minDurationMs by remember { SystemTtsConfig.silenceSkipMinDurationMs }

    // 用本地字符串作为输入框内容，输入时实时解析，避免非法输入直接写坏配置
    var minDurationText by remember { mutableStateOf(minDurationMs.toString()) }

    Column(Modifier.fillMaxWidth()) {
        // 总开关
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(id = R.string.silent_audio_enable),
                style = MaterialTheme.typography.titleMedium
            )
            Switch(
                checked = enabled,
                onCheckedChange = { enabled = it }
            )
        }

        // 最小静音时长（范围 150~2000）
        DenseTextField(
            value = minDurationText,
            onValueChange = {
                minDurationText = it.filter { c -> c.isDigit() }
                minDurationText.toIntOrNull()?.let { v -> minDurationMs = v.coerceIn(150, 2000) }
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(id = R.string.silent_audio_min_duration)) },
            supportingText = { Text(stringResource(id = R.string.silent_audio_min_duration_hint)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true
        )
    }
}
