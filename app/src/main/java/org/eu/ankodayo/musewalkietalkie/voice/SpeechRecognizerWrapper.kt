package org.eu.ankodayo.musewalkietalkie.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Android標準 [SpeechRecognizer] のラッパー。
 *
 * 無線交信プロトコルのうち「ユーザー発話は『オーバー』と言うまで録音を続け、
 * 検出したら送信する（沈黙検出で区切らない）」という要件を実装する。
 *
 * 標準の [SpeechRecognizer] は無音区間を検出すると自動的に認識を終了して
 * しまうため、「オーバー」無しで終了した場合は認識セッションを作り直して
 * 聞き続ける。呼び出し側からは「オーバーが来るまで連続して聞いている」ように見える。
 *
 * スレッドについて:
 *   [SpeechRecognizer] はメインスレッドからしか操作できない。本クラスの
 *   公開メソッドは、別スレッドから呼ばれた場合でも内部でメインスレッドに
 *   乗せ替えてから処理する。コールバックもすべてメインスレッドで呼ばれる。
 */
class SpeechRecognizerWrapper(
    context: Context,
    endKeywords: List<String> = DEFAULT_END_KEYWORDS,
) {
    companion object {
        private const val TAG = "SpeechRecognizerWrapper"

        /** 読み上げ側（TextToSpeechWrapper）が末尾に付ける終話キーワード。 */
        const val DEFAULT_END_KEYWORD = "オーバー"

        /**
         * 認識側で終話とみなす表記のゆらぎ。
         * 認識エンジンは「オーバー」を over / おーばー 等で返すことがある。
         */
        val DEFAULT_END_KEYWORDS = listOf("オーバー", "オーバ", "おーばー", "おーば", "over")

        /** 認識結果の末尾に付くことがある句読点・空白（終話判定の前に取り除く）。 */
        private const val TRAILING_CHARS = "。、．，.,!?！？ 　"

        /** 正常終了（無音区切り）後に次のセッションを始めるまでの待ち時間。 */
        private const val RESTART_DELAY_MS = 150L

        /** エラー後に次のセッションを始めるまでの待ち時間。 */
        private const val ERROR_RESTART_DELAY_MS = 500L

        /** 無音エラー後に次のセッションを始めるまでの待ち時間。ビープの連打を避けるため長めに取る。 */
        private const val SILENCE_RESTART_DELAY_MS = 1500L

        /** 一時的エラーの連続許容回数。これを超えたら回復不能として通知する。 */
        private const val MAX_CONSECUTIVE_ERRORS = 5

        /**
         * 途中結果の末尾が「オーバー」になってから確定させるまでの待ち時間。
         * 「オーバーヒート」のように続きがある単語での誤送信を防ぐ。
         */
        private const val KEYWORD_CONFIRM_DELAY_MS = 700L

        // API 31/33 で追加されたエラーコード（古い端末でも参照できるよう数値で持つ）。
        private const val ERROR_TOO_MANY_REQUESTS = 10
        private const val ERROR_SERVER_DISCONNECTED = 11
        private const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        private const val ERROR_LANGUAGE_UNAVAILABLE = 13
    }

    /** 認識結果のコールバック群。すべてメインスレッドで呼ばれる。 */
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

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    // 長いキーワードから先に照合する（「オーバー」を「オーバ」で誤って切らないため）。
    private val endKeywords: List<String> =
        endKeywords.filter { it.isNotEmpty() }.sortedByDescending { it.length }

    private var recognizer: SpeechRecognizer? = null
    private var listener: Listener? = null

    /** 終了済みセッションで確定したテキストの積み上げ。 */
    private val accumulatedText = StringBuilder()

    /** 現在のセッションで最後に受け取った途中結果。 */
    private var latestPartial = ""

    private var isListening = false

    /** セッション番号。古いセッションからの遅延コールバックを無視するために使う。 */
    private var sessionId = 0
    private var consecutiveErrors = 0
    private var pendingRestart: Runnable? = null
    private var pendingFinalize: Runnable? = null

    /** ビープ音量を絞っている間 true。復帰用に絞る前の音量インデックスを保持する。 */
    private var beepDucked = false
    private var savedMusicVolume = 0
    private var savedNotificationVolume = 0

    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(appContext)

    /** 録音・認識を開始する。すでに開始済みなら何もしない。 */
    fun start(listener: Listener) {
        if (!isOnMainThread()) {
            mainHandler.post { start(listener) }
            return
        }
        if (isListening) return
        this.listener = listener
        accumulatedText.setLength(0)
        latestPartial = ""
        consecutiveErrors = 0
        if (!isAvailable) {
            listener.onError("この端末では音声認識が利用できません")
            return
        }
        isListening = true
        beginSession()
    }

    /** 外部（60秒タイムアウト、手動ボタン、画面終了）から止める。 */
    fun stop() {
        if (!isOnMainThread()) {
            mainHandler.post { stop() }
            return
        }
        isListening = false
        cancelPendingTasks()
        destroyRecognizer()
    }

    /**
     * 現在までに認識できているテキストを返す。
     * 確定済みの積み上げに加えて、まだ確定していない途中結果も含める
     * （手動送信・60秒自動送信で、話している最中の内容が欠落しないようにするため）。
     * 末尾の終話キーワードは取り除く。
     */
    fun currentAccumulatedText(): String {
        val combined = accumulatedText.toString() + latestPartial
        return splitAtEndKeyword(combined) ?: combined.trim()
    }

    // ---- セッション管理 ----------------------------------------------------

    /** 認識エンジンを作り直して新しい認識セッションを開始する。 */
    private fun beginSession() {
        destroyRecognizer()
        latestPartial = ""
        val id = ++sessionId
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(appContext)
            recognizer = r
            r.setRecognitionListener(createRecognitionListener(id))
            duckBeep()
            r.startListening(buildIntent())
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            failFatally("音声認識の開始に失敗しました:${e.message}")
        }
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // 端末標準の無音タイムアウトの延長を試みる（OEM/OS差分で無視されることも
            // あるため、根本対策は「オーバー」無しで終わった場合の自動再開で担保する）。
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000)
        }

    private fun scheduleRestart(delayMs: Long) {
        cancelPendingRestart()
        val task = Runnable {
            pendingRestart = null
            if (isListening) beginSession()
        }
        pendingRestart = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun destroyRecognizer() {
        // どの経路で終わっても音量を絞ったままにしないための保険。
        restoreBeep()
        val r = recognizer ?: return
        recognizer = null
        // stopListening() は「ここまでの結果を返せ」という意味で、破棄直前に呼ぶと
        // エンジン側でエラーになる端末があるため、cancel() で打ち切ってから破棄する。
        try {
            r.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "cancel failed", e)
        }
        try {
            r.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "destroy failed", e)
        }
    }

    // 認識の開始・終了ビープは認識サービス側が鳴らす音で、公式のオフスイッチは
    // 存在しない。そのため、ビープが鳴る短い区間だけ対象ストリームの音量を
    // 絞ってやり過ごす。読み上げ（TTS）は USAGE_VOICE_COMMUNICATION を使うため
    // STREAM_MUSIC には乗らないが、ビープ自体は端末により MUSIC/NOTIFICATION に
    // 乗るため、従来どおり両ストリームを絞る。読み上げや次ターンの認識が始まる
    // 可能性のある地点では必ず元の音量に戻すこと。
    private fun duckBeep() {
        if (beepDucked) return
        val am = audioManager ?: return
        try {
            savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            savedNotificationVolume = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
            // 片方の設定で例外が出ても復帰できるよう、先にフラグを立てる。
            beepDucked = true
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
        } catch (e: Exception) {
            Log.w(TAG, "duck beep failed", e)
        }
    }

    private fun restoreBeep() {
        if (!beepDucked) return
        beepDucked = false
        val am = audioManager ?: return
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
            am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, savedNotificationVolume, 0)
        } catch (e: Exception) {
            Log.w(TAG, "restore beep failed", e)
        }
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { mainHandler.removeCallbacks(it) }
        pendingRestart = null
    }

    private fun cancelPendingFinalize() {
        pendingFinalize?.let { mainHandler.removeCallbacks(it) }
        pendingFinalize = null
    }

    private fun cancelPendingTasks() {
        cancelPendingRestart()
        cancelPendingFinalize()
    }

    private fun failFatally(message: String) {
        isListening = false
        cancelPendingTasks()
        destroyRecognizer()
        listener?.onError(message)
    }

    // ---- 認識コールバック --------------------------------------------------

    private fun createRecognitionListener(id: Int) = object : RecognitionListener {
        /** 破棄済みセッションからの遅延コールバックかどうか。 */
        private fun isStale() = id != sessionId || !isListening

        override fun onReadyForSpeech(params: Bundle?) {
            // 開始ビープは鳴り終わっているので音量を戻す。
            restoreBeep()
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            // 終了ビープを拾うため、結果が返るまでの間だけ再び音量を絞る。
            duckBeep()
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            if (isStale()) return
            restoreBeep()
            val message = describeError(error)
            Log.w(TAG, "recognition error:$message")
            // 終話確定待ちの最中にセッションが落ちた場合は、待たずにそのまま確定する。
            if (pendingFinalize != null) {
                val before = splitAtEndKeyword(latestPartial).orEmpty()
                finalizeUtterance(before)
                return
            }
            when (error) {
                // 「無音で何も拾えなかった」系。致命的ではないので聞き続ける。
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                -> {
                    commitLatestPartial()
                    scheduleRestart(SILENCE_RESTART_DELAY_MS)
                }

                // 権限なし・言語非対応は再試行しても直らない。
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                ERROR_LANGUAGE_NOT_SUPPORTED,
                ERROR_LANGUAGE_UNAVAILABLE,
                -> failFatally(message)

                // 連続再開時の「使用中」など一時的なエラー。回数を限って作り直す。
                else -> {
                    consecutiveErrors += 1
                    if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                        failFatally(message)
                    } else {
                        commitLatestPartial()
                        scheduleRestart(ERROR_RESTART_DELAY_MS)
                    }
                }
            }
        }

        override fun onResults(results: Bundle?) {
            if (isStale()) return
            restoreBeep()
            handleFinalResult(extractBestText(results))
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isStale()) return
            handlePartialResult(extractBestText(partialResults))
        }
    }

    /** 途中結果の処理。UIへ通知し、末尾が「オーバー」なら少し待ってから確定する。 */
    private fun handlePartialResult(text: String) {
        if (text.isEmpty()) return
        consecutiveErrors = 0
        latestPartial = text
        cancelPendingFinalize()
        val before = splitAtEndKeyword(text)
        if (before == null) {
            listener?.onPartialText(accumulatedText.toString() + text)
            return
        }
        listener?.onPartialText(accumulatedText.toString() + before)
        // 続きの言葉が来なければ終話とみなす。
        val task = Runnable {
            pendingFinalize = null
            if (isListening) finalizeUtterance(before)
        }
        pendingFinalize = task
        mainHandler.postDelayed(task, KEYWORD_CONFIRM_DELAY_MS)
    }

    /** セッション終了時の確定結果の処理。「オーバー」で終わっていれば確定、でなければ聞き続ける。 */
    private fun handleFinalResult(text: String) {
        cancelPendingFinalize()
        // 確定結果が空で返る端末があるため、その場合は直前の途中結果を採用する。
        val effective = text.ifEmpty { latestPartial }
        latestPartial = ""
        if (effective.isNotEmpty()) {
            consecutiveErrors = 0
            val before = splitAtEndKeyword(effective)
            if (before != null) {
                finalizeUtterance(before)
                return
            }
            accumulatedText.append(effective)
            listener?.onPartialText(accumulatedText.toString())
        }
        scheduleRestart(RESTART_DELAY_MS)
    }

    /** 発話を確定してリスナーに通知する。 */
    private fun finalizeUtterance(beforeKeyword: String) {
        val finalText = (accumulatedText.toString() + beforeKeyword).trim()
        isListening = false
        latestPartial = ""
        cancelPendingTasks()
        destroyRecognizer()
        listener?.onUtteranceFinalized(finalText)
    }

    /** エラーでセッションを作り直す前に、途中結果を確定側へ移して欠落を防ぐ。 */
    private fun commitLatestPartial() {
        if (latestPartial.isNotEmpty()) {
            accumulatedText.append(latestPartial)
            latestPartial = ""
        }
    }

    /**
     * テキストの末尾が終話キーワードで終わっていれば、キーワードより前の部分を返す。
     * 終わっていなければ null。文の途中の「オーバー」（例:「オーバーヒートした」）は
     * 終話とみなさない。
     */
    private fun splitAtEndKeyword(text: String): String? {
        val stripped = text.trimEnd { it in TRAILING_CHARS }
        for (keyword in endKeywords) {
            val start = stripped.length - keyword.length
            if (start >= 0 && stripped.regionMatches(start, keyword, 0, keyword.length, ignoreCase = true)) {
                return stripped.substring(0, start).trim()
            }
        }
        return null
    }

    private fun extractBestText(bundle: Bundle?): String {
        val matches = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        return matches?.firstOrNull()?.trim().orEmpty()
    }

    private fun isOnMainThread() = Looper.myLooper() == Looper.getMainLooper()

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
        ERROR_TOO_MANY_REQUESTS -> "認識リクエストが多すぎます"
        ERROR_SERVER_DISCONNECTED -> "認識サービスとの接続が切れました"
        ERROR_LANGUAGE_NOT_SUPPORTED -> "日本語の音声認識に対応していません"
        ERROR_LANGUAGE_UNAVAILABLE -> "日本語の音声認識データがありません"
        else -> "不明なエラー ($error)"
    }
}
