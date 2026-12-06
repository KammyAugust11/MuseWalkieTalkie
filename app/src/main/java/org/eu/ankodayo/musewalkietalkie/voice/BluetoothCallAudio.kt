package org.eu.ankodayo.musewalkietalkie.voice

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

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

    /** SCOルーティングを有効化済みかどうか。 */
    private var isRouting = false

    /**
     * Bluetooth SCOデバイスがあれば、音声ルーティングをそちらへ切り替える。
     * デバイスが無い・権限が無い・失敗した場合は何もせず、従来動作のままになる。
     */
    fun start() {
        if (isRouting) return
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                startModern(am)
            } else {
                startLegacy(am)
            }
        } catch (e: Exception) {
            // BLUETOOTH_CONNECT未許可（SecurityException）など。
            // 途中まで変えた可能性のあるモードを戻し、従来動作にフォールバックする。
            Log.w(TAG, "failed to start Bluetooth call audio", e)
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
        if (!isRouting) return
        isRouting = false
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                stopLegacy(am)
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            Log.w(TAG, "failed to stop Bluetooth call audio", e)
        }
    }

    // API 31以降: 通信デバイス一覧からSCOデバイスを探して指定する。
    // BLUETOOTH_CONNECT未許可だと一覧取得でSecurityExceptionになるため、
    // 呼び出し側のcatchでフォールバックする前提でここでは捕まえない。
    private fun startModern(am: AudioManager) {
        val scoDevice = am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } ?: return // ヘッドセット未接続なら、モード変更も含め何もしない。
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (am.setCommunicationDevice(scoDevice)) {
            isRouting = true
        } else {
            am.mode = AudioManager.MODE_NORMAL
            Log.w(TAG, "setCommunicationDevice was rejected")
        }
    }

    // API 30以下: ヘッドセットの接続を確認してから、従来方式でSCOを開く。
    @Suppress("DEPRECATION")
    private fun startLegacy(am: AudioManager) {
        if (!isHeadsetConnected()) return
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.startBluetoothSco()
        am.isBluetoothScoOn = true
        isRouting = true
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
