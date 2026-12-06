package org.eu.ankodayo.musewalkietalkie.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.eu.ankodayo.musewalkietalkie.client.BridgeSettings

/**
 * 設定画面。Museとの橋渡しに関する設定を、アプリを作り直さずに変更できる。
 *
 * @param onUserAgentChanged ブラウザの名乗りを切り替えたときに呼ばれる（WebViewへ反映するため）
 */
@Composable
fun SettingsScreen(
    settings: BridgeSettings,
    onUserAgentChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var chatUrl by remember { mutableStateOf(settings.chatUrl) }
    var useMock by remember { mutableStateOf(settings.useMock) }
    var mobileChromeUa by remember { mutableStateOf(settings.useMobileChromeUserAgent) }
    var inputSelector by remember { mutableStateOf(settings.inputSelector) }
    var sendSelector by remember { mutableStateOf(settings.sendSelector) }
    var stopSelector by remember { mutableStateOf(settings.stopSelector) }
    var replySelector by remember { mutableStateOf(settings.replySelector) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text("接続先", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = chatUrl,
            onValueChange = { chatUrl = it },
            label = { Text("ウォーキー専用チャットのURL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "Muse画面で専用チャットを開き「この画面を専用チャットに設定」を押すと自動で入ります。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(16.dp))
        SwitchRow(
            title = "モックモード（開発用）",
            description = "あんこに接続せず、定型文を返します。",
            checked = useMock,
            onCheckedChange = {
                useMock = it
                settings.useMock = it
            },
        )
        SwitchRow(
            title = "モバイル版Chromeとして名乗る",
            description = "埋め込みブラウザを拒否するログイン用の回避策です。通常はオフのままにしてください。切り替え後はMuse画面で再読み込みが必要です。",
            checked = mobileChromeUa,
            onCheckedChange = {
                mobileChromeUa = it
                settings.useMobileChromeUserAgent = it
                onUserAgentChanged()
            },
        )

        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Text("セレクタ（空欄なら自動判定）", style = MaterialTheme.typography.titleMedium)
        Text(
            "Museの画面が変わって動かなくなったときに、ここを書き換えて直します。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        SelectorField("入力欄", inputSelector) { inputSelector = it }
        SelectorField("送信ボタン", sendSelector) { sendSelector = it }
        SelectorField("生成停止ボタン", stopSelector) { stopSelector = it }
        SelectorField("あんこの返事（1件分）", replySelector) { replySelector = it }

        Spacer(modifier = Modifier.height(16.dp))
        Button(
            onClick = {
                settings.chatUrl = chatUrl
                settings.inputSelector = inputSelector
                settings.sendSelector = sendSelector
                settings.stopSelector = stopSelector
                settings.replySelector = replySelector
                chatUrl = settings.chatUrl
                Toast.makeText(context, "保存しました", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("URLとセレクタを保存")
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SelectorField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    )
}
