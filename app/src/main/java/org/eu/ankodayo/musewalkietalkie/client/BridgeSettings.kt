package org.eu.ankodayo.musewalkietalkie.client

import android.content.Context
import android.content.SharedPreferences

/**
 * Museとの橋渡しに関する設定の保存場所。
 *
 * Museの画面が変わって橋渡しが壊れたときに、アプリを作り直さずに
 * 設定画面から直せるよう、セレクタ類はすべてここに持つ。
 * 空文字は「自動判定（アプリ内蔵の候補を順に試す）」を意味する。
 */
class BridgeSettings(context: Context) {
    companion object {
        const val DEFAULT_CHAT_URL = "https://muse.ai"
        private const val PREFS_NAME = "muse_bridge_settings"
        private const val KEY_CHAT_URL = "chat_url"
        private const val KEY_USE_MOCK = "use_mock"
        private const val KEY_MOBILE_CHROME_UA = "mobile_chrome_ua"
        private const val KEY_INPUT_SELECTOR = "input_selector"
        private const val KEY_SEND_SELECTOR = "send_selector"
        private const val KEY_STOP_SELECTOR = "stop_selector"
        private const val KEY_REPLY_SELECTOR = "reply_selector"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** ウォーキー専用チャットのURL。未設定ならMuseのトップ。 */
    var chatUrl: String
        get() = prefs.getString(KEY_CHAT_URL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_CHAT_URL
        set(value) = prefs.edit().putString(KEY_CHAT_URL, value.trim()).apply()

    /** 開発用：Museに接続せず、定型文を返すモックを使う。 */
    var useMock: Boolean
        get() = prefs.getBoolean(KEY_USE_MOCK, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_MOCK, value).apply()

    /**
     * WebViewの目印（wv）を外し、モバイル版Chromeとして名乗る。
     * 埋め込みブラウザを拒否するログイン（Google等）用の回避策。既定はオフ。
     */
    var useMobileChromeUserAgent: Boolean
        get() = prefs.getBoolean(KEY_MOBILE_CHROME_UA, false)
        set(value) = prefs.edit().putBoolean(KEY_MOBILE_CHROME_UA, value).apply()

    /** 入力欄のCSSセレクタ（空なら自動）。 */
    var inputSelector: String
        get() = prefs.getString(KEY_INPUT_SELECTOR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_INPUT_SELECTOR, value.trim()).apply()

    /** 送信ボタンのCSSセレクタ（空なら自動）。 */
    var sendSelector: String
        get() = prefs.getString(KEY_SEND_SELECTOR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SEND_SELECTOR, value.trim()).apply()

    /** 生成停止ボタンのCSSセレクタ（空なら自動）。 */
    var stopSelector: String
        get() = prefs.getString(KEY_STOP_SELECTOR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_STOP_SELECTOR, value.trim()).apply()

    /** あんこの返事1件を指すCSSセレクタ（空なら自動）。 */
    var replySelector: String
        get() = prefs.getString(KEY_REPLY_SELECTOR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_REPLY_SELECTOR, value.trim()).apply()
}
