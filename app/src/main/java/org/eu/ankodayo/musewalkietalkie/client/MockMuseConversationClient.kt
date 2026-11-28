package org.eu.ankodayo.musewalkietalkie.client

import kotlinx.coroutines.delay

/**
 * 実接続未実装の間、会話サイクルの動作確認に使うモック実装。
 *
 * ユーザーの発話を受け取り、それを要約したような体裁の応答文を
 * 返すだけの簡易ロジック。実際のLLM呼び出しは行わない。
 * ネットワーク遅延を模すために小さなdelayを入れてある
 * （SENDING状態がUI上で視認できるようにする目的もある）。
 */
class MockMuseConversationClient : MuseConversationClient {
    private var turnCount = 0

    override suspend fun send(userUtterance: String): String {
        // 送信中であることをUIで確認しやすくするため、わずかに待機する。
        delay(800)
        turnCount += 1
        val trimmed = userUtterance.trim()
        if (trimmed.isEmpty()) {
            return "発話が認識できませんでした。もう一度お願いします"
        }
        // 「要約して返す」モック応答。長い発話は先頭だけ引用し、
        // 会話サイクルが回っていることが分かるようにする。
        val preview = if (trimmed.length > 20) trimmed.take(20) + "…" else trimmed
        return when {
            turnCount == 1 ->
                "了解しました。「$preview」についてですね。モック応答で返信しています"
            trimmed.contains("天気") ->
                "モックですが、今日の天気は晴れとお伝えしておきます。「$preview」を受け取りました"
            trimmed.contains("ありがとう") || trimmed.contains("おつかれ") ->
                "どういたしまして。他にも何かあればどうぞ"
            else ->
                "${turnCount}回目の発話「$preview」を受け取りました。これはモック応答です"
        }
    }
}
