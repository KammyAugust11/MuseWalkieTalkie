package org.eu.ankodayo.musewalkietalkie.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.eu.ankodayo.musewalkietalkie.client.WebViewMuseConversationClient

/**
 * Muse画面。MuseのWeb画面そのもの（WebView）と、操作用のボタン列を表示する。
 *
 * 用途：ログイン、承認などMuse側で必要な操作、ウォーキー専用チャットの指定、
 * 橋渡しが壊れたときの調査（画面構造の採取）。
 *
 * 重要：このComposableは他のタブを表示している間も画面から外さないこと。
 * WebViewが画面から外れるとページ内の処理が止められ、返事を拾えなくなる。
 * 他のタブは、この上に不透明な面を重ねて表示する（MainActivity参照）。
 */
@Composable
fun MuseWebScreen(
    client: WebViewMuseConversationClient,
    modifier: Modifier = Modifier,
) {
    val status by client.status.collectAsStateWithLifecycle()
    val generation by client.webViewGeneration.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp),
        ) {
            TextButton(onClick = { client.reload() }) { Text("再読み込み") }
            TextButton(onClick = { client.openChat() }) { Text("専用チャットを開く") }
            TextButton(
                onClick = {
                    val saved = client.saveCurrentPageAsChat()
                    val message = if (saved) {
                        "この画面をウォーキー専用チャットに設定しました"
                    } else {
                        "Museのチャット画面を開いた状態で押してください"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                },
            ) { Text("この画面を専用チャットに設定") }
            TextButton(
                onClick = {
                    scope.launch {
                        val captured = client.captureDom()
                        shareCapturedText(context, captured)
                    }
                },
            ) { Text("画面構造を採取") }
        }
        if (status.isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            text = status.url,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        if (status.notice.isNotEmpty()) {
            Text(
                text = status.notice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        // WebViewの描画プロセスが落ちた場合は generation が変わり、ここが作り直される。
        key(generation) {
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { viewContext ->
                    WebView(viewContext).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        client.attach(this)
                    }
                },
                onRelease = { webView ->
                    client.detach(webView)
                    webView.destroy()
                },
            )
        }
    }
}

/** 採取した画面構造をクリップボードに入れ、共有メニューを開く。 */
private fun shareCapturedText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("MuseWalkieTalkie capture", text))
    Toast.makeText(context, "採取結果をコピーしました（${text.length}文字）", Toast.LENGTH_SHORT).show()
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "MuseWalkieTalkie 画面構造の採取")
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, "採取結果を共有"))
}
