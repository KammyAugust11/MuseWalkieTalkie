package org.eu.ankodayo.musewalkietalkie

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import org.eu.ankodayo.musewalkietalkie.client.MockMuseConversationClient
import org.eu.ankodayo.musewalkietalkie.client.MuseConversationClient
import org.eu.ankodayo.musewalkietalkie.voice.SpeechRecognizerWrapper
import org.eu.ankodayo.musewalkietalkie.voice.TextToSpeechWrapper
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 無線交信式・半二重音声会話の状態遷移とプロトコルロジックを一元管理するクラス。
 *
 * 状態遷移の概要:
 *   IDLE --(会話開始)--> SPEAKING --(「オーバー」読了)--> LISTENING
 *   LISTENING --(「オーバー」検出 / ボタン / 60秒タイムアウト)--> SENDING
 *   SENDING --(応答受信)--> SPEAKING（ループ）
 *
 * マイクのミュートは「SPEAKING/SENDING/IDLE中はSpeechRecognizerWrapperを
 * 起動しない」ことで実現し、ハードウェア的なミュートAPIには依存しない。
 */
class VoiceConversationController(
    application: Application,
    private val client: MuseConversationClient = MockMuseConversationClient(),
) : AndroidViewModel(application) {

    companion object {
        const val RECORDING_TIME_LIMIT_MS = 60_000L
        private const val TICK_INTERVAL_MS = 200L

        /**
         * 既定のViewModelファクトリでは (Application) のみのコンストラクタが
         * 探されるため、clientにデフォルト値がある本クラスは生成に失敗する。
         * MainActivityからはこのファクトリ経由で取得すること。
         */
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    VoiceConversationController(application) as T
            }
    }

    data class UiState(
        val conversationState: ConversationState = ConversationState.IDLE,
        val entries: List<ConversationEntry> = emptyList(),
        val liveRecognizedText: String = "",
        val remainingRecordingMs: Long = RECORDING_TIME_LIMIT_MS,
        val errorMessage: String? = null,
        val isMicPermissionGranted: Boolean = false,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val speechRecognizer = SpeechRecognizerWrapper(application)
    private val textToSpeech = TextToSpeechWrapper(application)
    private var recordingTimeoutJob: Job? = null

    init {
        textToSpeech.initialize { success ->
            if (!success) {
                postError("音声合成の初期化に失敗しました")
            }
        }
    }

    fun onMicPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(isMicPermissionGranted = granted) }
        if (!granted) {
            postError("マイク権限がないため、録音を開始できません")
        }
    }

    /** 画面の「会話を開始」ボタン。IDLE状態からのみ有効。 */
    fun startConversation() {
        if (_uiState.value.conversationState != ConversationState.IDLE) return
        val greeting = "こんにちは。Museです。ご用件をどうぞ"
        appendEntry(ConversationEntry.Speaker.ASSISTANT, greeting)
        speak(greeting)
    }

    /**
     * メインボタンのタップ処理。現在の状態によって意味が変わる：
     *  - LISTENING中: 手動で発話を確定して送信する（『オーバー』認識の逃げ道）
     *  - SPEAKING中: 読み上げを停止してLISTENINGへ（発話権をユーザーへ渡す）
     *  - IDLE/SENDING中: 何もしない（ボタンはUI側でdisabledにする）
     */
    fun onMainButtonPressed() {
        when (_uiState.value.conversationState) {
            ConversationState.LISTENING -> finalizeAndSend(speechRecognizer.currentAccumulatedText())
            ConversationState.SPEAKING -> stopSpeakingAndListen()
            else -> Unit
        }
    }

    private fun stopSpeakingAndListen() {
        textToSpeech.stopSpeaking()
        transitionToListening()
    }

    // ---- SPEAKING -------------------------------------------------------
    private fun speak(text: String) {
        _uiState.update {
            it.copy(conversationState = ConversationState.SPEAKING, errorMessage = null)
        }
        textToSpeech.speak(
            text,
            object : TextToSpeechWrapper.Listener {
                override fun onSpeakingFinished() {
                    // 読み上げ本文の末尾の「オーバー」が読了した = ユーザーへの発話権移譲。
                    transitionToListening()
                }

                override fun onSpeakingError(message: String) {
                    postError(message)
                    transitionToListening()
                }
            },
        )
    }

    // ---- LISTENING --------------------------------------------------------
    private fun transitionToListening() {
        if (!_uiState.value.isMicPermissionGranted) {
            postError("マイク権限が必要です")
            _uiState.update { it.copy(conversationState = ConversationState.IDLE) }
            return
        }
        _uiState.update {
            it.copy(
                conversationState = ConversationState.LISTENING,
                liveRecognizedText = "",
                remainingRecordingMs = RECORDING_TIME_LIMIT_MS,
            )
        }
        speechRecognizer.start(
            object : SpeechRecognizerWrapper.Listener {
                override fun onPartialText(text: String) {
                    _uiState.update { it.copy(liveRecognizedText = text) }
                }

                override fun onUtteranceFinalized(finalUtterance: String) {
                    finalizeAndSend(finalUtterance)
                }

                override fun onError(message: String) {
                    postError(message)
                    // 回復不能なエラー（権限不足など）の場合は待機状態に戻す。
                    _uiState.update { it.copy(conversationState = ConversationState.IDLE) }
                    cancelRecordingTimeout()
                }
            },
        )
        startRecordingTimeout()
    }

    private fun startRecordingTimeout() {
        cancelRecordingTimeout()
        recordingTimeoutJob = viewModelScope.launch {
            val tickCount = (RECORDING_TIME_LIMIT_MS / TICK_INTERVAL_MS).toInt()
            repeat(tickCount) { i ->
                delay(TICK_INTERVAL_MS)
                val remaining = RECORDING_TIME_LIMIT_MS - (i + 1) * TICK_INTERVAL_MS
                _uiState.update { it.copy(remainingRecordingMs = remaining.coerceAtLeast(0)) }
            }
            // 60秒経過：逃げ道としてここまでの認識内容を強制確定して送信する。
            if (_uiState.value.conversationState == ConversationState.LISTENING) {
                finalizeAndSend(speechRecognizer.currentAccumulatedText())
            }
        }
    }

    private fun cancelRecordingTimeout() {
        recordingTimeoutJob?.cancel()
        recordingTimeoutJob = null
    }

    // ---- SENDING ----------------------------------------------------------
    private fun finalizeAndSend(utterance: String) {
        if (_uiState.value.conversationState != ConversationState.LISTENING) {
            return
        }
        cancelRecordingTimeout()
        speechRecognizer.stop()
        val trimmed = utterance.trim()
        _uiState.update {
            it.copy(conversationState = ConversationState.SENDING, liveRecognizedText = "")
        }
        if (trimmed.isNotEmpty()) {
            appendEntry(ConversationEntry.Speaker.USER, trimmed)
        } else {
            appendEntry(ConversationEntry.Speaker.SYSTEM, "(発話が認識できませんでした)")
        }
        viewModelScope.launch {
            val response = try {
                client.send(trimmed)
            } catch (e: Exception) {
                postError("送信に失敗しました:${e.message}")
                "すみません、通信エラーが発生しました"
            }
            appendEntry(ConversationEntry.Speaker.ASSISTANT, response)
            speak(response)
        }
    }

    // ---- ヘルパー ----------------------------------------------------------
    private fun appendEntry(speaker: ConversationEntry.Speaker, text: String) {
        _uiState.update { it.copy(entries = it.entries + ConversationEntry(speaker, text)) }
    }

    private fun postError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        cancelRecordingTimeout()
        speechRecognizer.stop()
        textToSpeech.shutdown()
    }
}
