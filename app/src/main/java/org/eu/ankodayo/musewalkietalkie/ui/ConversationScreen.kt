package org.eu.ankodayo.musewalkietalkie.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.eu.ankodayo.musewalkietalkie.ConversationEntry
import org.eu.ankodayo.musewalkietalkie.ConversationState
import org.eu.ankodayo.musewalkietalkie.R
import org.eu.ankodayo.musewalkietalkie.VoiceConversationController

/**
 * 会話画面のトップレベルComposable。
 *
 * 画面構成：
 *  1. 状態表示（StatusBanner）
 *  2. 会話ログ（ConversationLog, スクロール可）
 *  3. 録音残り時間（LISTENING中のみ表示）
 *  4. メインボタン（状態により機能が変わる）
 *  5. クレジットフッター
 */
@Composable
fun ConversationScreen(
    uiState: VoiceConversationController.UiState,
    onStartConversation: () -> Unit,
    onMainButtonPressed: () -> Unit,
    onErrorShown: () -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.errorMessage) {
        uiState.errorMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            onErrorShown()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) { Snackbar(it) } },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
        ) {
            StatusBanner(uiState.conversationState)
            Spacer(modifier = Modifier.height(12.dp))
            ConversationLog(
                entries = uiState.entries,
                liveRecognizedText = uiState.liveRecognizedText,
                conversationState = uiState.conversationState,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.height(12.dp))
            if (uiState.conversationState == ConversationState.LISTENING) {
                RecordingTimer(remainingMs = uiState.remainingRecordingMs)
                Spacer(modifier = Modifier.height(8.dp))
            }
            MainActionArea(
                conversationState = uiState.conversationState,
                onStartConversation = onStartConversation,
                onMainButtonPressed = onMainButtonPressed,
            )
            Spacer(modifier = Modifier.height(10.dp))
            CreditFooter()
        }
    }
}

@Composable
private fun CreditFooter() {
    Text(
        text = "${stringResource(R.string.credit_created)} / ${stringResource(R.string.credit_produced)}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun StatusBanner(state: ConversationState) {
    val (label, color, icon) = when (state) {
        ConversationState.IDLE -> Triple("待機中", MaterialTheme.colorScheme.surfaceVariant, Icons.Filled.MicOff)
        ConversationState.SPEAKING -> Triple("読み上げ中…", MaterialTheme.colorScheme.primaryContainer, Icons.Filled.VolumeUp)
        ConversationState.LISTENING -> Triple("録音中（『オーバー』で送信）", MaterialTheme.colorScheme.errorContainer, Icons.Filled.Mic)
        ConversationState.SENDING -> Triple("送信中…", MaterialTheme.colorScheme.secondaryContainer, Icons.Filled.Send)
    }
    Surface(
        color = color,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = label)
            Spacer(modifier = Modifier.width(12.dp))
            Text(text = label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ConversationLog(
    entries: List<ConversationEntry>,
    liveRecognizedText: String,
    conversationState: ConversationState,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val showLive = conversationState == ConversationState.LISTENING && liveRecognizedText.isNotBlank()
    LaunchedEffect(entries.size, liveRecognizedText) {
        val lastIndex = entries.size - 1 + if (showLive) 1 else 0
        if (lastIndex >= 0) listState.animateScrollToItem(lastIndex)
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(entries) { entry -> ConversationBubble(entry) }
        if (showLive) {
            item {
                ConversationBubble(
                    ConversationEntry(ConversationEntry.Speaker.USER, "$liveRecognizedText…"),
                    isLive = true,
                )
            }
        }
    }
}

@Composable
private fun ConversationBubble(entry: ConversationEntry, isLive: Boolean = false) {
    val isUser = entry.speaker == ConversationEntry.Speaker.USER
    val isSystem = entry.speaker == ConversationEntry.Speaker.SYSTEM
    val containerColor = when {
        isSystem -> MaterialTheme.colorScheme.surfaceVariant
        isUser -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (isUser && !isSystem) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = containerColor),
            shape = RoundedCornerShape(14.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(
                    text = speakerLabel(entry.speaker),
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = 0.8f),
                )
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = contentColor,
                    fontWeight = if (isLive) FontWeight.Light else FontWeight.Normal,
                )
            }
        }
    }
}

private fun speakerLabel(speaker: ConversationEntry.Speaker): String = when (speaker) {
    ConversationEntry.Speaker.USER -> "あなた"
    ConversationEntry.Speaker.ASSISTANT -> "Muse"
    ConversationEntry.Speaker.SYSTEM -> "システム"
}

@Composable
private fun RecordingTimer(remainingMs: Long) {
    val totalSeconds = (remainingMs / 1000).coerceAtLeast(0)
    val progress = (remainingMs.toFloat() / VoiceConversationController.RECORDING_TIME_LIMIT_MS).coerceIn(0f, 1f)
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "自動送信まで${totalSeconds}秒",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(modifier = Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp),
            color = if (totalSeconds <= 10) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * メインボタン領域。状態により表示とハンドラの意味が変化する：
 *  - IDLE     : 「会話を開始」（startConversationへ）
 *  - SPEAKING : 「停止（オーバー）」（読み上げ停止 → LISTENINGへ）
 *  - LISTENING: 「送信（オーバー）」（手動確定送信の逃げ道）
 *  - SENDING  : ボタン無効化 + 送信中インジケータ
 */
@Composable
private fun MainActionArea(
    conversationState: ConversationState,
    onStartConversation: () -> Unit,
    onMainButtonPressed: () -> Unit,
) {
    when (conversationState) {
        ConversationState.IDLE -> {
            BigActionButton(
                text = "会話を開始",
                icon = Icons.Filled.PlayArrow,
                containerColor = MaterialTheme.colorScheme.primary,
                onClick = onStartConversation,
            )
        }
        ConversationState.SPEAKING -> {
            BigActionButton(
                text = "停止（オーバー）",
                icon = Icons.Filled.Pause,
                containerColor = MaterialTheme.colorScheme.tertiary,
                onClick = onMainButtonPressed,
            )
        }
        ConversationState.LISTENING -> {
            BigActionButton(
                text = "送信（オーバー）",
                icon = Icons.Filled.Send,
                containerColor = MaterialTheme.colorScheme.error,
                onClick = onMainButtonPressed,
            )
        }
        ConversationState.SENDING -> {
            BigActionButton(
                text = "送信中…",
                icon = Icons.Filled.Send,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                onClick = {},
                enabled = false,
            )
        }
    }
}

@Composable
private fun BigActionButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    containerColor: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = containerColor),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp),
    ) {
        Icon(icon, contentDescription = text, modifier = Modifier.size(28.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Text(text = text, style = MaterialTheme.typography.titleLarge)
    }
}
