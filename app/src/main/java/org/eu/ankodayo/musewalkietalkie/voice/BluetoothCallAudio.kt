package org.eu.ankodayo.musewalkietalkie.voice

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog
import kotlin.coroutines.resume

/**
 * 会話中だけ Bluetooth ヘッドセットの通話回線（HFP/SCO）へ音声を寄せるための
 * ヘルパー。
 *
 * ヘッドセット接続時は、ヘッドセット側のマイクで話し、耳元で読み上げを聞く
 * 本物のトランシーバーに近い使い方を狙う。未接続・権限なし・失敗時はすべて
 * 「何もしない」に倒し、従来の本体スピーカー/マイク動作を変えない。
 *
 * API 31以降は通信デバイス指定（setCommunicationDevice）を使い、それ未満では
 * 従来の MODE_IN_COMMUNICATION + startBluetoothSco で代替する。
 * どちらの経路でも、Bluetoothデバイスが存在しない場合はモード変更すら行わない
 * （SCO先が無いのに通信モードへ入ると、本体イヤーピースへ音が回る端末があるため）。
 *
 * 6秒ルール対策（Fableの設計意見、2026-12-13）:
 * Androidは、通信モード中に「自アプリの再生も録音もない」状態が約6秒続くと
 * MODE_IN_COMMUNICATION を自動で取り消す。標準SpeechRecognizerの録音も
 * TextToSpeechの再生も別プロセスのため、自アプリは無音と見なされ、
 * 1回目だけ通話モードで2回目以降は音楽経路（A2DP）へ落ちる症状につながる。
 * 対策として会話セッション中、自アプリの無音AudioTrack
 * （USAGE_VOICE_COMMUNICATION）を流し続け、AudioFocusもセッション全体で
 * 1回だけ取得する。開始順序は
 *   AudioFocus取得 → MODE_IN_COMMUNICATION → 無音トラック開始
 *   → setCommunicationDevice → 変更リスナーで確定待ち（タイムアウト付き）
 * 終了順序は
 *   無音トラック停止 → clearCommunicationDevice → MODE_NORMAL → フォーカス返却
 * 既存の [reassert] は保険として残すが、1秒未満の連打は避ける。
 */
class BluetoothCallAudio(context: Context) {
    companion object {
        private const val TAG = "BluetoothCallAudio"

        /** 通信デバイス確定待ちのタイムアウト。待てなくても会話は止めない。 */
        private const val CONFIRM_TIMEOUT_MS = 4_000L

        /** reassertによる再適用の最小間隔（車側を不安定にしないための連打回避）。 */
        private const val REAPPLY_MIN_INTERVAL_MS = 1_000L

        /** 無音トラックのサンプルレート。SCOの帯域に合わせた控えめな値でよい。 */
        private const val SILENCE_SAMPLE_RATE = 16_000
    }

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    /** SCOルーティングを有効化済みかどうか（実測で外れたら false に戻す）。 */
    private var isRouting = false

    /**
     * 会話セッション中ずっと通話経路を保持したいかどうか。
     * [start] で true、[stop] で false。ターンごとに閉じることはせず、
     * 経路が外れていたら [reassert] で開き直す。
     */
    private var wantsRouting = false

    /**
     * 通信デバイス変更リスナー（API 31以降のみ生成）。
     * 型を直接書くと古い端末でクラス解決に触れるため Any で保持し、
     * API 31以降の分岐内でのみキャストする。
     */
    private var deviceChangedListener: Any? = null

    /** セッション全体で1回だけ取得するAudioFocusのリクエスト。 */
    private var focusRequest: AudioFocusRequest? = null

    /** AudioFocusを保持中かどうか（恒久的喪失で false に戻し、再取得を許す）。 */
    private var focusHeld = false

    /** 6秒ルール対策の無音AudioTrackと、その書き込みスレッド。 */
    private var silenceTrack: AudioTrack? = null
    @Volatile
    private var silenceRunning = false
    private var silenceThread: Thread? = null

    /** 最後に経路の再適用を試みた時刻（elapsedRealtime）。連打回避用。 */
    private var lastApplyAtMs = 0L

    /** 通信デバイス確定待ちのコールバック（確定=true、タイムアウト/解除=false）。 */
    private var pendingConfirm: ((Boolean) -> Unit)? = null
    private var confirmTimeout: Runnable? = null

    private val voiceAttributes: AudioAttributes
        get() = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    /**
     * Bluetooth SCOデバイスがあれば、音声ルーティングをそちらへ切り替える。
     * デバイスが無い・権限が無い・失敗した場合は何もせず、従来動作のままになる。
     */
    fun start() {
        DiagnosticLog.add("BT", "start")
        wantsRouting = true
        reassert()
    }

    /**
     * [start] した上で、通信デバイスがSCOに確定するまで待つ。
     * setCommunicationDeviceの成功はSCO接続完了を意味しないため、開始直後の
     * 読み上げ・録音が経路確立前に始まらないよう、変更リスナーで確定を待つ。
     * タイムアウト（[CONFIRM_TIMEOUT_MS]）しても会話は止めず、ログに残して進む。
     * @return 確定したら true。デバイス無し・失敗・タイムアウトは false。
     */
    suspend fun startAndAwaitConfirmation(): Boolean {
        start()
        if (!isRouting) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            DiagnosticLog.add("BT", "confirm wait skipped (legacy)")
            return true
        }
        val am = audioManager ?: return false
        if (am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            DiagnosticLog.add(
                "BT",
                "route already confirmed device=${am.communicationDevice?.productName} mode=${am.mode}",
            )
            return true
        }
        val startedAt = SystemClock.elapsedRealtime()
        DiagnosticLog.add("BT", "confirm wait start timeout=${CONFIRM_TIMEOUT_MS}ms mode=${am.mode}")
        val confirmed = suspendCancellableCoroutine { cont ->
            val timeout = Runnable {
                if (pendingConfirm != null) {
                    pendingConfirm = null
                    confirmTimeout = null
                    if (cont.isActive) cont.resume(false)
                }
            }
            confirmTimeout = timeout
            pendingConfirm = { ok ->
                mainHandler.removeCallbacks(timeout)
                confirmTimeout = null
                pendingConfirm = null
                if (cont.isActive) cont.resume(ok)
            }
            mainHandler.postDelayed(timeout, CONFIRM_TIMEOUT_MS)
            cont.invokeOnCancellation {
                mainHandler.removeCallbacks(timeout)
                confirmTimeout = null
                pendingConfirm = null
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        DiagnosticLog.add(
            "BT",
            "confirm wait ${if (confirmed) "confirmed" else "timeout"} elapsed=${elapsed}ms " +
                "device=${am.communicationDevice?.productName} " +
                "type=${am.communicationDevice?.type} mode=${am.mode}",
        )
        return confirmed
    }

    /**
     * 通話経路を実測し、外れていれば再設定する。
     *
     * 認識セッションの終了などをきっかけに、システム側が通信デバイスや
     * MODE_IN_COMMUNICATION を外すことがある（実機で2回目以降の読み上げが
     * Bluetoothオーディオ＝音楽経路へ落ちる症状を確認）。「一度設定したから
     * ずっと通話経路のはず」という思い込みをやめ、読み上げ前・録音開始前に
     * 毎ターンここで実測して、必要なら開き直す。
     * 会話セッション外（[start] 前・[stop] 後）では何もしない。
     * ただし再適用の連打は車側を不安定にするため、最小間隔を空ける。
     */
    @Suppress("DEPRECATION") // API 30以下向け分岐で旧SCO APIを参照するため
    fun reassert() {
        if (!wantsRouting) return
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val current = am.communicationDevice
                if (isRouting &&
                    current?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                    am.mode == AudioManager.MODE_IN_COMMUNICATION
                ) {
                    DiagnosticLog.add(
                        "BT",
                        "reassert ok device=${current?.productName} type=${current.type} mode=${am.mode}",
                    )
                    return // 実測でも通話経路のまま。何もしない。
                }
                if (isRouting) {
                    Log.w(
                        TAG,
                        "call route lost (device=${current?.type}, mode=${am.mode}); re-applying",
                    )
                    DiagnosticLog.add(
                        "BT",
                        "route lost device=${current?.productName} type=${current?.type} mode=${am.mode}; re-applying",
                    )
                } else {
                    DiagnosticLog.add(
                        "BT",
                        "reassert apply device=${current?.productName} type=${current?.type} mode=${am.mode}",
                    )
                }
                if (throttled()) return
                isRouting = false
                startModern(am)
            } else {
                if (isRouting &&
                    am.mode == AudioManager.MODE_IN_COMMUNICATION &&
                    am.isBluetoothScoOn
                ) {
                    DiagnosticLog.add("BT", "reassert ok (legacy) mode=${am.mode} scoOn=true")
                    return
                }
                DiagnosticLog.add(
                    "BT",
                    "reassert apply (legacy) mode=${am.mode} scoOn=${am.isBluetoothScoOn}",
                )
                if (throttled()) return
                isRouting = false
                startLegacy(am)
            }
        } catch (e: Exception) {
            // BLUETOOTH_CONNECT未許可（SecurityException）など。
            // 途中まで変えた可能性のあるモードを戻し、従来動作にフォールバックする。
            Log.w(TAG, "failed to apply Bluetooth call audio", e)
            DiagnosticLog.add("BT", "reassert failed: ${e.javaClass.simpleName}: ${e.message}")
            if (!isRouting) {
                stopSilenceTrack()
                abandonAudioFocus(am)
                try {
                    am.mode = AudioManager.MODE_NORMAL
                } catch (ignored: Exception) {
                    // 戻す処理の失敗は無視する（これ以上できることがない）。
                }
            }
        }
    }

    /** 再適用の最小間隔を空ける。間隔内なら true（今回は見送る）。 */
    private fun throttled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastApplyAtMs != 0L && now - lastApplyAtMs < REAPPLY_MIN_INTERVAL_MS) {
            DiagnosticLog.add(
                "BT",
                "reapply throttled (${now - lastApplyAtMs}ms since last apply)",
            )
            return true
        }
        return false
    }

    /**
     * ルーティングを解除し、音声モードを通常へ戻す。未開始なら何もしない。
     * 終了順序: 無音トラック停止 → clearCommunicationDevice → MODE_NORMAL
     * → フォーカス返却。
     */
    fun stop() {
        if (!wantsRouting && !isRouting) return
        val am = audioManager
        DiagnosticLog.add(
            "BT",
            "stop device=${am?.communicationDeviceOrNull()?.productName} mode=${am?.mode}",
        )
        // 先に意図を落とす（解除に伴うデバイス変更通知で再適用しないため）。
        wantsRouting = false
        isRouting = false
        // 確定待ちが残っていたら、待たずに進ませる。
        pendingConfirm?.invoke(false)
        if (am == null) return
        try {
            stopSilenceTrack()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                unregisterDeviceChangedListener(am)
                am.clearCommunicationDevice()
                DiagnosticLog.add("BT", "clearCommunicationDevice mode=${am.mode}")
            } else {
                stopLegacy(am)
            }
            am.mode = AudioManager.MODE_NORMAL
            DiagnosticLog.add("BT", "mode=NORMAL")
            abandonAudioFocus(am)
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop Bluetooth call audio", e)
            DiagnosticLog.add("BT", "stop failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** API 31未満では communicationDevice が無いため、ログ用に安全に取得する。 */
    private fun AudioManager.communicationDeviceOrNull(): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) communicationDevice else null

    // ---- AudioFocus（セッション全体で1回だけ取得） -------------------------

    private fun requestAudioFocus(am: AudioManager) {
        if (focusHeld) return
        try {
            val request = focusRequest ?: AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
                .setAudioAttributes(voiceAttributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener({ change ->
                    DiagnosticLog.add("BT", "audio focus change=$change mode=${am.mode}")
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS -> focusHeld = false
                        AudioManager.AUDIOFOCUS_GAIN -> focusHeld = true
                    }
                }, mainHandler)
                .build()
                .also { focusRequest = it }
            val result = am.requestAudioFocus(request)
            focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            DiagnosticLog.add(
                "BT",
                "audio focus request result=$result granted=$focusHeld mode=${am.mode}",
            )
        } catch (e: Exception) {
            Log.w(TAG, "failed to request audio focus", e)
            DiagnosticLog.add("BT", "audio focus request failed: ${e.javaClass.simpleName}")
        }
    }

    private fun abandonAudioFocus(am: AudioManager) {
        val request = focusRequest ?: return
        try {
            val result = am.abandonAudioFocusRequest(request)
            DiagnosticLog.add("BT", "audio focus abandon result=$result mode=${am.mode}")
        } catch (e: Exception) {
            Log.w(TAG, "failed to abandon audio focus", e)
            DiagnosticLog.add("BT", "audio focus abandon failed: ${e.javaClass.simpleName}")
        }
        focusHeld = false
    }

    // ---- 無音AudioTrack（6秒ルール対策） -----------------------------------

    /**
     * 自アプリの無音再生を始める。既に再生中なら何もしない。
     * サンプルは全て0なので音は出ないが、OSからは「自アプリが再生中」と
     * 見えるため、通信モードの自動取消（6秒ルール）を防ぐ狙い。
     */
    private fun startSilenceTrack() {
        if (silenceRunning) return
        try {
            val minBuffer = AudioTrack.getMinBufferSize(
                SILENCE_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSize = maxOf(minBuffer, SILENCE_SAMPLE_RATE / 5) // 約0.1秒分以上
            val track = AudioTrack.Builder()
                .setAudioAttributes(voiceAttributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SILENCE_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                DiagnosticLog.add("BT", "silence track init failed state=${track.state}")
                track.release()
                return
            }
            silenceTrack = track
            silenceRunning = true
            track.play()
            DiagnosticLog.add(
                "BT",
                "silence track start rate=$SILENCE_SAMPLE_RATE buffer=$bufferSize " +
                    "playState=${track.playState}",
            )
            // 100ms分の無音（16kHz/mono/16bit = 3200バイト）を書き続ける。
            val chunk = ByteArray(SILENCE_SAMPLE_RATE / 10 * 2)
            silenceThread = Thread({
                while (silenceRunning) {
                    val written = try {
                        track.write(chunk, 0, chunk.size)
                    } catch (e: Exception) {
                        DiagnosticLog.add(
                            "BT",
                            "silence track write failed: ${e.javaClass.simpleName}",
                        )
                        break
                    }
                    if (written < 0) {
                        DiagnosticLog.add("BT", "silence track write error=$written")
                        break
                    }
                }
            }, "walkie-silence-track").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to start silence track", e)
            DiagnosticLog.add("BT", "silence track start failed: ${e.javaClass.simpleName}")
            silenceRunning = false
            silenceTrack?.release()
            silenceTrack = null
        }
    }

    private fun stopSilenceTrack() {
        val track = silenceTrack ?: return
        silenceRunning = false
        silenceTrack = null
        silenceThread = null
        try {
            track.pause()
            track.flush()
            track.stop()
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop silence track", e)
        }
        track.release()
        DiagnosticLog.add("BT", "silence track stop")
    }

    // ---- 通信デバイス変更監視 ----------------------------------------------

    // API 31以降: 通信デバイスの変更を記録する。SCOへ確定したら確定待ちを
    // 解放し、SCO以外へ変わったら「経路喪失」として記録する。
    // ここで即座に開き直すと、システムやカーナビ側の都合と競合して
    // 付け外しのループになりかねないため、再適用は次のターンの
    // reassert()（読み上げ前・録音開始前）に任せる。
    private fun registerDeviceChangedListener(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (deviceChangedListener != null) return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            DiagnosticLog.add(
                "BT",
                "device changed: ${device?.productName} type=${device?.type} mode=${am.mode}",
            )
            if (device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                if (wantsRouting) isRouting = true
                pendingConfirm?.invoke(true)
            } else if (wantsRouting && isRouting) {
                Log.w(TAG, "communication device changed away from SCO: ${device?.type}")
                isRouting = false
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

    // API 31以降: 通信デバイス一覧からSCOデバイスを探して指定する。
    // BLUETOOTH_CONNECT未許可だと一覧取得でSecurityExceptionになるため、
    // 呼び出し側のcatchでフォールバックする前提でここでは捕まえない。
    private fun startModern(am: AudioManager) {
        val scoDevice = am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        if (scoDevice == null) {
            // ヘッドセット未接続なら、モード変更も含め何もしない。
            DiagnosticLog.add("BT", "no SCO device available; keeping normal route")
            return
        }
        lastApplyAtMs = SystemClock.elapsedRealtime()
        registerDeviceChangedListener(am)
        // 順序: AudioFocus取得 → MODE_IN_COMMUNICATION → 無音トラック開始
        // → setCommunicationDevice（確定は変更リスナーで待つ）。
        requestAudioFocus(am)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        DiagnosticLog.add("BT", "mode=IN_COMMUNICATION")
        startSilenceTrack()
        if (am.setCommunicationDevice(scoDevice)) {
            isRouting = true
            DiagnosticLog.add(
                "BT",
                "setCommunicationDevice ok device=${scoDevice.productName} mode=${am.mode}",
            )
        } else {
            stopSilenceTrack()
            am.mode = AudioManager.MODE_NORMAL
            abandonAudioFocus(am)
            Log.w(TAG, "setCommunicationDevice was rejected")
            DiagnosticLog.add("BT", "setCommunicationDevice rejected device=${scoDevice.productName}")
        }
    }

    // API 30以下: ヘッドセットの接続を確認してから、従来方式でSCOを開く。
    @Suppress("DEPRECATION")
    private fun startLegacy(am: AudioManager) {
        if (!isHeadsetConnected()) {
            DiagnosticLog.add("BT", "no headset connected (legacy); keeping normal route")
            return
        }
        lastApplyAtMs = SystemClock.elapsedRealtime()
        requestAudioFocus(am)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        DiagnosticLog.add("BT", "mode=IN_COMMUNICATION (legacy)")
        startSilenceTrack()
        am.startBluetoothSco()
        am.isBluetoothScoOn = true
        isRouting = true
        DiagnosticLog.add("BT", "startBluetoothSco (legacy) mode=${am.mode}")
    }

    @Suppress("DEPRECATION")
    private fun stopLegacy(am: AudioManager) {
        am.stopBluetoothSco()
        am.isBluetoothScoOn = false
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
