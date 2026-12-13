package org.eu.ankodayo.musewalkietalkie

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.eu.ankodayo.musewalkietalkie.ui.ConversationScreen
import org.eu.ankodayo.musewalkietalkie.ui.MuseWebScreen
import org.eu.ankodayo.musewalkietalkie.ui.SettingsScreen
import org.eu.ankodayo.musewalkietalkie.ui.SplashScreen

/**
 * エントリーポイント。
 *
 * 責務は最小限に留める：
 *  - 起動画面（スプラッシュ）の表示
 *  - RECORD_AUDIOのランタイムパーミッション要求
 *  - BLUETOOTH_CONNECTのランタイムパーミッション要求（API 31以降、任意）
 *  - VoiceConversationController（ViewModel）とComposeツリーの接続
 *  - 「会話」「Muse画面」「設定」の3タブの切り替え
 *
 * Muse画面（WebView）は、どのタブを表示していても常に画面の一番下の層に置いたままに
 * する。画面から外すとページ内の処理が止められ、あんこの返事を拾えなくなるため、
 * 他のタブはその上に不透明な面を重ねて表示する。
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
                    var tab by rememberSaveable { mutableStateOf(AppTab.CONVERSATION) }
                    val uiState by controller.uiState.collectAsStateWithLifecycle()
                    val asrModelState by controller.asrModelState.collectAsStateWithLifecycle()

                    // ログイン切れなど、Muse側での操作が必要になったらMuse画面へ切り替える。
                    LaunchedEffect(uiState.museTabRequest) {
                        if (uiState.museTabRequest > 0) tab = AppTab.MUSE
                    }

                    // 戻るボタン：Muse画面ではページを戻り、戻れなければ会話タブへ。
                    BackHandler(enabled = tab != AppTab.CONVERSATION) {
                        if (tab != AppTab.MUSE || !controller.museClient.goBack()) {
                            tab = AppTab.CONVERSATION
                        }
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) {
                            // 一番下の層：Muse画面。常に置いたままにする（上のコメント参照）。
                            MuseWebScreen(client = controller.museClient)
                            // 他のタブは不透明な面を重ねて表示する。
                            if (tab != AppTab.MUSE) {
                                Surface(modifier = Modifier.fillMaxSize()) {
                                    when (tab) {
                                        AppTab.SETTINGS -> SettingsScreen(
                                            settings = controller.bridgeSettings,
                                            voiceSettings = controller.voiceSettings,
                                            asrModelState = asrModelState,
                                            onDownloadAsrModel = controller::downloadAsrModel,
                                            onCancelAsrModelDownload = controller::cancelAsrModelDownload,
                                            onDeleteAsrModel = controller::deleteAsrModel,
                                            onUserAgentChanged = controller.museClient::applyUserAgent,
                                        )
                                        else -> ConversationScreen(
                                            uiState = uiState,
                                            onStartConversation = controller::startConversation,
                                            onMainButtonPressed = controller::onMainButtonPressed,
                                            onErrorShown = controller::clearError,
                                        )
                                    }
                                }
                            }
                        }
                        NavigationBar {
                            NavigationBarItem(
                                selected = tab == AppTab.CONVERSATION,
                                onClick = { tab = AppTab.CONVERSATION },
                                icon = { Icon(Icons.Filled.Mic, contentDescription = null) },
                                label = { Text("会話") },
                            )
                            NavigationBarItem(
                                selected = tab == AppTab.MUSE,
                                onClick = { tab = AppTab.MUSE },
                                icon = { Icon(Icons.Filled.Public, contentDescription = null) },
                                label = { Text("Muse画面") },
                            )
                            NavigationBarItem(
                                selected = tab == AppTab.SETTINGS,
                                onClick = { tab = AppTab.SETTINGS },
                                icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                                label = { Text("設定") },
                            )
                        }
                    }

                    // 起動画面は全体の上に重ねる（裏でMuse画面の読み込みを先に進めておく）。
                    if (showSplash) {
                        Surface(modifier = Modifier.fillMaxSize()) {
                            SplashScreen()
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // ログイン状態を端末に書き出しておく（アプリが終了させられても維持されるように）。
        controller.museClient.flushCookies()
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

/** 画面下部のタブ。 */
enum class AppTab { CONVERSATION, MUSE, SETTINGS }
