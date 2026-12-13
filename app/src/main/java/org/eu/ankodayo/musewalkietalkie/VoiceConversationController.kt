package org.eu.ankodayo.musewalkietalkie

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import org.eu.ankodayo.musewalkietalkie.client.BridgeSettings
import org.eu.ankodayo.musewalkietalkie.client.MockMuseConversationClient
import org.eu.ankodayo.musewalkietalkie.client.MuseBridgeException
import org.eu.ankodayo.musewalkietalkie.client.MuseConversationClient
import org.eu.ankodayo.musewalkietalkie.client.WebViewMuseConversationClient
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
 *   SENDING --(ログイン切れ等、Muse画面での操作が必要な失敗)--> SPEAKING(案内) --> IDLE
 *
 * 送信先は設定で切り替わる：
 *   - 通常: [WebViewMuseConversationClient]（MuseのWeb画面経由で本物のあんこへ）
 *   - 開発用: [MockMuseConversationClient]（定型文。設定画面で明示的に選んだ場合のみ）
 * 実接続が失敗してもモックへ自動で切り替えることはしない（偽の返事が
 * あんこの声として読み上げられるのを防ぐため）。
 *
 * マイクのミュートは「SPEAKING/SENDING/IDLE中はSpeechRecognizerWrapperを
 * 起動しない」ことで実現し、ハードウェア的なミュートAPIには依存しない。
 *
 * 状態の変更はすべてメインスレッドで行う（音声認識・音声合成のラッパーが
 * コールバックをメインスレッドに揃えて返す）。
 */
class VoiceConversationController(
    application: Application,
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

        /** 読み上げる返事の最大文字数。超えた分は省略して画面で読んでもらう。 */
        private const val MAX_SPOKEN_CHARS = 1_200

        private val URL_PATTERN = Regex("https?://\\S+")

        /** MainActivityからはこのファクトリ経由で取得すること。 */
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
        /**
         * Muse画面への切り替え要求。値が増えるたびに画面側がMuse画面のタブへ切り替える
         * （ログイン切れなど、利用者の操作が必要な失敗のとき）。
         */
        val museTabRequest: Int = 0,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** 橋渡しの設定（専用チャットのURL、セレクタ、モック切り替え）。 */
    val bridgeSettings = BridgeSettings(application)

    /** 実接続。WebView本体は画面側（MainActivity）が作って預ける。 */
    val museClient = WebViewMuseConversationClient(bridgeSettings)

    private val mockClient = MockMuseConversationClient()

    /** いまの設定での送信先。 */
    private val client: MuseConversationClient
        get() = if (bridgeSettings.useMock) mockClient else museClient

    private val speechRecognizer = SpeechRecognizerWrapper(application)
    private val textToSpeech = TextToSpeechWrapper(application)
    private val bluetoothCallAudio = BluetoothCallAudio(application)
    private var recordingTimeoutJob: Job? = null
    private var micOpenJob: Job? = null
    private var startJob: Job? = null
    private var emptyTurnCount = 0

    /** いまの読み上げが終わったら、録音に移らず待機へ戻るかどうか。 */
    private var idleAfterSpeaking = false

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
        DiagnosticLog.add("STATE", "startConversation requested mock=${bridgeSettings.useMock}")
        if (_uiState.value.conversationState != ConversationState.IDLE) return
        if (startJob?.isActive == true) return // 接続確認中の二度押しを無視する
        startJob = viewModelScope.launch {
            // 先にMuse側と会話できる状態かを確かめる（ログイン切れ・画面変更の検出）。
            DiagnosticLog.add("WEB", "preflight start")
            val problem = client.preflight()
            DiagnosticLog.add("WEB", "preflight result=${problem?.kind ?: "ok"}")
            if (_uiState.value.conversationState != ConversationState.IDLE) return@launch
            if (problem != null) {
                appendEntry(ConversationEntry.Speaker.SYSTEM, "(${problem.spokenMessage})")
                postError(problem.spokenMessage)
                requestMuseTab()
                return@launch
            }
            emptyTurnCount = 0
            // 会話がアクティブになる地点で、Bluetoothヘッドセットがあれば通話回線へ寄せる
            // （未接続・未許可なら何も起きず、従来動作のまま）。
            // setCommunicationDeviceの成功はSCO接続完了を意味しないため、
            // 通信デバイスの確定を待ってから案内を読み上げる。タイムアウトしても
            // 会話は止めず、そのまま進む（診断ログに残る）。
            val routeConfirmed = bluetoothCallAudio.startAndAwaitConfirmation()
            DiagnosticLog.add("STATE", "call route confirmed=$routeConfirmed")
            if (_uiState.value.conversationState != ConversationState.IDLE) {
                bluetoothCallAudio.stop()
                return@launch
            }
            // この案内はアプリ自身の声であり、あんこの発言ではないのでシステム扱いで記録する。
            val greeting = if (bridgeSettings.useMock) {
                "モックモードです。あんこには接続していません。ご用件をどうぞ"
            } else {
                "あんこに接続しました。ご用件をどうぞ"
            }
            appendEntry(ConversationEntry.Speaker.SYSTEM, greeting)
            speak(greeting)
        }
    }

    /**
     * メインボタンのタップ処理。現在の状態によって意味が変わる：
     *  - LISTENING中: 手動で発話を確定して送信する（『オーバー』認識の逃げ道）
     *  - SPEAKING中: 読み上げを停止してLISTENINGへ（発話権をユーザーへ渡す）
     *  - IDLE/SENDING中: 何もしない（ボタンはUI側でdisabledにする）
     */
    fun onMainButtonPressed() {
        DiagnosticLog.add("STATE", "main button in ${_uiState.value.conversationState}")
        when (_uiState.value.conversationState) {
            ConversationState.LISTENING -> finalizeAndSend(speechRecognizer.currentAccumulatedText())
            ConversationState.SPEAKING -> stopSpeakingAndListen()
            else -> Unit
        }
    }

    private fun stopSpeakingAndListen() {
        cancelMicOpen()
        textToSpeech.stopSpeaking()
        if (idleAfterSpeaking) {
            // 会話終了の案内を止めた場合は、録音に移らずそのまま待機へ戻る。
            goIdle()
        } else {
            transitionToListening()
        }
    }

    /** 会話を終えて待機に戻る。 */
    private fun goIdle() {
        idleAfterSpeaking = false
        cancelMicOpen()
        cancelRecordingTimeout()
        bluetoothCallAudio.stop()
        transition(ConversationState.IDLE, "goIdle") { it.copy(liveRecognizedText = "") }
    }

    // ---- SPEAKING -------------------------------------------------------
    /**
     * @param thenIdle true の場合、「オーバー」を付けずに読み上げ、読了後は録音に
     *   移らず待機へ戻る（会話を続けられない失敗の案内用）。
     */
    private fun speak(text: String, thenIdle: Boolean = false) {
        cancelMicOpen()
        idleAfterSpeaking = thenIdle
        // ここでerrorMessageを消さない（直前に出した「送信に失敗しました」等が
        // 画面に表示される前に消えてしまうため）。消すのは表示後のclearError()に任せる。
        transition(ConversationState.SPEAKING, "speak len=${text.length} thenIdle=$thenIdle")
        // 読み上げ前に通話経路を実測し、外れていれば開き直す
        // （2回目以降の読み上げが音楽経路へ落ちる症状への対策）。
        bluetoothCallAudio.reassert()
        textToSpeech.speak(
            text,
            object : TextToSpeechWrapper.Listener {
                override fun onSpeakingFinished() {
                    if (thenIdle) {
                        if (_uiState.value.conversationState == ConversationState.SPEAKING) goIdle()
                        return
                    }
                    // 読み上げ本文の末尾の「オーバー」が読了した = ユーザーへの発話権移譲。
                    // スピーカーの音が消えるのを少し待ってからマイクを開く。
                    scheduleMicOpen(MIC_OPEN_DELAY_MS)
                }

                override fun onSpeakingError(message: String) {
                    postError(message)
                    if (thenIdle) {
                        if (_uiState.value.conversationState == ConversationState.SPEAKING) goIdle()
                        return
                    }
                    scheduleMicOpen(0L)
                }
            },
            appendEndKeyword = !thenIdle,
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
            transition(ConversationState.IDLE, "mic permission missing")
            return
        }
        transition(ConversationState.LISTENING, "mic open") {
            it.copy(liveRecognizedText = "", remainingRecordingMs = RECORDING_TIME_LIMIT_MS)
        }
        // 録音開始前にも通話経路を実測し、外れていれば開き直す
        // （読み上げ中・認識セッション終了時に経路が外れることがあるため）。
        bluetoothCallAudio.reassert()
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
                    transition(ConversationState.IDLE, "asr fatal error") {
                        it.copy(liveRecognizedText = "")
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
            DiagnosticLog.add("STATE", "recording timeout (60s)")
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
        DiagnosticLog.add(
            "STATE",
            "finalizeAndSend len=${trimmed.length} tail=「${DiagnosticLog.tail(trimmed)}」",
        )

        if (trimmed.isEmpty()) {
            handleEmptyUtterance()
            return
        }

        emptyTurnCount = 0
        transition(ConversationState.SENDING, "send len=${trimmed.length}") {
            it.copy(liveRecognizedText = "")
        }
        appendEntry(ConversationEntry.Speaker.USER, trimmed)
        viewModelScope.launch {
            DiagnosticLog.add("WEB", "send start len=${trimmed.length} mock=${bridgeSettings.useMock}")
            val response = try {
                client.send(trimmed)
            } catch (e: CancellationException) {
                // 画面終了などによる中断。エラー扱いにせずそのまま終了する。
                throw e
            } catch (e: MuseBridgeException) {
                DiagnosticLog.add("WEB", "send failed kind=${e.kind}")
                handleBridgeFailure(e)
                return@launch
            } catch (e: Exception) {
                handleBridgeFailure(
                    MuseBridgeException(
                        MuseBridgeException.Kind.NOT_SENT,
                        "送信に失敗しました。Muse画面を確認してください",
                        e.message.orEmpty(),
                    ),
                )
                return@launch
            }
            DiagnosticLog.add("WEB", "reply received len=${response.length}")
            if (response.isBlank()) {
                handleBridgeFailure(
                    MuseBridgeException(MuseBridgeException.Kind.NO_REPLY, "あんこから応答がありません"),
                )
                return@launch
            }
            // 画面の記録には返事をそのまま残し、読み上げにはURL等を整えたものを使う。
            appendEntry(ConversationEntry.Speaker.ASSISTANT, response)
            speak(toSpokenText(response))
        }
    }

    /**
     * Museとの橋渡しが失敗したときの処理。失敗の種類ごとに違う文言を読み上げる。
     *  - 返事が来ないだけ: 案内を読み上げて録音に戻る（会話は続ける）
     *  - 利用者の操作が必要: 案内を読み上げて待機に戻り、Muse画面へ切り替える
     * いずれの場合も、モックの返事で代用することはしない。
     */
    private fun handleBridgeFailure(error: MuseBridgeException) {
        appendEntry(ConversationEntry.Speaker.SYSTEM, "(${error.spokenMessage})")
        postError(error.spokenMessage)
        if (error.needsUserAction) {
            requestMuseTab()
            speak(error.spokenMessage, thenIdle = true)
        } else {
            speak("${error.spokenMessage}。もう一度どうぞ")
        }
    }

    private fun requestMuseTab() {
        _uiState.update { it.copy(museTabRequest = it.museTabRequest + 1) }
    }

    /** 返事を読み上げ向けに整える（URLを読み上げない、長すぎる返事は途中まで）。 */
    private fun toSpokenText(reply: String): String {
        val withoutUrls = URL_PATTERN.replace(reply, "リンク")
        return if (withoutUrls.length > MAX_SPOKEN_CHARS) {
            withoutUrls.take(MAX_SPOKEN_CHARS) + "。続きは画面で確認してください"
        } else {
            withoutUrls
        }
    }

    /**
     * 何も聞き取れなかったターンの処理。
     * 空の発話はMuseへ送らず、こちらで聞き返す。無言が続いた場合は
     * マイクを開け続けないよう、会話を終えて待機に戻す。
     */
    private fun handleEmptyUtterance() {
        DiagnosticLog.add("STATE", "empty utterance count=${emptyTurnCount + 1}")
        emptyTurnCount += 1
        _uiState.update { it.copy(liveRecognizedText = "") }
        if (emptyTurnCount >= MAX_EMPTY_TURNS) {
            emptyTurnCount = 0
            appendEntry(
                ConversationEntry.Speaker.SYSTEM,
                "(発話がないため待機に戻りました。「会話を開始」で再開できます)",
            )
            bluetoothCallAudio.stop()
            transition(ConversationState.IDLE, "empty turns limit")
            return
        }
        // 聞き返しはアプリ自身の声なので、あんこの発言としては記録しない。
        appendEntry(ConversationEntry.Speaker.SYSTEM, "(発話が認識できませんでした)")
        speak("聞き取れませんでした。もう一度お願いします")
    }

    // ---- ヘルパー ----------------------------------------------------------
    /** 状態遷移を診断ログに残してからUI状態を更新する。 */
    private fun transition(
        to: ConversationState,
        reason: String,
        extra: (UiState) -> UiState = { it },
    ) {
        val from = _uiState.value.conversationState
        if (from != to) {
            DiagnosticLog.add("STATE", "$from -> $to ($reason)")
        }
        _uiState.update { extra(it.copy(conversationState = to)) }
    }

    private fun appendEntry(speaker: ConversationEntry.Speaker, text: String) {
        _uiState.update { it.copy(entries = it.entries + ConversationEntry(speaker, text)) }
    }

    private fun postError(message: String) {
        DiagnosticLog.add("STATE", "error: $message")
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        cancelRecordingTimeout()
        cancelMicOpen()
        startJob?.cancel()
        speechRecognizer.stop()
        bluetoothCallAudio.stop()
        textToSpeech.shutdown()
    }
}
