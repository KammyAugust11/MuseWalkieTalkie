package org.eu.ankodayo.musewalkietalkie.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Android標準 [SpeechRecognizer] のラッパー。
 *
 * 無線交信プロトコルのうち「ユーザー発話は『オーバー』と言うまで録音を続け、
 * 検出したら送信する（沈黙検出で区切らない）」という要件を実装するため、
 * [RecognitionListener.onPartialResults] と [onResults] の両方を監視し、
 * 認識テキストに終話キーワード（既定で「オーバー」）が含まれた時点で
 * コールバックを呼び出す。
 *
 * 標準の [SpeechRecognizer] は内部的に無音区間を検出すると自動的に
 * 認識を終了してしまう（[onResults] が呼ばれる）。これは「沈黙検出で
 * 区切らない」という要件と厳密には矛盾するため、本実装では
 * [onEndOfSpeech] / [onResults] が「オーバー」を含まずに終了した場合は
 * 自動的に再リスニングを開始し、呼び出し側からは「オーバーが来るまで
 * 連続して聞き続けている」ように振る舞う。これにより、無言区間があっても
 * 会話が途中で切れてテキストが欠落することを防ぐ。
 *
 * 注意: 「オーバー」の表記ゆらぎ（おーばー、オーバ等）は未対応（残課題）。
 */
class SpeechRecognizerWrapper(
    private val context: Context,
    private val endKeyword: String = DEFAULT_END_KEYWORD,
) {
    companion object {
        private const val TAG = "SpeechRecognizerWrapper"
        const val DEFAULT_END_KEYWORD = "オーバー"
    }

    /** 認識結果のコールバック群。 */
    interface Listener {
        /** 認識中の途中テキストが更新されたとき（UI表示用、終話判定前）。 */
        fun onPartialText(text: String) {}

        /**
         * 終話キーワードを検出し、発話が確定したとき。
         * @param finalUtterance 終話キーワードより前の確定テキスト（キーワード自体は含まない）
         */
        fun onUtteranceFinalized(finalUtterance: String)

        /** 回復不能なエラーが発生し、リスニングを継続できないとき。 */
        fun onError(message: String) {}
    }

    private var recognizer: SpeechRecognizer? = null
    private var listener: Listener? = null
    private var accumulatedText: StringBuilder = StringBuilder()
    private var isListening = false

    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    /** 録音・認識を開始する。すでに開始済みなら何もしない。 */
    fun start(listener: Listener) {
        if (isListening) return
        this.listener = listener
        accumulatedText = StringBuilder()
        if (!isAvailable) {
            listener.onError("この端末では音声認識が利用できません")
            return
        }
        val r = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        r.setRecognitionListener(createRecognitionListener())
        isListening = true
        startListeningInternal(r)
    }

    /** 外部（60秒タイムアウト、手動ボタン）から確定させて止める。 */
    fun stop() {
        isListening = false
        recognizer?.let {
            it.stopListening()
            it.destroy()
        }
        recognizer = null
    }

    /** 現在までに積み上げた認識テキスト（終話キーワード検出前の確定部分含む）を返す。 */
    fun currentAccumulatedText(): String = accumulatedText.toString()

    private fun startListeningInternal(r: SpeechRecognizer) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // 端末標準の無音タイムアウトはこちらで多少延長を試みる。
            // （OEM/OS差分で無視されることもあるため、根本対策は
            //  onResultsが「オーバー」無しで終わった場合の自動再開で担保する）
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000)
        }
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            listener?.onError("音声認識の開始に失敗しました:${e.message}")
        }
    }

    private fun createRecognitionListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            // 端末側の無音検出でここに来ても、まだ「オーバー」を検出していなければ
            // onResults側の判定に委ねる（再リスニングするかはそこで決める）。
        }

        override fun onError(error: Int) {
            if (!isListening) return // stop()済みなら無視
            val message = describeError(error)
            Log.w(TAG, "recognition error:$message")
            // ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT は「無音で何も拾えなかった」系の
            // エラーであり、致命的ではない。要件上『オーバー』が来るまで聞き続ける
            // 必要があるため、これらは再リスニングして継続する。
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                recognizer?.let { startListeningInternal(it) }
            } else {
                isListening = false
                listener?.onError(message)
            }
        }

        override fun onResults(results: Bundle?) {
            val text = extractBestText(results)
            handleRecognizedChunk(text, isFinalChunk = true)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = extractBestText(partialResults)
            handleRecognizedChunk(text, isFinalChunk = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    /**
     * 認識されたテキストチャンクを処理する。
     *
     * 「オーバー」が含まれていれば、そこで発話を確定しリスナーに通知する。
     * 含まれていなければ、部分テキストとしてUIに通知するのみ。
     * [isFinalChunk] が true（= onResultsからの呼び出し = 端末が認識セッションを
     * 終えた）で、かつ「オーバー」を含まない場合は、要件（沈黙で区切らない）を
     * 満たすため聞き続ける＝再リスニングする。
     */
    private fun handleRecognizedChunk(text: String, isFinalChunk: Boolean) {
        if (text.isEmpty()) {
            if (isFinalChunk && isListening) {
                recognizer?.let { startListeningInternal(it) }
            }
            return
        }
        val keywordIndex = text.indexOf(endKeyword)
        if (keywordIndex >= 0) {
            // 「オーバー」より前の部分を確定テキストとして採用する。
            val before = text.substring(0, keywordIndex).trim()
            val finalText = (accumulatedText.toString() + before).trim()
            isListening = false
            recognizer?.let {
                it.stopListening()
                it.destroy()
            }
            recognizer = null
            listener?.onUtteranceFinalized(finalText)
            return
        }
        if (isFinalChunk) {
            // このセッションでの確定テキストを積み上げて、継続リスニングする。
            if (accumulatedText.isNotEmpty()) accumulatedText.append(" ")
            accumulatedText.append(text)
            listener?.onPartialText(accumulatedText.toString())
            if (isListening) {
                recognizer?.let { startListeningInternal(it) }
            }
        } else {
            // 部分結果はUI表示のみ（まだ確定しない）。
            val combined = (accumulatedText.toString() + " " + text).trim()
            listener?.onPartialText(combined)
        }
    }

    private fun extractBestText(bundle: Bundle?): String {
        val matches = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        return matches?.firstOrNull()?.trim().orEmpty()
    }

    private fun describeError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "オーディオエラー"
        SpeechRecognizer.ERROR_CLIENT -> "クライアントエラー"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "マイク権限がありません"
        SpeechRecognizer.ERROR_NETWORK -> "ネットワークエラー"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ネットワークタイムアウト"
        SpeechRecognizer.ERROR_NO_MATCH -> "認識結果なし"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "認識エンジンが使用中です"
        SpeechRecognizer.ERROR_SERVER -> "サーバーエラー"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "発話タイムアウト"
        else -> "不明なエラー ($error)"
    }
}
