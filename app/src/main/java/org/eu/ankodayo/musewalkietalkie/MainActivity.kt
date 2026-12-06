package org.eu.ankodayo.musewalkietalkie

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.eu.ankodayo.musewalkietalkie.ui.ConversationScreen
import org.eu.ankodayo.musewalkietalkie.ui.SplashScreen

/**
 * エントリーポイント。
 *
 * 責務は最小限に留める：
 *  - 起動画面（スプラッシュ）の表示
 *  - RECORD_AUDIOのランタイムパーミッション要求
 *  - BLUETOOTH_CONNECTのランタイムパーミッション要求（API 31以降、任意）
 *  - VoiceConversationController（ViewModel）とComposeツリーの接続
 *
 * 会話プロトコルのロジックはすべて VoiceConversationController に閉じている。
 */
class MainActivity : ComponentActivity() {
    private val controller: VoiceConversationController by viewModels {
        VoiceConversationController.factory(application)
    }

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        controller.onMicPermissionResult(granted)
    }

    // 拒否されても従来動作（本体スピーカー/マイク）で会話は継続できるため、
    // 結果に対する処理は持たない。ルーティング可否はBluetoothCallAudio側で
    // 接続のたびに判定する。
    private val requestBluetoothConnectPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // 何もしない（上記コメント参照）。
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 会話中に画面が消灯すると音声認識が止まるため、表示中は消灯させない。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 音量ボタンで読み上げ（メディア音量）を調整できるようにする。
        volumeControlStream = AudioManager.STREAM_MUSIC
        if (savedInstanceState == null) {
            checkAndRequestMicPermission()
            checkAndRequestBluetoothConnectPermission()
        }
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var showSplash by remember { mutableStateOf(true) }
                    LaunchedEffect(Unit) {
                        delay(SPLASH_DURATION_MS)
                        showSplash = false
                    }
                    if (showSplash) {
                        SplashScreen()
                    } else {
                        val uiState by controller.uiState.collectAsStateWithLifecycle()
                        ConversationScreen(
                            uiState = uiState,
                            onStartConversation = controller::startConversation,
                            onMainButtonPressed = controller::onMainButtonPressed,
                            onErrorShown = controller::clearError,
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 設定アプリ側で権限を変更して戻ってきた場合に備えて、毎回状態を取り直す。
        // ここでは拒否時のエラー表示は出さない（出すのは要求ダイアログの結果のみ）。
        controller.onMicPermissionResult(isMicPermissionGranted(), notifyIfDenied = false)
    }

    /** API 31以降でのみ必要な権限。それ未満では常に許可扱いにする。 */
    private fun isBluetoothConnectGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

    private fun checkAndRequestBluetoothConnectPermission() {
        if (!isBluetoothConnectGranted()) {
            requestBluetoothConnectPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun isMicPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    private fun checkAndRequestMicPermission() {
        if (isMicPermissionGranted()) {
            controller.onMicPermissionResult(true)
        } else {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    companion object {
        private const val SPLASH_DURATION_MS = 1400L
    }
}
