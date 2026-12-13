package org.eu.ankodayo.musewalkietalkie.voice

import android.content.Context
import android.content.SharedPreferences

/**
 * 音声まわり（通話経路・合図音・認識の語彙バイアス）の試験用設定。
 *
 * どれも「入れた場合と外した場合を車内で比べる」ためのスイッチで、
 * 既定はすべてオン。設定画面から切り替えられ、次のターンから反映される。
 */
class VoiceSettings(context: Context) {
    companion object {
        private const val PREFS_NAME = "voice_settings"
        private const val KEY_KEEP_CALL_ROUTE_ALIVE = "keep_call_route_alive"
        private const val KEY_PLAY_READY_TONE = "play_ready_tone"
        private const val KEY_USE_BIASING_STRINGS = "use_biasing_strings"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 会話中、アプリ自身が無音を再生し続けて通話経路を保持する。
     *
     * Android 11以降は、通信モードを要求したアプリ自身が約6秒間なにも再生・録音して
     * いないと、OSが通信モードを取り消す。標準の音声認識も読み上げも別アプリの
     * プロセスで動くため、このアプリは「何も鳴らしていない」と見なされ、
     * 2回目以降の読み上げがBluetoothオーディオ（音楽経路）へ落ちる原因になる。
     */
    var keepCallRouteAlive: Boolean
        get() = prefs.getBoolean(KEY_KEEP_CALL_ROUTE_ALIVE, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_CALL_ROUTE_ALIVE, value).apply()

    /** マイクが実際に聞き始めた時点で短い合図音を鳴らす（発話の頭切れ対策）。 */
    var playReadyTone: Boolean
        get() = prefs.getBoolean(KEY_PLAY_READY_TONE, true)
        set(value) = prefs.edit().putBoolean(KEY_PLAY_READY_TONE, value).apply()

    /**
     * 認識サービスへ「オーバー」「あんこ」を優先語として渡す（Android 13以降）。
     * 効くかどうかは認識サービス次第のため、診断ログで比べられるよう切り替え式にする。
     */
    var useBiasingStrings: Boolean
        get() = prefs.getBoolean(KEY_USE_BIASING_STRINGS, true)
        set(value) = prefs.edit().putBoolean(KEY_USE_BIASING_STRINGS, value).apply()
}
