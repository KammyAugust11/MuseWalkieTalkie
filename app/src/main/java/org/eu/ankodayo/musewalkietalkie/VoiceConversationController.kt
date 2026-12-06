package org.eu.ankodayo.musewalkietalkie

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import org.eu.ankodayo.musewalkietalkie.client.MockMuseConversationClient
import org.eu.ankodayo.musewalkietalkie.client.MuseConversationClient
import org.eu.ankodayo.musewalkietalkie.voice.BluetoothCallAudio
import org.eu.ankodayo.musewalkietalkie.voice.SpeechRecognizerWrapper
import org.eu.ankodayo.musewalkietalkie.voice.TextToSpeechWrapper
import kotlinx.coroutines.CancellationException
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
 *   LISTENING --(無言が続いた / 回復不能なエラー)--> IDLE
 *
 * マイクのミュートは「SPEAKING/SENDING/IDLE中はSpeechRecognizerWrapperを
 * 起動しない」ことで実現し、ハードウェア的なミュートAPIには依存しない。
 *
 * 状態の変更はすべてメインスレッドで行う（音声認識・音声合成のラッパーが
 * コールバックをメインスレッドに揃えて返す）。
 */
class VoiceConversationController(
    application: Application,
    private val client: MuseConversationClient = MockMuseConversationClient(),
) : AndroidViewModel(application) {

    companion object {
        const val RECORDING_TIME_LIMIT_MS = 60_000L
        private const val TICK_INTERVAL_MS = 200L

        /**
         * 読み上げ完了からマイクを開くまでの待ち時間。
         * 読み上げ完了の通知はスピーカーから音が出きるより少し早く届くため、
         * すぐにマイクを開くと自分の「オーバー」を拾って即送信してしまう。
         */
        private const val MIC_OPEN_DELAY_MS = 400L

        /** 何も聞き取れないターンがこの回数続いたら、会話を終えて待機に戻す。 */
        private const val MAX_EMPTY_TURNS = 2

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
    private val bluetoothCallAudio = BluetoothCallAudio(application)
    private var recordingTimeoutJob: Job? = null
    private var micOpenJob: Job? = null
    private var emptyTurnCount = 0

    init {
        textToSpeech.initialize { _, message ->
            if (message != null) {
                postError(message)
            }
        }
    }

    /**
     * マイク権限の確認結果を受け取る。
     * @param notifyIfDenied 拒否されていた場合にエラー表示を出すか
     *   （画面復帰時の再確認では毎回出さないようfalseを渡す）
     */
    fun onMicPermissionResult(granted: Boolean, notifyIfDenied: Boolean = true) {
        _uiState.update { it.copy(isMicPermissionGranted = granted) }
        if (!granted && notifyIfDenied) {
            postError("マイク権限がないため、録音を開始できません")
        }
    }

    /** 画面の「会話を開始」ボタン。IDLE状態からのみ有効。 */
    fun startConversation() {
        if (_uiState.value.conversationState != ConversationState.IDLE) return
        emptyTurnCount = 0
        // 会話がアクティブになる地点で、Bluetoothヘッドセットがあれば通話回線へ寄せる
        // （未接続・未許可なら何も起きず、従来動作のまま）。
        bluetoothCallAudio.start()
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
        cancelMicOpen()
        textToSpeech.stopSpeaking()
        transitionToListening()
    }

    // ---- SPEAKING -------------------------------------------------------
    private fun speak(text: String) {
        cancelMicOpen()
        // ここでerrorMessageを消さない（直前に出した「送信に失敗しました」等が
        // 画面に表示される前に消えてしまうため）。消すのは表示後のclearError()に任せる。
        _uiState.update { it.copy(conversationState = ConversationState.SPEAKING) }
        textToSpeech.speak(
            text,
            object : TextToSpeechWrapper.Listener {
                override fun onSpeakingFinished() {
                    // 読み上げ本文の末尾の「オーバー」が読了した = ユーザーへの発話権移譲。
                    // スピーカーの音が消えるのを少し待ってからマイクを開く。
                    scheduleMicOpen(MIC_OPEN_DELAY_MS)
                }

                override fun onSpeakingError(message: String) {
                    postError(message)
                    scheduleMicOpen(0L)
                }
            },
        )
    }

    private fun scheduleMicOpen(delayMs: Long) {
        cancelMicOpen()
        micOpenJob = viewModelScope.launch {
            if (delayMs > 0) delay(delayMs)
            micOpenJob = null
            // 待っている間に停止ボタン等で状態が変わっていたら何もしない。
            if (_uiState.value.conversationState == ConversationState.SPEAKING) {
                transitionToListening()
            }
        }
    }

    private fun cancelMicOpen() {
        micOpenJob?.cancel()
        micOpenJob = null
    }

    // ---- LISTENING --------------------------------------------------------
    private fun transitionToListening() {
        if (!_uiState.value.isMicPermissionGranted) {
            postError("マイク権限が必要です")
            bluetoothCallAudio.stop()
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
                    if (_uiState.value.conversationState != ConversationState.LISTENING) return
                    _uiState.update { it.copy(liveRecognizedText = text) }
                }

                override fun onUtteranceFinalized(finalUtterance: String) {
                    finalizeAndSend(finalUtterance)
                }

                override fun onError(message: String) {
                    if (_uiState.value.conversationState != ConversationState.LISTENING) return
                    postError(message)
                    // 回復不能なエラー（権限不足など）の場合は待機状態に戻す。
                    cancelRecordingTimeout()
                    speechRecognizer.stop()
                    bluetoothCallAudio.stop()
                    _uiState.update {
                        it.copy(conversationState = ConversationState.IDLE, liveRecognizedText = "")
                    }
                }
            },
        )
        // 開始時点でエラーになって待機に戻った場合は、タイマーを動かさない。
        if (_uiState.value.conversationState == ConversationState.LISTENING) {
            startRecordingTimeout()
        }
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
                // このジョブ自身をキャンセルしないよう、先に参照を外してから確定処理へ進む。
                recordingTimeoutJob = null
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

        if (trimmed.isEmpty()) {
            handleEmptyUtterance()
            return
        }

        emptyTurnCount = 0
        _uiState.update {
            it.copy(conversationState = ConversationState.SENDING, liveRecognizedText = "")
        }
        appendEntry(ConversationEntry.Speaker.USER, trimmed)
        viewModelScope.launch {
            val response = try {
                client.send(trimmed)
            } catch (e: CancellationException) {
                // 画面終了などによる中断。エラー扱いにせずそのまま終了する。
                throw e
            } catch (e: Exception) {
                postError("送信に失敗しました:${e.message}")
                "すみません、通信エラーが発生しました"
            }
            appendEntry(ConversationEntry.Speaker.ASSISTANT, response)
            speak(response)
        }
    }

    /**
     * 何も聞き取れなかったターンの処理。
     * 空の発話はMuseへ送らず、こちらで聞き返す。無言が続いた場合は
     * マイクを開け続けないよう、会話を終えて待機に戻す。
     */
    private fun handleEmptyUtterance() {
        emptyTurnCount += 1
        _uiState.update { it.copy(liveRecognizedText = "") }
        if (emptyTurnCount >= MAX_EMPTY_TURNS) {
            emptyTurnCount = 0
            appendEntry(
                ConversationEntry.Speaker.SYSTEM,
                "(発話がないため待機に戻りました。「会話を開始」で再開できます)",
            )
            bluetoothCallAudio.stop()
            _uiState.update { it.copy(conversationState = ConversationState.IDLE) }
            return
        }
        appendEntry(ConversationEntry.Speaker.SYSTEM, "(発話が認識できませんでした)")
        val retryPrompt = "聞き取れませんでした。もう一度お願いします"
        appendEntry(ConversationEntry.Speaker.ASSISTANT, retryPrompt)
        speak(retryPrompt)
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
        cancelMicOpen()
        speechRecognizer.stop()
        bluetoothCallAudio.stop()
        textToSpeech.shutdown()
    }
}
