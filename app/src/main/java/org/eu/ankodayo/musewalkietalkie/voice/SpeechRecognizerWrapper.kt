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
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog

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
         * 判定はかな正規化（カタカナ→ひらがな、空白・句読点除去、長音の
         * 連続吸収）の上で行うため、ここには正規化後の形で効く候補を並べる。
         * 「おば」単独は「叔母」等との誤検知を避けるため入れない。
         */
        val DEFAULT_END_KEYWORDS = listOf(
            "おーばー", "おーば", "おうばー", "おうば",
            "おーぶあー", "おーぶあ", // オーヴァー（ヴ→ゔ、ァ→ぁ の正規化後）
            "おーゔぁー", "おーゔぁ",
            "おばー",
            "over",
        )

        /** 正規化で取り除く句読点・空白。 */
        private const val IGNORED_CHARS = "。、．，.,!?！？・… 　\t"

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

    // 長いキーワードから先に照合する（「おーばー」を「おーば」で誤って切らないため）。
    // 候補も認識テキストと同じ正規化を通してから持つ。
    private val endKeywords: List<String> =
        endKeywords.map { normalizeForKeyword(it).text }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }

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

    /** 自動再リスニングの回数（診断ログ用）。start() でリセットする。 */
    private var restartCount = 0

    /** 途中結果ログの間引き用（最後に記録した時刻）。 */
    private var lastPartialLogAtMs = 0L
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
        if (isListening) {
            DiagnosticLog.add("ASR", "start ignored (already listening)")
            return
        }
        DiagnosticLog.add("ASR", "start")
        this.listener = listener
        accumulatedText.setLength(0)
        latestPartial = ""
        consecutiveErrors = 0
        restartCount = 0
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
        DiagnosticLog.add("ASR", "stop restarts=$restartCount")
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
        DiagnosticLog.add("ASR", "beginSession #$id restarts=$restartCount")
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(appContext)
            recognizer = r
            r.setRecognitionListener(createRecognitionListener(id))
            duckBeep()
            r.startListening(buildIntent())
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            DiagnosticLog.add("ASR", "startListening failed: ${e.javaClass.simpleName}: ${e.message}")
            failFatally("音声認識の開始に失敗しました:${e.message}")
        }
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // 第1候補が「オーバー」を含まなくても、後続候補で拾えるよう複数取る。
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            // 端末標準の無音タイムアウトの延長を試みる（OEM/OS差分で無視されることも
            // あるため、根本対策は「オーバー」無しで終わった場合の自動再開で担保する）。
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000)
        }

    private fun scheduleRestart(delayMs: Long) {
        restartCount += 1
        DiagnosticLog.add("ASR", "scheduleRestart #$restartCount delayMs=$delayMs")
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
        DiagnosticLog.add("ASR", "fatal: $message restarts=$restartCount")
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
            // 頭切れ切り分け用: ここより前に話し始めると頭が欠ける可能性がある。
            DiagnosticLog.add("ASR", "onReadyForSpeech session=#$id")
            // 開始ビープは鳴り終わっているので音量を戻す。
            restoreBeep()
        }

        override fun onBeginningOfSpeech() {
            DiagnosticLog.add("ASR", "onBeginningOfSpeech session=#$id")
        }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            DiagnosticLog.add("ASR", "onEndOfSpeech session=#$id")
            // 終了ビープを拾うため、結果が返るまでの間だけ再び音量を絞る。
            duckBeep()
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            if (isStale()) return
            restoreBeep()
            val message = describeError(error)
            Log.w(TAG, "recognition error:$message")
            DiagnosticLog.add(
                "ASR",
                "onError code=$error ($message) session=#$id consecutive=$consecutiveErrors " +
                    "pendingFinalize=${pendingFinalize != null} tail=「${DiagnosticLog.tail(latestPartial)}」",
            )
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
            handleFinalResult(extractTexts(results))
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isStale()) return
            handlePartialResult(extractTexts(partialResults))
        }
    }

    /**
     * 途中結果の処理。UIへ通知し、末尾が「オーバー」なら少し待ってから確定する。
     * 認識候補は全件走査し、どれかが終話キーワードで終わっていればそれを採用する
     * （表示・積み上げには通常どおり第1候補を使う）。
     */
    private fun handlePartialResult(candidates: List<String>) {
        val text = candidates.firstOrNull().orEmpty()
        if (text.isEmpty()) return
        consecutiveErrors = 0
        cancelPendingFinalize()
        val matched = candidates.firstNotNullOfOrNull { candidate ->
            splitAtEndKeyword(candidate)?.let { candidate to it }
        }
        // 途中結果は頻繁に来るため、終話一致時か1秒に1回だけ記録する。
        val nowMs = System.currentTimeMillis()
        if (matched != null || nowMs - lastPartialLogAtMs >= 1_000L) {
            lastPartialLogAtMs = nowMs
            DiagnosticLog.add(
                "ASR",
                "partial candidates=${candidates.size} over=${matched != null} " +
                    "tail=「${DiagnosticLog.tail(text)}」",
            )
        }
        // 終話候補があれば、その候補を最新途中結果として保持する
        // （確定待ち中にエラーで落ちた場合の確定処理がこれを使う）。
        latestPartial = matched?.first ?: text
        val before = matched?.second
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
    private fun handleFinalResult(candidates: List<String>) {
        DiagnosticLog.add(
            "ASR",
            "results candidates=${candidates.size} " +
                "over=${candidates.any { splitAtEndKeyword(it) != null }} " +
                "tail=「${DiagnosticLog.tail(candidates.firstOrNull().orEmpty())}」",
        )
        cancelPendingFinalize()
        // 確定結果が空で返る端末があるため、その場合は直前の途中結果を採用する。
        val effectiveCandidates =
            candidates.filter { it.isNotEmpty() }.ifEmpty { listOf(latestPartial) }
        latestPartial = ""
        val effective = effectiveCandidates.firstOrNull().orEmpty()
        if (effective.isNotEmpty()) {
            consecutiveErrors = 0
            // 全候補を走査し、どれかが終話キーワードで終わっていれば確定する。
            val before = effectiveCandidates.firstNotNullOfOrNull { splitAtEndKeyword(it) }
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
        DiagnosticLog.add(
            "ASR",
            "finalized len=${finalText.length} restarts=$restartCount " +
                "tail=「${DiagnosticLog.tail(finalText)}」",
        )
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
     * 終話とみなさない。照合は正規化後の文字列で行い、返す「前部分」は
     * 元テキストから切り出す（正規化で文字が消えても位置がずれないよう対応表を持つ）。
     */
    private fun splitAtEndKeyword(text: String): String? {
        val normalized = normalizeForKeyword(text)
        for (keyword in endKeywords) {
            if (!normalized.text.endsWith(keyword)) continue
            val keywordStartInNormalized = normalized.text.length - keyword.length
            val originalStart = if (keywordStartInNormalized == 0) {
                0
            } else {
                normalized.originalEndIndices[keywordStartInNormalized - 1]
            }
            return text.substring(0, originalStart)
                .trimEnd { it in IGNORED_CHARS }
                .trim()
        }
        return null
    }

    /** 正規化結果。[originalEndIndices] は正規化後の各文字に対応する元テキストの終端位置。 */
    private class NormalizedText(val text: String, val originalEndIndices: List<Int>)

    /**
     * 終話判定用の正規化:
     *  - カタカナ→ひらがな（オーバー→おーばー、オーヴァー→おーゔぁー）
     *  - 空白・句読点の除去（「オーバー 。」「おー ばー」等を吸収）
     *  - 長音「ー」の連続を1つに（オーバーー→おーばー）
     *  - 英字は小文字化（Over→over）
     */
    private fun normalizeForKeyword(text: String): NormalizedText {
        val builder = StringBuilder()
        val endIndices = mutableListOf<Int>()
        for ((index, rawChar) in text.withIndex()) {
            if (rawChar in IGNORED_CHARS) continue
            var ch = rawChar
            if (ch in 'ァ'..'ヶ') {
                ch = (ch.code - 0x60).toChar()
            }
            ch = ch.lowercaseChar()
            if (ch == 'ー' && builder.isNotEmpty() && builder.last() == 'ー') {
                // 連続する長音は吸収する。対応表の終端だけ進めておく。
                endIndices[endIndices.lastIndex] = index + 1
                continue
            }
            builder.append(ch)
            endIndices.add(index + 1)
        }
        return NormalizedText(builder.toString(), endIndices)
    }

    /** 認識候補を全件返す（第1候補が最有力）。 */
    private fun extractTexts(bundle: Bundle?): List<String> {
        val matches = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        return matches?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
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
