package org.eu.ankodayo.musewalkietalkie.client

/**
 * Museとの会話への送信処理を抽象化するインターフェース。
 *
 * 実装を切り替えるだけで、モック動作と実接続（WebViewブリッジ）を
 * 差し替えられるようにする。
 */
interface MuseConversationClient {
    /**
     * 会話を始める前の接続確認。問題がなければ null、あれば理由を返す。
     * モックのように確認不要な実装は既定の null のままでよい。
     */
    suspend fun preflight(): MuseBridgeException? = null

    /**
     * ユーザーの発話（「オーバー」より前の確定テキスト）をMuseに送信し、
     * アシスタントの応答テキストを受け取る。
     *
     * @param userUtterance ユーザーが発話した内容（確定済みテキスト）
     * @return アシスタントの応答テキスト（TTS読み上げ用。末尾の「オーバー」は
     *         読み上げ側（TextToSpeechWrapper）が付加するので、ここでは含めない）
     * @throws MuseBridgeException 送信できなかった／返事を受け取れなかったとき
     */
    suspend fun send(userUtterance: String): String
}

/**
 * Museとの橋渡しが失敗したときの例外。
 *
 * @param kind 失敗の種類（アプリ側の振る舞いを分けるために使う）
 * @param spokenMessage 利用者にそのまま読み上げ・表示できる文言
 * @param detail 調査用の補足（画面には出さずログに残す）
 */
class MuseBridgeException(
    val kind: Kind,
    val spokenMessage: String,
    val detail: String = "",
) : Exception(if (detail.isEmpty()) spokenMessage else "$spokenMessage ($detail)") {

    enum class Kind {
        /** Muse画面（WebView）がまだ用意できていない。 */
        NOT_READY,

        /** ログインが切れている／ログイン画面にいる。 */
        LOGIN_REQUIRED,

        /** 入力欄が見つからない（画面変更の可能性）。 */
        NO_INPUT,

        /** 送信操作をしたが、発話が画面に現れなかった。 */
        NOT_SENT,

        /** 送信はできたが、返事が始まらなかった。 */
        NO_REPLY,

        /** 返事が制限時間内に完了しなかった。 */
        TIMEOUT,

        /** 端末のWebViewが古く、安全な橋渡しができない。 */
        UNSUPPORTED,
    }

    /**
     * 利用者がMuse画面で何か操作しないと直らない失敗かどうか。
     * true の場合、アプリは会話を止めてMuse画面へ切り替える。
     * false（返事が来ないだけ）の場合は、録音に戻って会話を続ける。
     */
    val needsUserAction: Boolean
        get() = kind != Kind.NO_REPLY && kind != Kind.TIMEOUT
}
