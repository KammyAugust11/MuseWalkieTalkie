package org.eu.ankodayo.musewalkietalkie.voice

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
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
 * 従来の MODE_IN_COMMUNICATION + startBluetoothSco で代替する。
 * どちらの経路でも、Bluetoothデバイスが存在しない場合はモード変更すら行わない
 * （SCO先が無いのに通信モードへ入ると、本体イヤーピースへ音が回る端末があるため）。
 */
class BluetoothCallAudio(context: Context) {
    companion object {
        private const val TAG = "BluetoothCallAudio"
    }

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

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
     * 通話経路を実測し、外れていれば再設定する。
     *
     * 認識セッションの終了などをきっかけに、システム側が通信デバイスや
     * MODE_IN_COMMUNICATION を外すことがある（実機で2回目以降の読み上げが
     * Bluetoothオーディオ＝音楽経路へ落ちる症状を確認）。「一度設定したから
     * ずっと通話経路のはず」という思い込みをやめ、読み上げ前・録音開始前に
     * 毎ターンここで実測して、必要なら開き直す。
     * 会話セッション外（[start] 前・[stop] 後）では何もしない。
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
                isRouting = false
                startLegacy(am)
            }
        } catch (e: Exception) {
            // BLUETOOTH_CONNECT未許可（SecurityException）など。
            // 途中まで変えた可能性のあるモードを戻し、従来動作にフォールバックする。
            Log.w(TAG, "failed to apply Bluetooth call audio", e)
            DiagnosticLog.add("BT", "reassert failed: ${e.javaClass.simpleName}: ${e.message}")
            if (!isRouting) {
                try {
                    am.mode = AudioManager.MODE_NORMAL
                } catch (ignored: Exception) {
                    // 戻す処理の失敗は無視する（これ以上できることがない）。
                }
            }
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                unregisterDeviceChangedListener(am)
                am.clearCommunicationDevice()
            } else {
                stopLegacy(am)
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop Bluetooth call audio", e)
            DiagnosticLog.add("BT", "stop failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // API 31以降: 通信デバイスがSCO以外へ変わったら「経路喪失」として記録する。
    // ここで即座に開き直すと、システムやカーナビ側の都合と競合して
    // 付け外しのループになりかねないため、再適用は次のターンの
    // reassert()（読み上げ前・録音開始前）に任せる。
    private fun registerDeviceChangedListener(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (deviceChangedListener != null) return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (wantsRouting &&
                device?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                isRouting
            ) {
                Log.w(TAG, "communication device changed away from SCO: ${device?.type}")
                DiagnosticLog.add(
                    "BT",
                    "device changed away from SCO: ${device?.productName} type=${device?.type}",
                )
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
        registerDeviceChangedListener(am)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (am.setCommunicationDevice(scoDevice)) {
            isRouting = true
            DiagnosticLog.add(
                "BT",
                "setCommunicationDevice ok device=${scoDevice.productName} mode=${am.mode}",
            )
        } else {
            am.mode = AudioManager.MODE_NORMAL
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
        am.mode = AudioManager.MODE_IN_COMMUNICATION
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
