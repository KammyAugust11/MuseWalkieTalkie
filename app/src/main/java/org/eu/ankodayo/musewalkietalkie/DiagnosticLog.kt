package org.eu.ankodayo.musewalkietalkie

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 実機切り分け用の診断ログ。メモリ保持のみ（直近 [MAX_ENTRIES] 件）。
 *
 * 通話経路がどこで外れて再接続されるか、認識セッションがどこで再開されるかを
 * 設定画面で目視・コピーできるようにするためのもの。
 * 会話本文の全文・トークン等の秘密情報は入れないこと
 * （認識テキストは末尾だけ、返事は長さだけを記録する運用）。
 * どのスレッドから呼んでもよい。
 */
object DiagnosticLog {
    // 通話経路・認識の記録を増やしたため、1回の走行ぶんが収まるよう多めに持つ。
    private const val MAX_ENTRIES = 600

    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val line = "${timeFormat.format(Date())} [$tag] $message"
        _entries.value = (_entries.value + line).takeLast(MAX_ENTRIES)
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList()
    }

    fun snapshotText(): String = _entries.value.joinToString("\n")

    /** ログ用にテキスト末尾だけを取り出す（本文全文を残さないため）。 */
    fun tail(text: String, maxChars: Int = 20): String =
        if (text.length <= maxChars) text else "…" + text.takeLast(maxChars)
}
