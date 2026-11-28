package org.eu.ankodayo.musewalkietalkie.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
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
 * 声質はプレースホルダ（端末標準ボイス・デフォルト設定）でよいとの要件のため、
 * 特別なVoice選択は行わず、日本語ロケールの既定ボイスを使用する。
 */
class TextToSpeechWrapper(
    private val context: Context,
    private val endKeyword: String = SpeechRecognizerWrapper.DEFAULT_END_KEYWORD,
) {
    companion object {
        private const val TAG = "TextToSpeechWrapper"
    }

    interface Listener {
        /** 指定した本文（「オーバー」付加後）の読み上げが正常に完了したとき。 */
        fun onSpeakingFinished()

        /** 読み上げが（エラーにより）完了しなかったとき。 */
        fun onSpeakingError(message: String) {}
    }

    private var tts: TextToSpeech? = null
    private var isReady = false
    private var pendingText: String? = null
    private var listener: Listener? = null

    /** 初期化。[onReady] は初期化完了後（失敗時も）に呼ばれる。 */
    fun initialize(onReady: (success: Boolean) -> Unit) {
        tts = TextToSpeech(context) { status ->
            isReady = status == TextToSpeech.SUCCESS
            if (isReady) {
                tts?.language = Locale.JAPAN
                tts?.setOnUtteranceProgressListener(createProgressListener())
                // 初期化完了前にspeak()が呼ばれていた場合に備える。
                pendingText?.let { text ->
                    pendingText = null
                    speakInternal(text)
                }
            } else {
                Log.e(TAG, "TextToSpeech initialization failed: status=$status")
            }
            onReady(isReady)
        }
    }

    /**
     * 本文を読み上げる。末尾には自動的に「。$endKeyword。」を付加する。
     * 初期化が完了していない場合は、完了後に自動的に読み上げを開始する。
     */
    fun speak(text: String, listener: Listener) {
        this.listener = listener
        val withEndKeyword = buildSpeechText(text)
        if (!isReady) {
            pendingText = withEndKeyword
            return
        }
        speakInternal(withEndKeyword)
    }

    /** 読み上げ中であれば即時停止する（発話権の移譲は呼び出し側の責務）。 */
    fun stopSpeaking() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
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
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun createProgressListener() = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) {
            listener?.onSpeakingFinished()
        }

        @Deprecated("Deprecated in API, required override for older SDKs")
        override fun onError(utteranceId: String?) {
            listener?.onSpeakingError("読み上げエラーが発生しました")
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            listener?.onSpeakingError("読み上げエラーが発生しました (code=$errorCode)")
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            // stopSpeaking()による手動停止。VoiceConversationControllerはボタン操作の
            // ハンドラ内で直接LISTENINGへ遷移させるため、ここでは追加通知は行わない。
        }
    }
}
