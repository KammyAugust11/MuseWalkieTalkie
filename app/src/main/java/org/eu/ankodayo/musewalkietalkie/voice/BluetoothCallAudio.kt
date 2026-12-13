package org.eu.ankodayo.musewalkietalkie.voice

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog

/**
 * 会話中だけ Bluetooth ヘッドセットの通話回線（HFP/SCO）へ音声を寄せるための
 * ヘルパー。
 *
 * ヘッドセット接続時は、ヘッドセット側のマイクで話し、耳元で読み上げを聞く
 * 本物のトランシーバーに近い使い方を狙う。未接続・権限なし・失敗時はすべて
 * 「何もしない」に倒し、従来の本体スピーカー/マイク動作を変えない。
 *
 * API 31以降は通信デバイス指定（setCommunicationDevice）を使い、それ未満では
 * 従来の MODE_IN_COMMUNICATION + startBluetoothSco で代替する（両者は混ぜない）。
 * どちらの経路でも、Bluetoothデバイスが存在しない場合はモード変更すら行わない
 * （SCO先が無いのに通信モードへ入ると、本体イヤーピースへ音が回る端末があるため）。
 *
 * ■ 通話回線を会話のあいだ保持する手順（この順で行う）
 *   1. 音声フォーカスを会話全体で1回だけ取得する（ターンごとに取り直さない）
 *   2. MODE_IN_COMMUNICATION にする
 *   3. アプリ自身の無音再生（[SilentKeepAlive]）を始める
 *   4. 通信デバイスにSCO機器を指定する
 *   5. 実際にSCOが張られたことを確認してから、読み上げ・録音を始める
 *      （確認は呼び出し側が [isCallRouteReady] で行う）
 *   終了時は逆順に、無音再生の停止 → 通信デバイス解除 → MODE_NORMAL → フォーカス返却。
 *
 * 3が要点。Android 11以降は、通信モードを要求したアプリ自身が約6秒間
 * なにも再生・録音していないと、OSが通信モードを取り消してSCOも閉じる。
 * 標準の音声認識と読み上げは別アプリのプロセスで動くため、無音再生を入れないと
 * 「1回目だけ通話回線、2回目以降は音楽経路」になる。
 *
 * ■ 再適用の上限
 *   カーナビ側がSCOを拒む・遅らせる場合に付け外しを繰り返さないよう、
 *   再適用は [CONNECT_GRACE_MS] 以上の間隔を空けて最大 [MAX_APPLY_ATTEMPTS] 回まで。
 *   それでも張れなければ通常の経路へ戻して [onGaveUp] で知らせ、
 *   [GIVE_UP_HOLD_DOWN_MS] のあいだは再試行しない。
 *
 * すべてメインスレッドから呼ぶこと。
 */
class BluetoothCallAudio(
    context: Context,
    private val settings: VoiceSettings,
) {
    companion object {
        private const val TAG = "BluetoothCallAudio"

        /**
         * 通信デバイスを指定してから、SCOが実際に張られるまで待つ時間。
         * この間は「接続中」とみなし、再適用しない。
         */
        const val CONNECT_GRACE_MS = 3_000L

        /** 張れない状態が続いたときの、再適用の最大回数。 */
        private const val MAX_APPLY_ATTEMPTS = 3

        /** あきらめたあと、次に再試行するまで空ける時間。 */
        private const val GIVE_UP_HOLD_DOWN_MS = 30_000L
    }

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * 通話回線を張れずにあきらめ、通常の経路へ戻したときに1回呼ばれる
     * （その後つながり直してから再びあきらめた場合は、もう一度呼ばれる）。
     */
    var onGaveUp: (() -> Unit)? = null

    /**
     * 通話回線を要求中かどうか（通信モード・通信デバイスを設定済みの状態）。
     * 実際にSCOが張られているかは [isRouteActive] で都度実測する。
     */
    private var isRouting = false

    /**
     * 会話セッション中ずっと通話経路を保持したいかどうか。
     * [start] で true、[stop] で false。ターンごとに閉じることはせず、
     * 経路が外れていたら [reassert] で開き直す。
     */
    private var wantsRouting = false

    /**
     * 通話回線のために何かを確保しているかどうか（通信モード・フォーカス・無音再生など）。
     * 何も確保していないときは、解除処理でも端末の音声設定に一切触れない
     * （ヘッドセット未接続時は「何もしない」を守るため）。
     */
    private var resourcesHeld = false

    /** 実測で通話回線を確認できていない状態での、適用の連続回数。 */
    private var applyAttempts = 0

    /** 最後に適用した時刻（端末起動からの経過ミリ秒）。0 は未適用。 */
    private var lastApplyAtMs = 0L

    /** 最後の適用以降に、通話回線を実測で確認できたかどうか。 */
    private var confirmedSinceApply = false

    /** あきらめて通常の経路へ戻している最中かどうか（[GIVE_UP_HOLD_DOWN_MS] の計測用）。 */
    private var gaveUp = false

    /** あきらめた時刻（端末起動からの経過ミリ秒）。 */
    private var gaveUpAtMs = 0L

    /** あきらめたことを通知済みかどうか。 */
    private var gaveUpNotified = false

    /** 無音再生（6秒ルール対策）。 */
    private val keepAlive = SilentKeepAlive()

    /** 会話セッション中に保持する音声フォーカス。 */
    private var focusRequest: AudioFocusRequest? = null
    private var focusLostPermanently = false

    /**
     * 通信デバイス変更リスナー（API 31以降のみ生成）。
     * 型を直接書くと古い端末でクラス解決に触れるため Any で保持し、
     * API 31以降の分岐内でのみキャストする。
     */
    private var deviceChangedListener: Any? = null

    /** 音声モード変更リスナー（API 31以降のみ生成、診断ログ用）。 */
    private var modeChangedListener: Any? = null

    /** SCO音声の接続状態の通知受信（診断ログ用）。 */
    private var scoReceiverRegistered = false
    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR,
            )
            val previous = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR,
            )
            // モードは保ったままここだけ切断になる場合は、カーナビ・Bluetooth側の都合。
            DiagnosticLog.add(
                "BT",
                "SCO audio ${describeScoState(previous)} -> ${describeScoState(state)} " +
                    "mode=${audioManager?.mode} keepAlive=${keepAlive.isActive}",
            )
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        // 認識サービスが録音中だけフォーカスを取りに来ることがあるが、
        // 一時的な喪失では何も手放さない（ここで経路を閉じると不安定の元になる）。
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            focusLostPermanently = true
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focusLostPermanently = false
        }
        DiagnosticLog.add("BT", "audio focus change=${describeFocusChange(change)}")
    }

    /**
     * Bluetooth SCOデバイスがあれば、音声ルーティングをそちらへ切り替える。
     * デバイスが無い・権限が無い・失敗した場合は何もせず、従来動作のままになる。
     */
    fun start() {
        DiagnosticLog.add("BT", "start keepAliveSetting=${settings.keepCallRouteAlive}")
        wantsRouting = true
        applyAttempts = 0
        lastApplyAtMs = 0L
        confirmedSinceApply = false
        gaveUp = false
        gaveUpAtMs = 0L
        gaveUpNotified = false
        audioManager?.let { registerDiagnostics(it) }
        reassert()
    }

    /**
     * いま読み上げ・録音を始めてよい状態かどうか。
     *
     * 通話回線を使わない場合（ヘッドセット未接続・あきらめた後など）は、
     * 待つ理由が無いので true を返す。通話回線を要求中の場合は、
     * 実測でSCOが張られていれば true。
     * SCOの確立には1秒前後かかるため、要求直後に読み上げや録音を始めると
     * 出だしが欠ける。呼び出し側はこれが true になるのを少し待つこと。
     */
    fun isCallRouteReady(): Boolean {
        if (!wantsRouting || !isRouting) return true
        val am = audioManager ?: return true
        return try {
            val active = isRouteActive(am)
            if (active) noteConfirmed("ready check")
            active
        } catch (e: Exception) {
            // 実測できない場合は待たせない（従来どおり先へ進む）。
            true
        }
    }

    /**
     * 通話経路を実測し、外れていれば再設定する。
     *
     * 「一度設定したからずっと通話経路のはず」という思い込みをやめ、
     * 読み上げ前・録音開始前に毎ターンここで実測して、必要なら開き直す。
     * 無音再生で保持していても、カーナビ側の都合で切れることはあるため、
     * その場合の保険として残している。
     * 会話セッション外（[start] 前・[stop] 後）では何もしない。
     */
    fun reassert() {
        if (!wantsRouting) return
        val am = audioManager ?: return
        try {
            if (isRouteActive(am)) {
                noteConfirmed("reassert")
                // 無音再生がエラーで止まっていたら掛け直す。
                ensureKeepAlive()
                DiagnosticLog.add("BT", "reassert ok ${describeRoute(am)}")
                return // 実測でも通話経路のまま。何もしない。
            }

            val sinceApplyMs = SystemClock.elapsedRealtime() - lastApplyAtMs
            if (isRouting && !confirmedSinceApply && sinceApplyMs < CONNECT_GRACE_MS) {
                // 要求したばかりで、まだSCOの確立待ち。ここで再適用すると
                // 接続処理と競合するので何もしない。
                DiagnosticLog.add(
                    "BT",
                    "reassert: connecting (${sinceApplyMs}ms since apply) ${describeRoute(am)}",
                )
                return
            }

            if (applyAttempts >= MAX_APPLY_ATTEMPTS) {
                if (!gaveUp) {
                    // 上限まで試しても張れなかった。通常の経路へ戻して知らせる。
                    giveUp(am)
                    return
                }
                val sinceGiveUpMs = SystemClock.elapsedRealtime() - gaveUpAtMs
                if (sinceGiveUpMs < GIVE_UP_HOLD_DOWN_MS) {
                    DiagnosticLog.add(
                        "BT",
                        "reassert skipped (gave up; retry in " +
                            "${(GIVE_UP_HOLD_DOWN_MS - sinceGiveUpMs) / 1000}s)",
                    )
                    return
                }
                DiagnosticLog.add("BT", "hold-down elapsed; trying the call route again")
                gaveUp = false
                applyAttempts = 0
            }

            if (isRouting) {
                Log.w(TAG, "call route lost (${describeRoute(am)}); re-applying")
                DiagnosticLog.add(
                    "BT",
                    "route lost ${describeRoute(am)} keepAlive=${keepAlive.isActive}; " +
                        "re-applying (attempt ${applyAttempts + 1}/$MAX_APPLY_ATTEMPTS)",
                )
            } else {
                DiagnosticLog.add(
                    "BT",
                    "reassert apply ${describeRoute(am)} " +
                        "(attempt ${applyAttempts + 1}/$MAX_APPLY_ATTEMPTS)",
                )
            }
            isRouting = false
            apply(am)
        } catch (e: Exception) {
            // BLUETOOTH_CONNECT未許可（SecurityException）など。
            // 途中まで変えた可能性のある状態を戻し、従来動作にフォールバックする。
            Log.w(TAG, "failed to apply Bluetooth call audio", e)
            DiagnosticLog.add("BT", "reassert failed: ${e.javaClass.simpleName}: ${e.message}")
            isRouting = false
            releaseRoute(am)
        }
    }

    /** ルーティングを解除し、音声モードを通常へ戻す。未開始なら何もしない。 */
    fun stop() {
        if (!wantsRouting && !isRouting) return
        DiagnosticLog.add("BT", "stop")
        // 先に意図を落とす（解除に伴うデバイス変更通知で再適用しないため）。
        wantsRouting = false
        isRouting = false
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                unregisterDeviceChangedListener(am)
            } catch (e: Exception) {
                Log.w(TAG, "failed to unregister device listener", e)
            }
        }
        releaseRoute(am)
        unregisterDiagnostics(am)
    }

    // ---- 実測・記録 --------------------------------------------------------

    /** 通話回線が実際に張られているか（要求しただけの状態では false）。 */
    @Suppress("DEPRECATION") // API 30以下向け分岐で旧SCO APIを参照するため
    private fun isRouteActive(am: AudioManager): Boolean {
        if (!isRouting) return false
        if (am.mode != AudioManager.MODE_IN_COMMUNICATION) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // communicationDevice は「SCOを要求中だがまだ張れていない」間は
            // SCO機器を返さないため、これがSCOなら実際に張られている。
            am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } else {
            am.isBluetoothScoOn
        }
    }

    /** 通話回線を実測で確認できたときの記録。連続回数などを初期化する。 */
    private fun noteConfirmed(source: String) {
        if (confirmedSinceApply) return
        confirmedSinceApply = true
        val sinceApplyMs = SystemClock.elapsedRealtime() - lastApplyAtMs
        DiagnosticLog.add(
            "BT",
            "call route confirmed ($source) ${sinceApplyMs}ms after apply attempts=$applyAttempts",
        )
        applyAttempts = 0
        gaveUp = false
        gaveUpNotified = false
    }

    @Suppress("DEPRECATION")
    private fun describeRoute(am: AudioManager): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = am.communicationDevice
            "device=${device?.productName} type=${device?.type} mode=${am.mode}"
        } else {
            "(legacy) mode=${am.mode} scoOn=${am.isBluetoothScoOn}"
        }

    private fun describeScoState(state: Int): String = when (state) {
        AudioManager.SCO_AUDIO_STATE_CONNECTED -> "CONNECTED"
        AudioManager.SCO_AUDIO_STATE_CONNECTING -> "CONNECTING"
        AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> "DISCONNECTED"
        AudioManager.SCO_AUDIO_STATE_ERROR -> "ERROR"
        else -> "UNKNOWN($state)"
    }

    private fun describeFocusChange(change: Int): String = when (change) {
        AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
        AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_TRANSIENT_CAN_DUCK"
        else -> "UNKNOWN($change)"
    }

    // ---- 適用・解除 --------------------------------------------------------

    private fun apply(am: AudioManager) {
        val attempted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startModern(am)
        } else {
            startLegacy(am)
        }
        if (attempted) {
            applyAttempts += 1
            lastApplyAtMs = SystemClock.elapsedRealtime()
            confirmedSinceApply = false
        }
    }

    /**
     * 通話回線を張れなかったので、通常の経路へ戻して知らせる。
     * 通信モードのままにすると本体イヤーピースへ音が回る端末があるため、必ず戻す。
     * [wantsRouting] は残すので、あきらめてから [GIVE_UP_HOLD_DOWN_MS] 経過後の
     * reassert で再試行する。
     */
    private fun giveUp(am: AudioManager) {
        Log.w(TAG, "giving up the call route after $applyAttempts attempts")
        DiagnosticLog.add(
            "BT",
            "gave up after $applyAttempts attempts; falling back to the normal route " +
                "for ${GIVE_UP_HOLD_DOWN_MS / 1000}s",
        )
        gaveUp = true
        gaveUpAtMs = SystemClock.elapsedRealtime()
        isRouting = false
        releaseRoute(am)
        if (!gaveUpNotified) {
            gaveUpNotified = true
            onGaveUp?.invoke()
        }
    }

    /**
     * 通話回線のために確保したものをすべて手放す。何も確保していなければ何もしない。
     * 順序: 無音再生の停止 → 通信デバイス解除 → MODE_NORMAL → フォーカス返却。
     */
    private fun releaseRoute(am: AudioManager) {
        if (!resourcesHeld) return
        resourcesHeld = false
        keepAlive.stop()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                stopLegacy(am)
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to clear the communication device", e)
            DiagnosticLog.add("BT", "clear failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            am.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            Log.w(TAG, "failed to restore the audio mode", e)
        }
        abandonFocus(am)
    }

    /** 無音再生を（設定がオンなら）始める。すでに再生中なら何もしない。 */
    private fun ensureKeepAlive() {
        if (!settings.keepCallRouteAlive) {
            if (keepAlive.isActive) {
                keepAlive.stop()
                DiagnosticLog.add("BT", "keep-alive stopped (setting off)")
            }
            return
        }
        if (keepAlive.isActive) return
        val started = keepAlive.start()
        DiagnosticLog.add("BT", "keep-alive start ok=$started")
    }

    /** 会話セッション用の音声フォーカスを取得する。保持中なら何もしない。 */
    private fun requestFocus(am: AudioManager) {
        if (focusRequest != null && !focusLostPermanently) return
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
            .also { focusRequest = it }
        val result = am.requestAudioFocus(request)
        focusLostPermanently = false
        DiagnosticLog.add(
            "BT",
            "audio focus request granted=${result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED}",
        )
    }

    private fun abandonFocus(am: AudioManager) {
        val request = focusRequest ?: return
        focusRequest = null
        focusLostPermanently = false
        try {
            am.abandonAudioFocusRequest(request)
        } catch (e: Exception) {
            Log.w(TAG, "failed to abandon audio focus", e)
        }
    }

    // API 31以降: 通信デバイス一覧からSCOデバイスを探して指定する。
    // BLUETOOTH_CONNECT未許可だと一覧取得でSecurityExceptionになるため、
    // 呼び出し側のcatchでフォールバックする前提でここでは捕まえない。
    // 戻り値は「SCO機器があり、適用を試みたか」（再適用回数の数え方に使う）。
    private fun startModern(am: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val scoDevice = am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        if (scoDevice == null) {
            // ヘッドセット未接続。会話の途中で切断された場合に通信モードだけが
            // 残らないよう、確保済みのものは手放して通常の経路に戻す。
            DiagnosticLog.add("BT", "no SCO device available; keeping normal route")
            releaseRoute(am)
            return false
        }
        registerDeviceChangedListener(am)
        resourcesHeld = true
        requestFocus(am)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        // 通信デバイスを指定する前に、自アプリの再生を始めておく
        // （モードを要求したアプリが「再生中」である状態を先に作る）。
        ensureKeepAlive()
        if (am.setCommunicationDevice(scoDevice)) {
            isRouting = true
            DiagnosticLog.add(
                "BT",
                "setCommunicationDevice accepted device=${scoDevice.productName} mode=${am.mode}",
            )
        } else {
            Log.w(TAG, "setCommunicationDevice was rejected")
            DiagnosticLog.add("BT", "setCommunicationDevice rejected device=${scoDevice.productName}")
            releaseRoute(am)
        }
        return true
    }

    // API 30以下: ヘッドセットの接続を確認してから、従来方式でSCOを開く。
    @Suppress("DEPRECATION")
    private fun startLegacy(am: AudioManager): Boolean {
        if (!isHeadsetConnected()) {
            DiagnosticLog.add("BT", "no headset connected (legacy); keeping normal route")
            releaseRoute(am)
            return false
        }
        resourcesHeld = true
        requestFocus(am)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        ensureKeepAlive()
        am.startBluetoothSco()
        am.isBluetoothScoOn = true
        isRouting = true
        DiagnosticLog.add("BT", "startBluetoothSco (legacy) mode=${am.mode}")
        return true
    }

    @Suppress("DEPRECATION")
    private fun stopLegacy(am: AudioManager) {
        am.stopBluetoothSco()
        am.isBluetoothScoOn = false
    }

    // ---- リスナー ----------------------------------------------------------

    // API 31以降: 通信デバイスの変化を記録する。
    // SCOから外れたのを見てここで即座に開き直すと、システムやカーナビ側の都合と
    // 競合して付け外しのループになりかねないため、再適用は次のターンの
    // reassert()（読み上げ前・録音開始前）に任せる。
    private fun registerDeviceChangedListener(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (deviceChangedListener != null) return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (!wantsRouting) return@OnCommunicationDeviceChangedListener
            if (device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                if (isRouting) noteConfirmed("device changed")
            } else if (isRouting) {
                Log.w(TAG, "communication device changed away from SCO: ${device?.type}")
                // 無音再生中（keepAlive=true）にここへ来る場合は、アプリ側の
                // 6秒ルールではなく、カーナビ・Bluetooth側で切られた可能性が高い。
                DiagnosticLog.add(
                    "BT",
                    "device changed away from SCO: ${device?.productName} type=${device?.type} " +
                        "mode=${audioManager?.mode} keepAlive=${keepAlive.isActive}",
                )
            }
        }
        deviceChangedListener = listener
        am.addOnCommunicationDeviceChangedListener(appContext.mainExecutor, listener)
    }

    private fun unregisterDeviceChangedListener(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener =
            deviceChangedListener as? AudioManager.OnCommunicationDeviceChangedListener
                ?: return
        deviceChangedListener = null
        am.removeOnCommunicationDeviceChangedListener(listener)
    }

    /** 診断ログ用の監視（音声モードの変化、SCO音声の接続状態）を始める。 */
    private fun registerDiagnostics(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeChangedListener == null) {
                val listener = AudioManager.OnModeChangedListener { mode ->
                    // 無音再生なし（keepAlive=false）で、自アプリの音が止まって約6秒後に
                    // mode=0（NORMAL）へ変わるなら、6秒ルールによる取り消し。
                    DiagnosticLog.add(
                        "BT",
                        "audio mode changed to $mode keepAlive=${keepAlive.isActive} " +
                            "wants=$wantsRouting",
                    )
                }
                modeChangedListener = listener
                am.addOnModeChangedListener(appContext.mainExecutor, listener)
            }
            if (!scoReceiverRegistered) {
                ContextCompat.registerReceiver(
                    appContext,
                    scoReceiver,
                    IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                scoReceiverRegistered = true
            }
        } catch (e: Exception) {
            // 監視は記録のためだけのもの。失敗しても会話は続ける。
            Log.w(TAG, "failed to register diagnostics", e)
        }
    }

    private fun unregisterDiagnostics(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (modeChangedListener as? AudioManager.OnModeChangedListener)?.let {
                    am.removeOnModeChangedListener(it)
                }
                modeChangedListener = null
            }
            if (scoReceiverRegistered) {
                scoReceiverRegistered = false
                appContext.unregisterReceiver(scoReceiver)
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to unregister diagnostics", e)
        }
    }

    /**
     * API 30以下向けのヘッドセット接続確認。
     * BLUETOOTHはAPI 30以下では通常パーミッション（インストール時許可）のため、
     * ランタイム許可なしで参照できる。
     */
    private fun isHeadsetConnected(): Boolean {
        return try {
            val manager =
                appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter ?: return false
            adapter.isEnabled &&
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) ==
                BluetoothProfile.STATE_CONNECTED
        } catch (e: Exception) {
            Log.w(TAG, "failed to check Bluetooth headset connection", e)
            false
        }
    }
}
