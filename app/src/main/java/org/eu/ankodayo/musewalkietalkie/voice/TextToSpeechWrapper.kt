package org.eu.ankodayo.musewalkietalkie.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog
import java.util.Locale
import java.util.UUID

/**
 * Android標準 [TextToSpeech] のラッパー。
 *
 * 無線交信プロトコルの要件「アシスタントの読み上げは、最後に『オーバー』という
 * 言葉で終わる。それを合図にマイクをONにする」を実装するため、[speak] に渡した
 * 本文の末尾に自動的に終話キーワード（既定で「オーバー」）を付加してから
 * 読み上げる。呼び出し側（本文そのもの）に「オーバー」を含める必要はない。
 *
 * スレッドについて:
 *   [UtteranceProgressListener] のコールバックはメインスレッドではなく
 *   音声合成エンジン側のスレッドで呼ばれる。そのまま呼び出し側へ渡すと、
 *   メインスレッド専用の SpeechRecognizer を別スレッドから起動してしまい
 *   録音が始まらない。本クラスでは [Listener] の呼び出しを必ず
 *   メインスレッドに乗せ替える。
 */
class TextToSpeechWrapper(
    context: Context,
    private val endKeyword: String = SpeechRecognizerWrapper.DEFAULT_END_KEYWORD,
) {
    companion object {
        private const val TAG = "TextToSpeechWrapper"
    }

    /** 読み上げ結果のコールバック群。すべてメインスレッドで呼ばれる。 */
    interface Listener {
        /** 指定した本文（「オーバー」付加後）の読み上げが正常に完了したとき。 */
        fun onSpeakingFinished()

        /** 読み上げが（エラーにより）完了しなかったとき。 */
        fun onSpeakingError(message: String) {}
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var isReady = false
    private var initFailed = false
    private var pendingText: String? = null
    private var listener: Listener? = null

    /**
     * いま読み上げ中の発話ID。停止済み・古い発話の完了通知を無視するために使う。
     * エンジン側スレッドからも読むため @Volatile。
     */
    @Volatile
    private var currentUtteranceId: String? = null

    /**
     * 初期化。[onReady] は初期化完了後（失敗時も）にメインスレッドで呼ばれる。
     * message は利用者に伝えるべき注意・エラーがある場合のみ非null。
     */
    fun initialize(onReady: (success: Boolean, message: String?) -> Unit) {
        tts = TextToSpeech(appContext) { status ->
            mainHandler.post { handleInitResult(status, onReady) }
        }
    }

    private fun handleInitResult(status: Int, onReady: (Boolean, String?) -> Unit) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            Log.e(TAG, "TextToSpeech initialization failed: status=$status")
            DiagnosticLog.add("TTS", "init failed status=$status")
            isReady = false
            initFailed = true
            // 初期化前に依頼されていた読み上げは実行できないので、エラーとして返す
            // （返さないと呼び出し側が「読み上げ中」のまま止まってしまう）。
            if (pendingText != null) {
                pendingText = null
                listener?.onSpeakingError("音声合成が使えないため読み上げを省略しました")
            }
            onReady(false, "音声合成の初期化に失敗しました")
            return
        }

        var warning: String? = null
        val languageResult = engine.setLanguage(Locale.JAPAN)
        if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
            languageResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            Log.w(TAG, "Japanese voice is not available: result=$languageResult")
            warning = "日本語の読み上げ音声がありません。端末の「テキスト読み上げ」設定で日本語音声を追加してください"
        }
        engine.setOnUtteranceProgressListener(createProgressListener())
        // 読み上げを通話用途の音声として扱い、会話中に BluetoothCallAudio が
        // 通信デバイス（SCOヘッドセット等）へ寄せた場合はそちらから鳴らす。
        // Bluetooth未使用時は従来どおり本体側から再生される。
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        isReady = true
        DiagnosticLog.add("TTS", "init ok")

        // 初期化完了前にspeak()が呼ばれていた場合はここで読み上げる。
        pendingText?.let { text ->
            pendingText = null
            speakInternal(text)
        }
        onReady(true, warning)
    }

    /**
     * 本文を読み上げる。末尾には自動的に「$endKeyword。」を付加する。
     * 初期化が完了していない場合は、完了後に自動的に読み上げを開始する。
     * メインスレッドから呼ぶこと。
     *
     * @param appendEndKeyword false にすると「$endKeyword」を付けずに読み上げる。
     *   読み上げ後に会話を終える案内（ログイン切れ等）で、発話権を渡す合図を
     *   出さないために使う。
     */
    fun speak(text: String, listener: Listener, appendEndKeyword: Boolean = true) {
        DiagnosticLog.add("TTS", "speak requested len=${text.length} endKeyword=$appendEndKeyword")
        this.listener = listener
        val withEndKeyword = if (appendEndKeyword) buildSpeechText(text) else text.trim()
        if (initFailed) {
            mainHandler.post {
                if (this.listener === listener) {
                    listener.onSpeakingError("音声合成が使えないため読み上げを省略しました")
                }
            }
            return
        }
        if (!isReady) {
            DiagnosticLog.add("TTS", "not ready yet; queued as pending")
            pendingText = withEndKeyword
            return
        }
        speakInternal(withEndKeyword)
    }

    /** 読み上げ中であれば即時停止する（発話権の移譲は呼び出し側の責務）。 */
    fun stopSpeaking() {
        DiagnosticLog.add("TTS", "stopSpeaking")
        // 停止した発話の完了通知が遅れて届いても無視されるよう、先にIDを消す。
        currentUtteranceId = null
        pendingText = null
        tts?.stop()
    }

    fun shutdown() {
        currentUtteranceId = null
        pendingText = null
        listener = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        isReady = false
    }

    private fun buildSpeechText(body: String): String {
        val trimmed = body.trim()
        val needsPunctuation = trimmed.isNotEmpty() && !trimmed.endsWith("。") &&
            !trimmed.endsWith("、") && !trimmed.endsWith("！") && !trimmed.endsWith("？")
        val prefix = if (needsPunctuation) "$trimmed。" else trimmed
        return "${prefix}$endKeyword。"
    }

    private fun speakInternal(text: String) {
        val utteranceId = UUID.randomUUID().toString()
        currentUtteranceId = utteranceId
        DiagnosticLog.add("TTS", "speak start len=${text.length}")
        val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            Log.e(TAG, "speak() was rejected: result=$result")
            notifyError(utteranceId, "読み上げを開始できませんでした")
        }
    }

    /** 完了をメインスレッドで通知する。停止済み・古い発話の通知は捨てる。 */
    private fun notifyFinished(utteranceId: String?) {
        mainHandler.post {
            if (utteranceId == null || utteranceId != currentUtteranceId) return@post
            currentUtteranceId = null
            listener?.onSpeakingFinished()
        }
    }

    /** エラーをメインスレッドで通知する。停止済み・古い発話の通知は捨てる。 */
    private fun notifyError(utteranceId: String?, message: String) {
        mainHandler.post {
            if (utteranceId == null || utteranceId != currentUtteranceId) return@post
            currentUtteranceId = null
            listener?.onSpeakingError(message)
        }
    }

    private fun createProgressListener() = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            DiagnosticLog.add("TTS", "onStart")
        }

        override fun onDone(utteranceId: String?) {
            DiagnosticLog.add("TTS", "onDone")
            notifyFinished(utteranceId)
        }

        @Deprecated("Deprecated in API, required override for older SDKs")
        override fun onError(utteranceId: String?) {
            DiagnosticLog.add("TTS", "onError")
            notifyError(utteranceId, "読み上げエラーが発生しました")
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            DiagnosticLog.add("TTS", "onError code=$errorCode")
            notifyError(utteranceId, "読み上げエラーが発生しました (code=$errorCode)")
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            DiagnosticLog.add("TTS", "onStop interrupted=$interrupted")
            // stopSpeaking()による手動停止。VoiceConversationControllerはボタン操作の
            // ハンドラ内で直接LISTENINGへ遷移させるため、ここでは追加通知は行わない。
        }
    }
}
