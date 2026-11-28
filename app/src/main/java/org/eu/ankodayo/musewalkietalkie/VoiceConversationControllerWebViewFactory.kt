package org.eu.ankodayo.musewalkietalkie

import android.annotation.SuppressLint
import android.app.Application
import android.view.ViewGroup
import android.webkit.WebView
import org.eu.ankodayo.musewalkietalkie.client.WebViewMuseConversationClient

/**
 * WebViewMuseConversationClient を実際に組み込む際の結線スケッチ。
 *
 * ポイント：
 * - WebViewはAndroidの画面を持つView（Activity依存）のため、素のAndroidViewModel
 *   からは直接生成できない。Activity（Context）を使ってWebViewを生成し、
 *   画面に表示せず裏側で動かす「ヘッドレスWebView」として root ViewGroupに
 *   サイズ0で追加するか、可視化してデバッグ用の「Muse画面」を別途用意する
 *   設計も可能（後者はユーザーが実際のWeb UIを見ながら使える利点がある）。
 * - WebViewのライフサイクルはActivityに紐付くため、画面回転や
 *   プロセス再生成時の扱い（WebViewの再生成コスト）は要検討（残課題参照）。
 */
object VoiceConversationControllerWebViewFactory {

    /**
     * ヘッドレスWebViewを生成し、Museのチャットページを読み込んだ
     * WebViewMuseConversationClient を VoiceConversationController に注入する。
     *
     * @param rootContainer WebViewを追加する親ViewGroup（画面に表示したくない場合は
     *   visibility=GONE かつ size=0dpのコンテナを渡す）
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun create(
        application: Application,
        rootContainer: ViewGroup,
        museChatUrl: String = "https://muse.example.com/chat",
    ): VoiceConversationController {
        val webView = WebView(application).apply {
            layoutParams = ViewGroup.LayoutParams(0, 0) // 非表示のヘッドレスWebView
        }
        rootContainer.addView(webView)
        val client = WebViewMuseConversationClient(museChatUrl = museChatUrl)
        client.attachTo(webView)
        return VoiceConversationController(application, client)
    }
}
