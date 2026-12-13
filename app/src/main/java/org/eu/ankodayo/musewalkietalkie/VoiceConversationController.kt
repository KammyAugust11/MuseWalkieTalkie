package org.eu.ankodayo.musewalkietalkie

import android.app.Application
import android.os.SystemClock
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
import org.eu.ankodayo.musewalkietalkie.voice.CueTone
import org.eu.ankodayo.musewalkietalkie.voice.SherpaModelFiles
import org.eu.ankodayo.musewalkietalkie.voice.SherpaOnnxSpeechEngine
import org.eu.ankodayo.musewalkietalkie.voice.SpeechEngine
import org.eu.ankodayo.musewalkietalkie.voice.SpeechRecognizerWrapper
import org.eu.ankodayo.musewalkietalkie.voice.TextToSpeechWrapper
import org.eu.ankodayo.musewalkietalkie.voice.VoiceSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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
 * マイクのミュートは「SPEAKING/SENDING/IDLE中は音声認識を起動しない」ことで
 * 実現し、ハードウェア的なミュートAPIには依存しない。
 *
 * Bluetoothの通話回線は会話のあいだ張りっぱなしにし（[BluetoothCallAudio]）、
 * 読み上げ・録音を始める前には、回線が実際に張られるのを少しだけ待つ
 * （張られる前に始めると出だしが欠けるため）。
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

        /**
         * 読み上げ・録音の前に、通話回線が張られるのを待つ上限。
         * これを過ぎたら待たずに先へ進む（会話を止めないことを優先する）。
         */
        private const val CALL_ROUTE_WAIT_MS = BluetoothCallAudio.CONNECT_GRACE_MS

        /** 通話回線の確認間隔。 */
        private const val CALL_ROUTE_POLL_MS = 100L

        /** 通話回線をあきらめたことを、次の読み上げの冒頭で伝える文言。 */
        private const val CALL_ROUTE_NOTICE = "車との通話接続ができないため、通常の音声で続けます。"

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

    /**
     * 端末内認識のモデル（約160MB）の導入状況。設定画面に表示する。
     * @param installed すべてのファイルが導入・検証済み
     * @param downloading ダウンロード中
     * @param doneBytes 取得済みのバイト数（導入済みのぶんを含む）
     * @param error 直近のダウンロードで失敗した場合の説明
     */
    data class AsrModelState(
        val installed: Boolean = false,
        val downloading: Boolean = false,
        val doneBytes: Long = 0L,
        val totalBytes: Long = SherpaModelFiles.TOTAL_BYTES,
        val error: String? = null,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** 橋渡しの設定（専用チャットのURL、セレクタ、モック切り替え）。 */
    val bridgeSettings = BridgeSettings(application)

    /** 音声まわりの試験用設定（通話回線の保持、合図音、語彙バイアス）。 */
    val voiceSettings = VoiceSettings(application)

    /** 実接続。WebView本体は画面側（MainActivity）が作って預ける。 */
    val museClient = WebViewMuseConversationClient(bridgeSettings)

    private val mockClient = MockMuseConversationClient()

    /** いまの設定での送信先。 */
    private val client: MuseConversationClient
        get() = if (bridgeSettings.useMock) mockClient else museClient

    /**
     * 端末内認識のモデルファイル。アプリ専用の保存領域のうち、端末のバックアップ対象に
     * ならない場所へ置く（約160MBあり、再ダウンロードできるため）。
     */
    private val modelFiles =
        SherpaModelFiles(File(application.noBackupFilesDir, "asr/reazonspeech-k2-v2"))

    private val _asrModelState = MutableStateFlow(AsrModelState(installed = modelFiles.isInstalled()))
    val asrModelState: StateFlow<AsrModelState> = _asrModelState.asStateFlow()
    private var modelDownloadJob: Job? = null

    /** Android標準の音声認識。 */
    private val standardEngine: SpeechEngine = SpeechRecognizerWrapper(application, voiceSettings)

    /** 端末内で動く音声認識（sherpa-onnx）。モデルをダウンロード済みのときだけ使える。 */
    private val onDeviceEngine = SherpaOnnxSpeechEngine(application, voiceSettings, modelFiles)

    /**
     * この会話で使う音声認識エンジン。共通の窓口（[SpeechEngine]）越しに使う。
     * 「会話を開始」の時点で設定から決め、会話の途中では切り替えない
     * （どちらのエンジンの結果かを、診断ログの TURN 行で比べられるようにするため）。
     */
    private var speechRecognizer: SpeechEngine = standardEngine
    private val textToSpeech = TextToSpeechWrapper(application)
    private val bluetoothCallAudio = BluetoothCallAudio(application, voiceSettings)
    private val cueTone = CueTone()
    private var recordingTimeoutJob: Job? = null
    private var micOpenJob: Job? = null
    private var speakStartJob: Job? = null
    private var startJob: Job? = null
    private var emptyTurnCount = 0

    /** いまの読み上げが終わったら、録音に移らず待機へ戻るかどうか。 */
    private var idleAfterSpeaking = false

    /** 通話回線をあきらめたことを、次の読み上げの冒頭で伝えるかどうか。 */
    private var pendingCallRouteNotice = false

    /** 録音を開始した時刻（ターンの計測用）。 */
    private var listenStartedAtMs = 0L

    init {
        textToSpeech.initialize { _, message ->
            if (message != null) {
                postError(message)
            }
        }
        // 通話回線を張れずに通常の経路へ戻したときは、画面に出し、
        // 次の読み上げの冒頭でも伝える（黙って経路が変わらないようにする）。
        bluetoothCallAudio.onGaveUp = {
            pendingCallRouteNotice = true
            appendEntry(
                ConversationEntry.Speaker.SYSTEM,
                "(車との通話接続を確立できませんでした。通常の音声経路で続けます)",
            )
            postError("車との通話接続を確立できません。通常の音声経路で続けます")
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
            pendingCallRouteNotice = false
            speechRecognizer = chooseSpeechEngine()
            DiagnosticLog.add("STATE", "speech engine=${speechRecognizer.engineName}")
            // モデルの読み込みなど時間のかかる準備は、案内を読み上げている間に済ませる。
            speechRecognizer.prepare()
            // 会話がアクティブになる地点で、Bluetoothヘッドセットがあれば通話回線へ寄せる
            // （未接続・未許可なら何も起きず、従来動作のまま）。
            bluetoothCallAudio.start()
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
     * 設定に従って、この会話で使う音声認識エンジンを決める。
     * 端末内認識を選んでいても、モデルが未ダウンロードなどで使えない場合は
     * 標準の認識で始め、その旨を画面に残す（黙って切り替わらないようにする）。
     */
    private fun chooseSpeechEngine(): SpeechEngine {
        if (voiceSettings.engine != VoiceSettings.ENGINE_ON_DEVICE) return standardEngine
        if (onDeviceEngine.isAvailable) return onDeviceEngine
        appendEntry(
            ConversationEntry.Speaker.SYSTEM,
            "(端末内認識のモデルが未ダウンロードのため、標準の音声認識を使います)",
        )
        return standardEngine
    }

    // ---- 端末内認識のモデル管理（設定画面から呼ぶ）--------------------------

    /** モデルをダウンロードする。すでに取得中なら何もしない。 */
    fun downloadAsrModel() {
        if (modelDownloadJob?.isActive == true) return
        DiagnosticLog.add("STATE", "asr model download start")
        _asrModelState.update { it.copy(downloading = true, error = null) }
        modelDownloadJob = viewModelScope.launch {
            var failure: String? = null
            try {
                withContext(Dispatchers.IO) {
                    val job = coroutineContext[Job]
                    modelFiles.download(
                        onProgress = { done, total ->
                            _asrModelState.update { it.copy(doneBytes = done, totalBytes = total) }
                        },
                        isCancelled = { job?.isActive == false },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "ダウンロードに失敗しました"
            } finally {
                // 中止された場合もここを通るので、待ちの入る処理は使わない
                // （ファイルの有無を数個確かめるだけなので、その場で調べる）。
                val installed = modelFiles.isInstalled()
                DiagnosticLog.add("STATE", "asr model download end installed=$installed error=$failure")
                _asrModelState.update {
                    it.copy(installed = installed, downloading = false, error = failure)
                }
            }
        }
    }

    /** ダウンロードを中止する（取得済みのファイルは残り、次回は続きから取得する）。 */
    fun cancelAsrModelDownload() {
        modelDownloadJob?.cancel()
        modelDownloadJob = null
        _asrModelState.update { it.copy(downloading = false) }
    }

    /** ダウンロード済みのモデルを削除する。会話中は削除しない。 */
    fun deleteAsrModel() {
        if (_uiState.value.conversationState != ConversationState.IDLE) {
            postError("会話中はモデルを削除できません")
            return
        }
        cancelAsrModelDownload()
        onDeviceEngine.shutdown()
        modelFiles.delete()
        DiagnosticLog.add("STATE", "asr model deleted")
        _asrModelState.update { AsrModelState(installed = false) }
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
            ConversationState.LISTENING ->
                finalizeAndSend(speechRecognizer.currentAccumulatedText(), "button")
            ConversationState.SPEAKING -> stopSpeakingAndListen()
            else -> Unit
        }
    }

    private fun stopSpeakingAndListen() {
        cancelMicOpen()
        cancelSpeakStart()
        textToSpeech.stopSpeaking()
        if (idleAfterSpeaking) {
            // 会話終了の案内を止めた場合は、録音に移らずそのまま待機へ戻る。
            goIdle()
        } else {
            // 通話回線の確認を通してからマイクを開く（待ち時間なし）。
            scheduleMicOpen(0L)
        }
    }

    /** 会話を終えて待機に戻る。 */
    private fun goIdle() {
        idleAfterSpeaking = false
        cancelMicOpen()
        cancelSpeakStart()
        cancelRecordingTimeout()
        bluetoothCallAudio.stop()
        transition(ConversationState.IDLE, "goIdle") { it.copy(liveRecognizedText = "") }
    }

    /**
     * 通話回線を実測して必要なら開き直し、実際に張られるまで少し待つ。
     *
     * Bluetoothの通話回線（SCO）は要求してから張られるまで1秒前後かかる。
     * 張られる前に読み上げや録音を始めると出だしが欠けるため、
     * 最大 [CALL_ROUTE_WAIT_MS] だけ待つ。通話回線を使わない場合
     * （ヘッドセット未接続など）は待たずにすぐ戻る。
     */
    private suspend fun awaitCallRoute(purpose: String) {
        bluetoothCallAudio.reassert()
        if (bluetoothCallAudio.isCallRouteReady()) return
        val startedAtMs = SystemClock.elapsedRealtime()
        while (true) {
            delay(CALL_ROUTE_POLL_MS)
            val waitedMs = SystemClock.elapsedRealtime() - startedAtMs
            if (bluetoothCallAudio.isCallRouteReady()) {
                DiagnosticLog.add("STATE", "call route ready before $purpose after ${waitedMs}ms")
                return
            }
            if (waitedMs >= CALL_ROUTE_WAIT_MS) {
                DiagnosticLog.add(
                    "STATE",
                    "call route NOT ready before $purpose after ${waitedMs}ms; continuing anyway",
                )
                return
            }
        }
    }

    // ---- SPEAKING -------------------------------------------------------
    /**
     * @param thenIdle true の場合、「オーバー」を付けずに読み上げ、読了後は録音に
     *   移らず待機へ戻る（会話を続けられない失敗の案内用）。
     */
    private fun speak(text: String, thenIdle: Boolean = false) {
        cancelMicOpen()
        cancelSpeakStart()
        idleAfterSpeaking = thenIdle
        // ここでerrorMessageを消さない（直前に出した「送信に失敗しました」等が
        // 画面に表示される前に消えてしまうため）。消すのは表示後のclearError()に任せる。
        transition(ConversationState.SPEAKING, "speak len=${text.length} thenIdle=$thenIdle")
        speakStartJob = viewModelScope.launch {
            // 読み上げ前に通話経路を実測し、外れていれば開き直して、張られるのを待つ
            // （回線が張られる前に読み上げ始めると、出だしが聞こえないため）。
            awaitCallRoute("speak")
            speakStartJob = null
            // 待っている間に停止ボタン等で状態が変わっていたら何もしない。
            if (_uiState.value.conversationState != ConversationState.SPEAKING) return@launch
            val spokenText = if (pendingCallRouteNotice) {
                pendingCallRouteNotice = false
                CALL_ROUTE_NOTICE + text
            } else {
                text
            }
            textToSpeech.speak(
                spokenText,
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
    }

    private fun cancelSpeakStart() {
        speakStartJob?.cancel()
        speakStartJob = null
    }

    private fun scheduleMicOpen(delayMs: Long) {
        cancelMicOpen()
        micOpenJob = viewModelScope.launch {
            if (delayMs > 0) delay(delayMs)
            // 録音開始前にも通話経路を実測し、外れていれば開き直して、張られるのを待つ
            // （回線が張られる前に録音を始めると、無音を拾って録音し直しになるため）。
            awaitCallRoute("listen")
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
        listenStartedAtMs = SystemClock.elapsedRealtime()
        speechRecognizer.start(
            object : SpeechEngine.Listener {
                override fun onReadyForSpeech(firstSession: Boolean) {
                    if (_uiState.value.conversationState != ConversationState.LISTENING) return
                    // マイクが実際に聞き始めた合図。ターンの最初だけ鳴らす
                    // （無音区切り後の自動再開では、話の途中に割り込むので鳴らさない）。
                    if (firstSession && voiceSettings.playReadyTone) {
                        cueTone.play()
                    }
                }

                override fun onPartialText(text: String) {
                    if (_uiState.value.conversationState != ConversationState.LISTENING) return
                    _uiState.update { it.copy(liveRecognizedText = text) }
                }

                override fun onUtteranceFinalized(finalUtterance: String) {
                    // 確定のきっかけ（「オーバー」検出か、無音での自動確定か）はエンジンに聞く。
                    finalizeAndSend(finalUtterance, speechRecognizer.lastFinalizeReason)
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
                finalizeAndSend(speechRecognizer.currentAccumulatedText(), "timeout")
            }
        }
    }

    private fun cancelRecordingTimeout() {
        recordingTimeoutJob?.cancel()
        recordingTimeoutJob = null
    }

    // ---- SENDING ----------------------------------------------------------
    /**
     * @param reason 確定のきっかけ（over=「オーバー」検出 / silence=無音での自動確定 /
     *   button=手動 / timeout=60秒）。
     *   診断ログの TURN 行に残す。
     */
    private fun finalizeAndSend(utterance: String, reason: String) {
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
        logTurnSummary(reason, trimmed.length)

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
            val sendStartedAtMs = SystemClock.elapsedRealtime()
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
            DiagnosticLog.add(
                "WEB",
                "reply received len=${response.length} " +
                    "afterMs=${SystemClock.elapsedRealtime() - sendStartedAtMs}",
            )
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
     * 1ターンぶんの計測値を診断ログに1行で残す。
     * 認識エンジンや設定を変えて比べるときは、この TURN 行を見比べる。
     *   listenMs      録音していた時間
     *   firstReadyMs  録音開始の要求から、マイクが実際に聞き始めるまで（頭切れの目安）
     *   restarts      認識を開き直した回数（録音し直しの回数）
     *   deafMs        開き直しの合間など、聞いていなかった時間の合計
     *   errors        発生した認識エラーの番号
     */
    private fun logTurnSummary(reason: String, chars: Int) {
        val stats = speechRecognizer.turnStats()
        DiagnosticLog.add(
            "TURN",
            "engine=${speechRecognizer.engineName} reason=$reason " +
                "listenMs=${SystemClock.elapsedRealtime() - listenStartedAtMs} " +
                "firstReadyMs=${stats.firstReadyLatencyMs} restarts=${stats.restarts} " +
                "deafMs=${stats.deafMs} errors=${stats.errorCodes} chars=$chars",
        )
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
        cancelSpeakStart()
        startJob?.cancel()
        standardEngine.stop()
        onDeviceEngine.shutdown()
        bluetoothCallAudio.stop()
        textToSpeech.shutdown()
    }
}
