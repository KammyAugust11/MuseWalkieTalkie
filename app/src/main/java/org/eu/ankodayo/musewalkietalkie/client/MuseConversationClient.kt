package org.eu.ankodayo.musewalkietalkie.client

/**
 * Museとの会話への送信処理を抽象化するインターフェース。
 *
 * 実装を切り替えるだけで、モック動作から実際の接続（WebViewブリッジ等）に
 * 差し替えられるようにする。
 *
 * 実接続時の拡張ポイント:
 * - 認証（APIキー/トークン）の付与
 * - セッションID・会話履歴（コンテキスト）の保持と送信
 * - ストリーミング応答への対応（本インターフェースは一括応答のみを想定）
 * - エラー時のリトライ・タイムアウト処理
 */
interface MuseConversationClient {
    /**
     * ユーザーの発話（「オーバー」より前の確定テキスト）をMuseに送信し、
     * アシスタントの応答テキストを受け取る。
     *
     * @param userUtterance ユーザーが発話した内容（確定済みテキスト）
     * @return アシスタントの応答テキスト（TTS読み上げ用。末尾の「オーバー」は
     *         読み上げ側（TextToSpeechWrapper）が付加するので、ここでは含めない）
     */
    suspend fun send(userUtterance: String): String
}
