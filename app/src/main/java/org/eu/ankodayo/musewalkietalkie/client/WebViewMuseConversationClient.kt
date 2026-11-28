package org.eu.ankodayo.musewalkietalkie.client

import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * MuseのWebチャット画面をWebViewで包み、[MuseConversationClient] を実装するクラス。
 *
 * 送信はWebページの入力欄・送信ボタンへのJS注入、応答取得はMutationObserverによる
 * 応答コンテナのDOM変化監視（600msの無変化で完了判定）で行う。
 * inputSelector / sendButtonSelector / replyContainerSelector はプレースホルダ
 * （data-testid想定）。実際のMuse Web UIのDOM構造に合わせて確定させる必要がある。
 * このクラスはあくまでスケッチ段階の実装であり、本番運用には残課題の対応が必要：
 *  - JavascriptInterfaceの安全のため、WebViewClient.shouldOverrideUrlLoadingで
 *    Muse公式ドメイン以外への遷移を制限するガードを必ず追加すること
 *  - 応答テキストのクリーニング（タイムスタンプ等の混入除去）
 *  - ページ読込失敗・WebViewクラッシュ時の復旧
 */
class WebViewMuseConversationClient(
    private val museChatUrl: String = "https://muse.example.com/chat",
    private val inputSelector: String = "[data-testid='muse-chat-input']",
    private val sendButtonSelector: String = "[data-testid='muse-chat-send-button']",
    private val replyContainerSelector: String = "[data-testid='muse-assistant-reply']",
    private val timeoutMs: Long = 180_000L,
) : MuseConversationClient {

    companion object {
        private const val BRIDGE_NAME = "MuseWalkieBridge"
        private const val TAG = "WebViewMuseClient"
    }

    private var webView: WebView? = null
    private var pendingReply: CompletableDeferred<String>? = null

    @JavascriptInterface
    fun onAssistantReply(text: String) {
        pendingReply?.let {
            if (!it.isCompleted) it.complete(text)
        }
    }

    fun attachTo(webView: WebView) {
        this.webView = webView
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectObserver()
            }
        }
        webView.addJavascriptInterface(this, BRIDGE_NAME)
        webView.loadUrl(museChatUrl)
    }

    private fun injectObserver() {
        val observeScript = """
            (function() {
                var target = document.querySelector('$replyContainerSelector');
                if (!target) return;
                var lastText = '';
                var timer = null;
                var observer = new MutationObserver(function() {
                    var text = target.innerText || target.textContent || '';
                    if (text === lastText) return;
                    lastText = text;
                    if (timer) clearTimeout(timer);
                    timer = setTimeout(function() {
                        window.$BRIDGE_NAME.onAssistantReply(lastText);
                    }, 600);
                });
                observer.observe(target, { childList: true, subtree: true, characterData: true });
            })();
        """.trimIndent()
        webView?.evaluateJavascript(observeScript, null)
    }

    override suspend fun send(userUtterance: String): String {
        val deferred = CompletableDeferred<String>()
        pendingReply = deferred
        // 注意: スケッチ段階の簡易エスケープ（' のみ）。実運用では
        // バックスラッシュ・改行等も含めた確実なエンコードに置き換えること。
        val escapedText = userUtterance.replace("'", "\\'")
        val script = """
            (function() {
                var input = document.querySelector('$inputSelector');
                var button = document.querySelector('$sendButtonSelector');
                if (!input || !button) return 'NO_INPUT_OR_BUTTON';
                input.focus();
                var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                if (setter) {
                    setter.call(input, '$escapedText');
                } else {
                    input.value = '$escapedText';
                }
                input.dispatchEvent(new Event('input', { bubbles: true }));
                button.click();
                return 'OK';
            })()
        """.trimIndent()
        withContext(Dispatchers.Main) {
            webView?.evaluateJavascript(script, null)
        }
        return try {
            withTimeout(timeoutMs) {
                deferred.await()
            }
        } catch (e: Exception) {
            Log.w(TAG, "send timed out", e)
            pendingReply = null
            throw e
        }
    }
}
