package org.eu.ankodayo.musewalkietalkie.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
 * 標準の認識でできないこと（知っておくべき限界）:
 *   - 聞き始める前の音をさかのぼって渡すこと（プリロール）はできない。
 *     マイクは認識サービス側が開くため、準備完了より前の発話は必ず欠ける。
 *   - セッションを作り直す合間は聞いていない。この時間は診断ログの
 *     deafMs として計測している。
 *
 * スレッドについて:
 *   [SpeechRecognizer] はメインスレッドからしか操作できない。本クラスの
 *   公開メソッドは、別スレッドから呼ばれた場合でも内部でメインスレッドに
 *   乗せ替えてから処理する。コールバックもすべてメインスレッドで呼ばれる。
 */
class SpeechRecognizerWrapper(
    context: Context,
    private val settings: VoiceSettings,
    endKeywords: List<String> = EndKeywordMatcher.DEFAULT_END_KEYWORDS,
) : SpeechEngine {
    companion object {
        private const val TAG = "SpeechRecognizerWrapper"

        /** 読み上げ側（TextToSpeechWrapper）が末尾に付ける終話キーワード。 */
        const val DEFAULT_END_KEYWORD = EndKeywordMatcher.DEFAULT_END_KEYWORD

        /**
         * 認識サービスへ優先語として渡す語（Android 13以降、設定でオン・オフ）。
         * 制御語と呼び名だけに絞る。
         */
        private val BIASING_STRINGS = listOf("オーバー", "あんこ")

        /** 正常終了（無音区切り）後に次のセッションを始めるまでの待ち時間。 */
        private const val RESTART_DELAY_MS = 150L

        /** エラー後に次のセッションを始めるまでの待ち時間。 */
        private const val ERROR_RESTART_DELAY_MS = 500L

        /**
         * 始めてすぐ「何も拾えなかった」で落ちた場合に、次のセッションを始めるまでの
         * 待ち時間。2026-12-13の実機ログでは、約1.2秒の無音でcode=7が出たうえに
         * ここで1500ms待つため、話し始めが「聞いていない時間」に入っていた。
         * 無音タイムアウトの延長指定（EXTRA_SPEECH_INPUT_*）は認識サービスに
         * 無視されている様子なので、再開を早めてdeaf時間を減らす。高速な
         * 開始・失敗の繰り返しは、code=11側のバックオフと連続エラー上限で抑える。
         */
        private const val SILENCE_RESTART_DELAY_MS = 400L

        /**
         * code=11（認識サービスとの接続切断）直後の再開待ち時間の初期値と上限。
         * 連続するたびに倍にしていく（700→1400→2800→上限）。
         * 実機ログではcode=7の直後の再開でcode=11が即座に出る型が見えたため、
         * 固定500msの即時再開で連続失敗しないよう段階的に空ける。
         * 準備完了・途中結果・確定結果が来たら初期値に戻す。
         */
        private const val DISCONNECT_RESTART_BASE_DELAY_MS = 700L
        private const val DISCONNECT_RESTART_MAX_DELAY_MS = 3000L

        /**
         * しばらく聞いたうえで無音のまま終わった場合（利用者が考えている間など）に、
         * 次のセッションを始めるまでの待ち時間。ここを長くすると、話し始めた
         * 出だしが「聞いていない時間」に入って欠けるため短くする。
         */
        private const val QUICK_SILENCE_RESTART_DELAY_MS = 300L

        /** これより短く終わったセッションは「始めてすぐ落ちた」とみなす。 */
        private const val SHORT_SESSION_MS = 2000L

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

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** 終話キーワード（「オーバー」）の判定。 */
    private val keywordMatcher = EndKeywordMatcher(endKeywords)

    private var recognizer: SpeechRecognizer? = null
    private var listener: SpeechEngine.Listener? = null

    /** 終了済みセッションで確定したテキストの積み上げ。 */
    private val accumulatedText = StringBuilder()

    /** 現在のセッションで最後に受け取った途中結果。 */
    private var latestPartial = ""

    private var isListening = false

    /** セッション番号。古いセッションからの遅延コールバックを無視するために使う。 */
    private var sessionId = 0
    private var consecutiveErrors = 0

    /** code=11（接続切断）の連続回数。再開バックオフの段数に使う。 */
    private var consecutiveDisconnects = 0

    /** 自動再リスニングの回数。start() でリセットする。 */
    private var restartCount = 0

    // ---- 計測（ターンごと。start() でリセットする）--------------------------
    /** start() が呼ばれた時刻。 */
    private var turnStartedAtMs = 0L

    /** 現在のセッションで startListening を呼んだ時刻。 */
    private var sessionStartedAtMs = 0L

    /** 直前のセッションが終わった時刻（次の準備完了までが「聞いていない時間」）。0 は該当なし。 */
    private var lastSessionEndedAtMs = 0L

    /** 開始要求から最初の準備完了までの時間。未計測は -1。 */
    private var firstReadyLatencyMs = -1L

    /** ターン中にマイクが聞いていなかった時間の合計（セッションの作り直しの合間）。 */
    private var deafMs = 0L

    /** ターン中に発生した認識エラーの番号（発生順）。 */
    private val errorCodes = mutableListOf<Int>()

    /** 途中結果ログの間引き用（最後に記録した時刻）。 */
    private var lastPartialLogAtMs = 0L
    private var pendingRestart: Runnable? = null
    private var pendingFinalize: Runnable? = null

    /** ビープ音量を絞っている間 true。復帰用に絞る前の音量インデックスを保持する。 */
    private var beepDucked = false
    private var savedMusicVolume = 0
    private var savedNotificationVolume = 0

    override val engineName: String = "android-standard"

    override val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(appContext)

    /** 録音・認識を開始する。すでに開始済みなら何もしない。 */
    override fun start(listener: SpeechEngine.Listener) {
        if (!isOnMainThread()) {
            mainHandler.post { start(listener) }
            return
        }
        if (isListening) {
            DiagnosticLog.add("ASR", "start ignored (already listening)")
            return
        }
        DiagnosticLog.add("ASR", "start engine=$engineName")
        this.listener = listener
        accumulatedText.setLength(0)
        latestPartial = ""
        consecutiveErrors = 0
        consecutiveDisconnects = 0
        restartCount = 0
        turnStartedAtMs = SystemClock.elapsedRealtime()
        sessionStartedAtMs = turnStartedAtMs
        lastSessionEndedAtMs = 0L
        firstReadyLatencyMs = -1L
        deafMs = 0L
        errorCodes.clear()
        if (!isAvailable) {
            listener.onError("この端末では音声認識が利用できません")
            return
        }
        isListening = true
        beginSession()
    }

    /** 外部（60秒タイムアウト、手動ボタン、画面終了）から止める。 */
    override fun stop() {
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
    override fun currentAccumulatedText(): String {
        val combined = accumulatedText.toString() + latestPartial
        return keywordMatcher.splitAtEndKeyword(combined) ?: combined.trim()
    }

    override fun turnStats(): SpeechEngine.TurnStats =
        SpeechEngine.TurnStats(
            restarts = restartCount,
            firstReadyLatencyMs = firstReadyLatencyMs,
            deafMs = deafMs,
            errorCodes = errorCodes.toList(),
        )

    // ---- セッション管理 ----------------------------------------------------

    /** 認識エンジンを作り直して新しい認識セッションを開始する。 */
    private fun beginSession() {
        destroyRecognizer()
        latestPartial = ""
        val id = ++sessionId
        val useBiasing = shouldUseBiasing()
        DiagnosticLog.add("ASR", "beginSession #$id restarts=$restartCount biasing=$useBiasing")
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(appContext)
            recognizer = r
            r.setRecognitionListener(createRecognitionListener(id))
            duckBeep()
            sessionStartedAtMs = SystemClock.elapsedRealtime()
            r.startListening(buildIntent(useBiasing))
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            DiagnosticLog.add("ASR", "startListening failed: ${e.javaClass.simpleName}: ${e.message}")
            failFatally("音声認識の開始に失敗しました:${e.message}")
        }
    }

    /** 語彙バイアスを渡すかどうか（Android 13以降で、設定がオンのときだけ）。 */
    private fun shouldUseBiasing(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && settings.useBiasingStrings

    private fun buildIntent(useBiasing: Boolean): Intent =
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
            // 「オーバー」「あんこ」を優先語として渡す。効くかどうかは認識サービス次第
            // （対応していないサービスは単に無視する）。
            if (useBiasing) {
                putStringArrayListExtra(
                    RecognizerIntent.EXTRA_BIASING_STRINGS,
                    ArrayList(BIASING_STRINGS),
                )
            }
        }

    private fun scheduleRestart(delayMs: Long, reason: String = "") {
        restartCount += 1
        DiagnosticLog.add(
            "ASR",
            "scheduleRestart #$restartCount delayMs=$delayMs" +
                (if (reason.isEmpty()) "" else " reason=$reason"),
        )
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
            // 開始ビープは鳴り終わっているので音量を戻す。
            restoreBeep()
            if (isStale()) return
            // 準備完了まで来たら接続は回復したとみなし、バックオフを戻す。
            consecutiveDisconnects = 0
            val now = SystemClock.elapsedRealtime()
            val firstSession = firstReadyLatencyMs < 0
            if (firstSession) {
                firstReadyLatencyMs = now - turnStartedAtMs
            }
            if (lastSessionEndedAtMs != 0L) {
                // 直前のセッション終了からここまでは、マイクが聞いていなかった。
                deafMs += now - lastSessionEndedAtMs
                lastSessionEndedAtMs = 0L
            }
            // 頭切れ切り分け用: ここより前に話し始めると頭が欠ける。
            // startToReadyMs が、開始要求から実際に聞き始めるまでの遅れ。
            DiagnosticLog.add(
                "ASR",
                "onReadyForSpeech session=#$id startToReadyMs=${now - sessionStartedAtMs} " +
                    "first=$firstSession deafMs=$deafMs",
            )
            listener?.onReadyForSpeech(firstSession)
        }

        override fun onBeginningOfSpeech() {
            DiagnosticLog.add(
                "ASR",
                "onBeginningOfSpeech session=#$id " +
                    "sinceStartMs=${SystemClock.elapsedRealtime() - sessionStartedAtMs}",
            )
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
            val now = SystemClock.elapsedRealtime()
            val sessionAgeMs = now - sessionStartedAtMs
            lastSessionEndedAtMs = now
            errorCodes.add(error)
            val message = describeError(error)
            Log.w(TAG, "recognition error:$message")
            DiagnosticLog.add(
                "ASR",
                "onError code=$error ($message) session=#$id sessionAgeMs=$sessionAgeMs " +
                    "consecutive=$consecutiveErrors pendingFinalize=${pendingFinalize != null} " +
                    "tail=「${DiagnosticLog.tail(latestPartial)}」",
            )
            // 終話確定待ちの最中にセッションが落ちた場合は、待たずにそのまま確定する。
            // 確定待ちでなくても、直前の途中結果が「オーバー」で終わっていれば
            // それを最終候補として採用して確定する（エラーで終話を取りこぼさない）。
            val partialBeforeKeyword = keywordMatcher.splitAtEndKeyword(latestPartial)
            if (pendingFinalize != null || partialBeforeKeyword != null) {
                DiagnosticLog.add(
                    "ASR",
                    "adopted partial as final on error code=$error " +
                        "tail=「${DiagnosticLog.tail(latestPartial)}」",
                )
                finalizeUtterance(partialBeforeKeyword.orEmpty())
                return
            }
            when (error) {
                // 「無音で何も拾えなかった」系。致命的ではないので聞き続ける。
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                -> {
                    commitLatestPartial()
                    // しばらく聞いたうえでの無音終了なら、すぐ聞き直す（話し始めの
                    // 出だしを落とさないため）。始めてすぐ落ちた場合は、通話回線が
                    // まだ無音を返している等の不調が疑われるので間隔を空ける。
                    val delayMs = if (sessionAgeMs < SHORT_SESSION_MS) {
                        SILENCE_RESTART_DELAY_MS
                    } else {
                        QUICK_SILENCE_RESTART_DELAY_MS
                    }
                    scheduleRestart(delayMs, reason = "silence code=$error")
                }

                // 権限なし・言語非対応は再試行しても直らない。
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                ERROR_LANGUAGE_NOT_SUPPORTED,
                ERROR_LANGUAGE_UNAVAILABLE,
                -> failFatally(message)

                // 連続再開時の「使用中」など一時的なエラー。回数を限って作り直す。
                // code=11（接続切断）は即時再開で連続失敗しやすいため、
                // 連続回数に応じて再開間隔を段階的に空ける（上限あり）。
                else -> {
                    consecutiveErrors += 1
                    if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                        failFatally(message)
                    } else {
                        commitLatestPartial()
                        if (error == ERROR_SERVER_DISCONNECTED) {
                            consecutiveDisconnects += 1
                            val backoffMs = minOf(
                                DISCONNECT_RESTART_BASE_DELAY_MS shl
                                    (consecutiveDisconnects - 1).coerceAtMost(4),
                                DISCONNECT_RESTART_MAX_DELAY_MS,
                            )
                            scheduleRestart(
                                backoffMs,
                                reason = "disconnect backoff #$consecutiveDisconnects",
                            )
                        } else {
                            scheduleRestart(ERROR_RESTART_DELAY_MS, reason = "error code=$error")
                        }
                    }
                }
            }
        }

        override fun onResults(results: Bundle?) {
            if (isStale()) return
            restoreBeep()
            lastSessionEndedAtMs = SystemClock.elapsedRealtime()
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
        consecutiveDisconnects = 0
        cancelPendingFinalize()
        val matched = candidates.firstNotNullOfOrNull { candidate ->
            keywordMatcher.splitAtEndKeyword(candidate)?.let { candidate to it }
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
        val partial = latestPartial
        DiagnosticLog.add(
            "ASR",
            "results candidates=${candidates.size} " +
                "over=${candidates.any { keywordMatcher.splitAtEndKeyword(it) != null }} " +
                "partialOver=${keywordMatcher.splitAtEndKeyword(partial) != null} " +
                "tail=「${DiagnosticLog.tail(candidates.firstOrNull().orEmpty())}」",
        )
        cancelPendingFinalize()
        consecutiveDisconnects = 0
        // 確定結果が空で返ることがある（2026-12-13実機ログ: partialで全文取得後に
        // candidates=0）。その場合は直前の途中結果を最終候補として採用する。
        // 確定候補があっても終話キーワードが落ちている場合は、途中結果側の
        // 「オーバー」を採用して確定する（再開待ちで終話を取りこぼさない）。
        val nonEmptyCandidates = candidates.filter { it.isNotEmpty() }
        val adoptedPartialAsFinal = nonEmptyCandidates.isEmpty() && partial.isNotEmpty()
        val effectiveCandidates =
            if (adoptedPartialAsFinal) listOf(partial) else nonEmptyCandidates
        latestPartial = ""
        val effective = effectiveCandidates.firstOrNull().orEmpty()
        if (effective.isNotEmpty() || partial.isNotEmpty()) {
            consecutiveErrors = 0
            // 全候補を走査し、どれかが終話キーワードで終わっていれば確定する。
            val beforeFromCandidates = effectiveCandidates.firstNotNullOfOrNull {
                keywordMatcher.splitAtEndKeyword(it)
            }
            val beforeFromPartial = keywordMatcher.splitAtEndKeyword(partial)
            val before = beforeFromCandidates ?: beforeFromPartial
            if (before != null) {
                if (beforeFromCandidates == null || adoptedPartialAsFinal) {
                    DiagnosticLog.add(
                        "ASR",
                        "adopted partial as final (over) " +
                            "candidates=${candidates.size} " +
                            "tail=「${DiagnosticLog.tail(partial)}」",
                    )
                }
                finalizeUtterance(before)
                return
            }
            if (adoptedPartialAsFinal) {
                DiagnosticLog.add(
                    "ASR",
                    "adopted partial as final (no over, keep listening) " +
                        "tail=「${DiagnosticLog.tail(partial)}」",
                )
            }
            if (effective.isNotEmpty()) {
                accumulatedText.append(effective)
                listener?.onPartialText(accumulatedText.toString())
            }
        }
        scheduleRestart(RESTART_DELAY_MS, reason = "final result")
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
            DiagnosticLog.add(
                "ASR",
                "committed partial on restart tail=「${DiagnosticLog.tail(latestPartial)}」",
            )
            accumulatedText.append(latestPartial)
            latestPartial = ""
        }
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
