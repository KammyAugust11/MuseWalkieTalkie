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
        private const val KEY_ENGINE = "speech_engine"
        private const val KEY_ON_DEVICE_MIC = "on_device_mic"
        private const val KEY_ON_DEVICE_SILENCE_SEND_MS = "on_device_silence_send_ms"

        /** 音声認識エンジン: Android標準。 */
        const val ENGINE_STANDARD = "standard"

        /** 音声認識エンジン: 端末内認識（sherpa-onnx）。 */
        const val ENGINE_ON_DEVICE = "on_device"

        /** マイク: 端末に任せる（Bluetoothの通話回線を使っていれば車のマイク）。 */
        const val MIC_AUTO = "auto"

        /** マイク: 本体のマイクを指定する。 */
        const val MIC_BUILT_IN = "built_in"

        /** 無音での自動送信の既定値（ミリ秒）。 */
        const val DEFAULT_SILENCE_SEND_MS = 3000L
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

    /**
     * 音声認識エンジン（[ENGINE_STANDARD] / [ENGINE_ON_DEVICE]）。
     * 端末内認識を選んでも、モデルが未ダウンロードなら標準の認識で動く。
     * 切り替えは次の「会話を開始」から反映される。
     */
    var engine: String
        get() = prefs.getString(KEY_ENGINE, ENGINE_STANDARD) ?: ENGINE_STANDARD
        set(value) = prefs.edit().putString(KEY_ENGINE, value).apply()

    /**
     * 端末内認識で使うマイク（[MIC_AUTO] / [MIC_BUILT_IN]）。
     * 車のマイク（通話回線）は帯域が狭く、認識に不利なことがある。
     * 本体のマイクのほうが聞き取りやすいかを比べるための切り替え。
     * 標準の認識ではマイクを選べないため、端末内認識でだけ効く。
     */
    var onDeviceMic: String
        get() = prefs.getString(KEY_ON_DEVICE_MIC, MIC_AUTO) ?: MIC_AUTO
        set(value) = prefs.edit().putString(KEY_ON_DEVICE_MIC, value).apply()

    /**
     * 端末内認識で、話し終えてからこの時間（ミリ秒）の無音が続いたら送信する。0なら無効。
     * 端末内認識は「オーバー」を聞き落とすことがあるため、その保険として使う。
     */
    var onDeviceSilenceSendMs: Long
        get() = prefs.getLong(KEY_ON_DEVICE_SILENCE_SEND_MS, DEFAULT_SILENCE_SEND_MS)
        set(value) = prefs.edit().putLong(KEY_ON_DEVICE_SILENCE_SEND_MS, value).apply()
}
