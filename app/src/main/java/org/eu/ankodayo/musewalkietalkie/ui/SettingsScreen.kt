package org.eu.ankodayo.musewalkietalkie.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog
import org.eu.ankodayo.musewalkietalkie.client.BridgeSettings
import org.eu.ankodayo.musewalkietalkie.voice.VoiceSettings

/**
 * 設定画面。Museとの橋渡しと音声まわりの設定を、アプリを作り直さずに変更できる。
 *
 * @param voiceSettings 音声まわりの試験用設定（切り替えは次のターンから反映される）
 * @param onUserAgentChanged ブラウザの名乗りを切り替えたときに呼ばれる（WebViewへ反映するため）
 */
@Composable
fun SettingsScreen(
    settings: BridgeSettings,
    voiceSettings: VoiceSettings,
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
    var keepCallRouteAlive by remember { mutableStateOf(voiceSettings.keepCallRouteAlive) }
    var playReadyTone by remember { mutableStateOf(voiceSettings.playReadyTone) }
    var useBiasingStrings by remember { mutableStateOf(voiceSettings.useBiasingStrings) }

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

        Spacer(modifier = Modifier.height(24.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Text("音声（試験用の切り替え）", style = MaterialTheme.typography.titleMedium)
        Text(
            "オンとオフで挙動を比べるためのスイッチです。通常はすべてオンのままにしてください。" +
                "切り替えは次のターンから反映されます。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        SwitchRow(
            title = "通話回線を保持する（無音再生）",
            description = "会話中、アプリ自身が無音を流し続けて、Bluetoothの通話回線が" +
                "音楽経路へ落ちるのを防ぎます。",
            checked = keepCallRouteAlive,
            onCheckedChange = {
                keepCallRouteAlive = it
                voiceSettings.keepCallRouteAlive = it
            },
        )
        SwitchRow(
            title = "録音開始の合図音",
            description = "マイクが実際に聞き始めた時点で短く鳴らします。" +
                "鳴ってから話し始めると、出だしが欠けにくくなります。",
            checked = playReadyTone,
            onCheckedChange = {
                playReadyTone = it
                voiceSettings.playReadyTone = it
            },
        )
        SwitchRow(
            title = "「オーバー」「あんこ」を優先語として渡す",
            description = "音声認識へ優先してほしい語を伝えます（Android 13以降）。" +
                "効くかどうかは端末の音声認識次第です。",
            checked = useBiasingStrings,
            onCheckedChange = {
                useBiasingStrings = it
                voiceSettings.useBiasingStrings = it
            },
        )

        Spacer(modifier = Modifier.height(24.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))
        DiagnosticLogSection()
    }
}

/**
 * 診断ログ表示。通話経路の再接続や認識の再開がどこで起きているかを
 * 実機で確認し、コピーして共有できるようにする（直近600件、メモリ保持）。
 */
@Composable
private fun DiagnosticLogSection() {
    val context = LocalContext.current
    val entries by DiagnosticLog.entries.collectAsState()
    val logScrollState = rememberScrollState()
    // 新しい記録が増えたら末尾へ寄せる（会話しながら開いた場合用）。
    LaunchedEffect(entries.size) {
        logScrollState.scrollTo(logScrollState.maxValue)
    }

    Text("診断ログ", style = MaterialTheme.typography.titleMedium)
    Text(
        "会話中の状態遷移・Bluetooth通話経路・音声認識・読み上げ・送信の記録です。" +
            "不安定な挙動があったら、ここをコピーして共有してください（本文の全文は入りません）。" +
            "TURN の行が1ターンごとのまとめです。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth()) {
        Button(
            onClick = {
                val clipboard =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(
                    ClipData.newPlainText("MuseWalkieTalkie診断ログ", DiagnosticLog.snapshotText()),
                )
                Toast.makeText(context, "診断ログをコピーしました", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.weight(1f),
        ) {
            Text("ログをコピー")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(
            onClick = { DiagnosticLog.clear() },
            modifier = Modifier.weight(1f),
        ) {
            Text("ログを消去")
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(320.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .verticalScroll(logScrollState)
            .padding(8.dp),
    ) {
        Text(
            text = if (entries.isEmpty()) {
                "（まだ記録がありません。会話をすると記録されます）"
            } else {
                entries.joinToString("\n")
            },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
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
