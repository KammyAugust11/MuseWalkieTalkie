package org.eu.ankodayo.musewalkietalkie.voice

/**
 * 「オーバー」まで聞き続ける音声認識エンジンの共通の窓口。
 *
 * 会話の制御側（VoiceConversationController）はこの窓口だけを使う。
 * いまの実装は Android標準の認識（[SpeechRecognizerWrapper]）のみだが、
 * 端末内で動く別の認識エンジンを後から追加し、同じ条件で比べられるようにしてある
 * （比較に使う数値は [TurnStats] と診断ログの TURN 行）。
 *
 * 公開メソッドはメインスレッドから呼ぶこと。コールバックもメインスレッドで呼ばれる。
 */
interface SpeechEngine {
    /** 診断ログに残すエンジン名（比較時にどちらの結果か分かるようにする）。 */
    val engineName: String

    /** この端末で使えるかどうか。 */
    val isAvailable: Boolean

    /**
     * 直近に発話が確定した理由（診断ログの TURN 行に残す）。
     * over=「オーバー」検出、silence=無音での自動確定。
     */
    val lastFinalizeReason: String
        get() = "over"

    /**
     * 時間のかかる準備（モデルの読み込みなど）を先に始めておく。
     * 準備が要らないエンジンは何もしない。呼ばなくても [start] は動く
     * （その場合は最初の [start] が準備を待つ）。
     */
    fun prepare() {}

    /** 録音・認識を開始する。すでに開始済みなら何もしない。 */
    fun start(listener: Listener)

    /** 外部（60秒タイムアウト、手動ボタン、画面終了）から止める。 */
    fun stop()

    /**
     * 現在までに認識できているテキスト（末尾の終話キーワードは除く）。
     * 手動送信・60秒自動送信で使う。
     */
    fun currentAccumulatedText(): String

    /** 直近の [start] 以降の計測値。[stop] 後も次の [start] までは読める。 */
    fun turnStats(): TurnStats

    /** 認識結果のコールバック群。すべてメインスレッドで呼ばれる。 */
    interface Listener {
        /**
         * マイクが実際に聞き始めたとき。
         * @param firstSession このターンで最初の準備完了なら true
         *   （無音区切り後の自動再開では false）
         */
        fun onReadyForSpeech(firstSession: Boolean) {}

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

    /**
     * 1ターンぶんの計測値。エンジンを比べるときの指標になる。
     *
     * @param restarts 認識を自動で開き直した回数（「録音し直し」の回数）
     * @param firstReadyLatencyMs 開始要求から、最初にマイクが聞き始めるまでの時間。
     *   これが長いほど発話の頭が欠けやすい。未計測は -1
     * @param deafMs 開き直しの合間など、ターン中にマイクが聞いていなかった時間の合計
     * @param errorCodes ターン中に発生した認識エラーの番号（発生順）
     */
    data class TurnStats(
        val restarts: Int,
        val firstReadyLatencyMs: Long,
        val deafMs: Long,
        val errorCodes: List<Int>,
    )
}
