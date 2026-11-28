package org.eu.ankodayo.musewalkietalkie

/**
 * 会話の4状態。
 *
 * IDLE      : 待機中。マイクもTTSも動いていない。
 * SPEAKING  : アシスタント応答をTTSで読み上げ中。マイクはミュート（SpeechRecognizerを起動しない）。
 * LISTENING : ユーザー発話を録音・認識中。マイクON。
 * SENDING   : 確定したユーザー発話をMuseへ送信中（モック/実API）。
 */
enum class ConversationState {
    IDLE,
    SPEAKING,
    LISTENING,
    SENDING,
}

/** 会話ログの1エントリ。 */
data class ConversationEntry(
    val speaker: Speaker,
    val text: String,
) {
    enum class Speaker { USER, ASSISTANT, SYSTEM }
}
