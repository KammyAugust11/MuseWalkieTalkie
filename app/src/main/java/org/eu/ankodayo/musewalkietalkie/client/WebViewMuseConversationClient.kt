package org.eu.ankodayo.musewalkietalkie.client

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.util.Log
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID
import kotlin.coroutines.resume

/**
 * MuseのWebチャット画面をWebViewで包み、[MuseConversationClient] を実装するクラス。
 *
 * 役割分担:
 *  - 本クラス: WebViewの設定、行き先ドメインの制限、スクリプトの注入、
 *    ページからの通知の受け取りと検証、失敗の分類
 *  - [MuseBridgeScripts]: ページ内で動くJavaScript（入力・送信・返事の監視）
 *  - [BridgeSettings]: 専用チャットのURLやセレクタなど、後から直せる設定
 *
 * 安全面の方針:
 *  - ページからアプリへの通知は addWebMessageListener を使い、送信元を
 *    Museのドメイン・メインの枠に限定する（広告等の埋め込み枠からは届かない）
 *  - 通知には送信ごとの合言葉(nonce)を要求し、待っていないときの通知は捨てる
 *  - 受け取った文字は読み上げと表示にしか使わない
 *
 * 本クラスは画面を持つWebViewを一時的に預かるだけで、WebView自体の生成と破棄は
 * 画面側（MainActivity）が行う。すべてメインスレッドから使うこと。
 */
class WebViewMuseConversationClient(
    private val settings: BridgeSettings,
) : MuseConversationClient {

    companion object {
        private const val TAG = "WebViewMuseClient"

        /** 返事全体の制限時間。 */
        private const val REPLY_TIMEOUT_MS = 180_000L

        /** 送信操作から、自分の発話が画面に現れるまでの制限時間。 */
        private const val SENT_TIMEOUT_MS = 5_000L

        /** 送信確認から、返事が始まるまでの制限時間。 */
        private const val START_TIMEOUT_MS = 30_000L

        /** 停止ボタンが消えたあと、文字が変わらなければ完了とみなす時間。 */
        private const val SETTLE_MS = 1_500L

        /** 停止ボタンを観測できなかった場合の、文字の沈静化待ち時間。 */
        private const val SETTLE_NO_STOP_MS = 3_000L

        /** 読み上げに回す返事の最大文字数。 */
        private const val MAX_REPLY_CHARS = 4_000

        /** ページの読み込み待ちの上限。 */
        private const val PAGE_READY_TIMEOUT_MS = 15_000L

        /** ページからの通知を受け付ける送信元。 */
        private val BRIDGE_ORIGINS = setOf("https://muse.ai", "https://*.muse.ai")

        /** Muse本体のドメイン（ここにいて入力欄があれば会話可能）。 */
        private val MUSE_DOMAINS = listOf("muse.ai")

        /**
         * アプリ内で開いてよいドメイン。Muse本体と、ログインで経由するページ。
         * デスクトップ版クライアント（muse-windows-anko の main.rs）と同じ一覧。
         */
        private val INTERNAL_DOMAIN_SUFFIXES = listOf(
            "muse.ai", "meta.ai", "auth.meta.com", "google.com", "apple.com",
        )
        private val INTERNAL_EXACT_HOSTS = setOf(
            "accountscenter.meta.com",
            "www.facebook.com", "web.facebook.com", "m.facebook.com",
            "www.instagram.com",
        )

        private fun hostMatches(host: String, domain: String) =
            host == domain || host.endsWith(".$domain")

        fun isMuseHost(host: String?): Boolean {
            val h = host?.lowercase() ?: return false
            return MUSE_DOMAINS.any { hostMatches(h, it) }
        }

        fun isInternalHost(host: String?): Boolean {
            val h = host?.lowercase() ?: return false
            return h in INTERNAL_EXACT_HOSTS || INTERNAL_DOMAIN_SUFFIXES.any { hostMatches(h, it) }
        }
    }

    /** Muse画面の上部に出す、橋渡しの状態表示。 */
    data class BridgeStatus(
        val url: String = "",
        val isLoading: Boolean = false,
        /** 直近の注意・エラー（なければ空）。 */
        val notice: String = "",
    )

    private val _status = MutableStateFlow(BridgeStatus())
    val status: StateFlow<BridgeStatus> = _status.asStateFlow()

    /** WebViewの描画プロセスが落ちた回数。画面側はこれが変わったらWebViewを作り直す。 */
    private val _webViewGeneration = MutableStateFlow(0)
    val webViewGeneration: StateFlow<Int> = _webViewGeneration.asStateFlow()

    private var webView: WebView? = null
    private var bridgeSupported = false

    /** 送信中の合言葉と、その結果の受け取り口。送信中でなければnull。 */
    private var pendingNonce: String? = null
    private var pendingReply: CompletableDeferred<String>? = null

    // ---- WebViewの受け渡し --------------------------------------------------

    /** 画面側が作ったWebViewを預かり、設定して専用チャットを読み込む。 */
    @SuppressLint("SetJavaScriptEnabled")
    fun attach(view: WebView) {
        webView = view
        val context = view.context

        // デバッグ版のみ、PCのChrome（chrome://inspect）から中を調べられるようにする。
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // 端末内のファイルへはアクセスさせない。
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // 新しいウィンドウを開く操作（ログインの別窓など）は同じ画面内で開く。
            setSupportMultipleWindows(false)
        }
        applyUserAgent()

        // ログイン状態（Cookie）を保持する。
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }

        view.webChromeClient = WebChromeClient()
        view.webViewClient = createWebViewClient()

        bridgeSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        if (bridgeSupported) {
            WebViewCompat.addWebMessageListener(
                view,
                MuseBridgeScripts.BRIDGE_NAME,
                BRIDGE_ORIGINS,
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                onBridgeMessage(message, sourceOrigin, isMainFrame)
            }
        } else {
            setNotice("端末のWebViewが古いため、あんこと接続できません。Android System WebViewを更新してください")
        }

        view.loadUrl(settings.chatUrl)
    }

    /** 画面側がWebViewを破棄する前に呼ぶ。 */
    fun detach(view: WebView) {
        if (webView !== view) return
        failPending(MuseBridgeException(MuseBridgeException.Kind.NOT_READY, "Muse画面が閉じられました"))
        CookieManager.getInstance().flush()
        webView = null
    }

    /** ログイン状態を端末に書き出す（アプリが裏に回るときに呼ぶ）。 */
    fun flushCookies() {
        CookieManager.getInstance().flush()
    }

    /** 設定に合わせて、ブラウザの名乗り（User-Agent）を切り替える。 */
    fun applyUserAgent() {
        val view = webView ?: return
        val defaultUa = WebSettings.getDefaultUserAgent(view.context)
        view.settings.userAgentString = if (settings.useMobileChromeUserAgent) {
            // WebViewの目印を外し、同じ端末のモバイル版Chromeと同じ形にする。
            defaultUa.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        } else {
            defaultUa
        }
    }

    // ---- Muse画面の操作（画面のボタンから呼ぶ）--------------------------------

    fun currentUrl(): String = webView?.url.orEmpty()

    fun reload() {
        webView?.reload()
    }

    /** 専用チャット（設定のURL）を開き直す。 */
    fun openChat() {
        webView?.loadUrl(settings.chatUrl)
    }

    /** 戻れたら true。 */
    fun goBack(): Boolean {
        val view = webView ?: return false
        if (!view.canGoBack()) return false
        view.goBack()
        return true
    }

    /** いま表示中のページを、ウォーキー専用チャットとして設定に保存する。 */
    fun saveCurrentPageAsChat(): Boolean {
        val url = currentUrl()
        if (!isMuseHost(Uri.parse(url).host)) return false
        settings.chatUrl = url
        return true
    }

    /**
     * 画面構造を採取して文字列で返す（セレクタ確定のための調査用）。
     * 採取できなかった場合は理由を文字列で返す。
     */
    suspend fun captureDom(): String = withContext(Dispatchers.Main.immediate) {
        if (webView == null) return@withContext "Muse画面がまだ用意できていません"
        val config = JSONObject().put("inputSelectors", inputSelectorChain())
        evaluate("${MuseBridgeScripts.CAPTURE}($config)") ?: "採取に失敗しました（ページの読み込み中かもしれません）"
    }

    // ---- MuseConversationClient ---------------------------------------------

    override suspend fun preflight(): MuseBridgeException? = withContext(Dispatchers.Main.immediate) {
        try {
            ensureChatReady()
            DiagnosticLog.add("WEB", "preflight ok")
            null
        } catch (e: MuseBridgeException) {
            DiagnosticLog.add("WEB", "preflight failed kind=${e.kind}")
            setNotice(e.spokenMessage)
            e
        }
    }

    override suspend fun send(userUtterance: String): String = withContext(Dispatchers.Main.immediate) {
        DiagnosticLog.add("WEB", "webview send start len=${userUtterance.length}")
        try {
            ensureChatReady()
            val reply = sendAndAwaitReply(userUtterance)
            DiagnosticLog.add("WEB", "webview reply len=${reply.length}")
            reply
        } catch (e: MuseBridgeException) {
            DiagnosticLog.add("WEB", "webview send failed kind=${e.kind}")
            Log.w(TAG, "bridge failure: ${e.kind} ${e.detail}")
            setNotice(e.spokenMessage)
            throw e
        } finally {
            pendingNonce = null
            pendingReply = null
            // 打ち切り・失敗時にページ側の監視が残らないよう止めておく。
            webView?.evaluateJavascript(MuseBridgeScripts.CANCEL, null)
        }
    }

    private suspend fun sendAndAwaitReply(userUtterance: String): String {
        val view = webView ?: throw notReady()
        val nonce = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        pendingNonce = nonce
        pendingReply = deferred

        val config = JSONObject()
            .put("nonce", nonce)
            .put("text", userUtterance)
            .put("inputSelectors", inputSelectorChain())
            .put("sendSelector", settings.sendSelector)
            .put("stopSelector", settings.stopSelector)
            .put("replySelector", settings.replySelector)
            .put("sentTimeoutMs", SENT_TIMEOUT_MS)
            .put("startTimeoutMs", START_TIMEOUT_MS)
            .put("settleMs", SETTLE_MS)
            .put("settleNoStopMs", SETTLE_NO_STOP_MS)
            .put("maxChars", MAX_REPLY_CHARS)

        view.requestFocus()
        when (val result = evaluate("${MuseBridgeScripts.SEND}($config)")) {
            "STARTED" -> DiagnosticLog.add("WEB", "send script STARTED, awaiting reply")

            "NO_INPUT" -> throw noInput()
            "NO_BRIDGE" -> throw MuseBridgeException(
                MuseBridgeException.Kind.NOT_READY,
                "Muse画面との接続が切れています。Muse画面で再読み込みしてください",
                "bridge object missing",
            )
            else -> throw MuseBridgeException(
                MuseBridgeException.Kind.NOT_SENT,
                "送信できませんでした。Muse画面を確認してください",
                "unexpected script result: $result",
            )
        }

        return try {
            withTimeout(REPLY_TIMEOUT_MS) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            throw MuseBridgeException(
                MuseBridgeException.Kind.TIMEOUT,
                "あんこの返事が時間内に終わりませんでした",
            )
        }
    }

    /**
     * 会話できる状態かを確認する。専用チャット以外を表示していたら開き直す。
     * 問題があれば [MuseBridgeException] を投げる。
     */
    private suspend fun ensureChatReady() {
        val view = webView ?: throw notReady()
        if (!bridgeSupported) {
            throw MuseBridgeException(
                MuseBridgeException.Kind.UNSUPPORTED,
                "端末のWebViewが古いため接続できません。Android System WebViewを更新してください",
            )
        }

        // 専用チャットが設定されているのに別のページにいる場合は開き直す。
        val chatUrl = settings.chatUrl
        if (chatUrl != BridgeSettings.DEFAULT_CHAT_URL && isMuseHost(Uri.parse(view.url.orEmpty()).host) &&
            !sameChatPage(view.url.orEmpty(), chatUrl)
        ) {
            view.loadUrl(chatUrl)
        }

        // 入力欄が現れるまで少し待つ（読み込み直後や画面遷移直後のため）。
        var probe = probe()
        var waited = 0L
        while (waited < PAGE_READY_TIMEOUT_MS && (probe == null || probe.optInt("inputLevel", -1) < 0)) {
            val host = Uri.parse(webView?.url.orEmpty()).host
            // ログイン画面に飛ばされていたら、待っても入力欄は出ないので打ち切る。
            if (host != null && !isMuseHost(host)) break
            delay(500)
            waited += 500
            probe = probe()
        }

        val host = Uri.parse(webView?.url.orEmpty()).host
        if (!isMuseHost(host)) {
            throw MuseBridgeException(
                MuseBridgeException.Kind.LOGIN_REQUIRED,
                "ログインが必要です。Muse画面でログインしてください",
                "host=$host",
            )
        }
        if (probe == null || probe.optInt("inputLevel", -1) < 0) throw noInput()
        if (!probe.optBoolean("hasBridge", false)) {
            throw MuseBridgeException(
                MuseBridgeException.Kind.NOT_READY,
                "Muse画面との接続が切れています。Muse画面で再読み込みしてください",
                "bridge object missing",
            )
        }
        // 予兆の検知: 第1候補以外でしか入力欄が見つからないなら、画面が変わった可能性がある。
        if (settings.inputSelector.isNotEmpty() && probe.optInt("inputLevel", 0) > 0) {
            setNotice("設定した入力欄のセレクタが見つからず、予備の方法で動いています。画面が変わった可能性があります")
        }
    }

    private suspend fun probe(): JSONObject? {
        val config = JSONObject().put("inputSelectors", inputSelectorChain())
        val raw = evaluate("${MuseBridgeScripts.PROBE}($config)") ?: return null
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            null
        }
    }

    /** 専用チャットと同じページか（末尾の / やクエリの違いは無視する）。 */
    private fun sameChatPage(current: String, chat: String): Boolean {
        fun key(url: String): String {
            val u = Uri.parse(url)
            return (u.host.orEmpty().removePrefix("www.") + u.path.orEmpty().trimEnd('/')).lowercase()
        }
        return key(current) == key(chat)
    }

    private fun inputSelectorChain(): JSONArray {
        val chain = JSONArray()
        settings.inputSelector.takeIf { it.isNotEmpty() }?.let { chain.put(it) }
        MuseBridgeScripts.DEFAULT_INPUT_SELECTORS.forEach { chain.put(it) }
        return chain
    }

    // ---- ページからの通知 ---------------------------------------------------

    private fun onBridgeMessage(message: WebMessageCompat, sourceOrigin: Uri, isMainFrame: Boolean) {
        // 送信元の制限はWebView側でも掛かっているが、念のためこちらでも確認する。
        if (!isMainFrame || !isMuseHost(sourceOrigin.host)) return
        val nonce = pendingNonce ?: return // 送信中でなければ捨てる
        val deferred = pendingReply ?: return
        val data = message.data ?: return
        if (data.length > MAX_REPLY_CHARS * 2 + 1_000) return

        val json = try {
            JSONObject(data)
        } catch (e: Exception) {
            return
        }
        if (json.optString("nonce") != nonce) return // 合言葉が違う通知は捨てる

        val bridgeType = json.optString("type")
        DiagnosticLog.add(
            "WEB",
            "bridge message type=$bridgeType" +
                if (bridgeType == "done") " len=${json.optString("text").trim().length}" else "",
        )
        when (bridgeType) {
            "sent" -> setNotice("")
            "started" -> Unit
            "need_enter" -> pressEnter()
            "done" -> {
                val text = json.optString("text").trim()
                // 予兆の検知: 予備の方法でしか動かなかった場合は知らせる。
                val degraded = json.optInt("sendLevel", 0) >= 2 || json.optBoolean("usedEnter", false)
                if (degraded) {
                    setNotice("送信ボタンを予備の方法で押しました。画面が変わった可能性があります")
                } else if (!json.optBoolean("stopSeen", true) && settings.stopSelector.isEmpty()) {
                    setNotice("停止ボタンを検出できていません（返事の完了判定は文字の沈静化のみ）")
                }
                if (!deferred.isCompleted) deferred.complete(text)
            }
            "error" -> {
                DiagnosticLog.add("WEB", "bridge error code=${json.optString("code")}")
                val error = when (json.optString("code")) {
                    "NOT_SENT" -> MuseBridgeException(
                        MuseBridgeException.Kind.NOT_SENT,
                        "送信できませんでした。画面が変わった可能性があります。Muse画面を確認してください",
                    )
                    else -> MuseBridgeException(
                        MuseBridgeException.Kind.NO_REPLY,
                        "あんこから応答がありません",
                        json.optString("code"),
                    )
                }
                failPending(error)
            }
        }
    }

    /** ページ側の依頼で、入力欄に本物のEnterキーを送る（送信ボタンが見つからない場合の予備）。 */
    private fun pressEnter() {
        val view = webView ?: return
        view.requestFocus()
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    private fun failPending(error: MuseBridgeException) {
        pendingReply?.let { if (!it.isCompleted) it.completeExceptionally(error) }
    }

    // ---- WebViewの監視 ------------------------------------------------------

    private fun createWebViewClient() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // 埋め込み枠の中の移動には関与しない。
            if (!request.isForMainFrame) return false
            val url = request.url
            val scheme = url.scheme?.lowercase()
            if (scheme == "about") return false
            if (scheme == "mailto") {
                openExternally(view, url)
                return true
            }
            // http/https以外（file: や javascript:、他アプリ起動用など）は開かせない。
            if (scheme != "https" && scheme != "http") return true
            if (isInternalHost(url.host)) return false
            // Museと関係ないリンクは端末のブラウザに任せる。
            openExternally(view, url)
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            _status.value = _status.value.copy(url = url.orEmpty(), isLoading = true)
            // ページが切り替わったら、進行中の送信は成立しない。
            failPending(
                MuseBridgeException(
                    MuseBridgeException.Kind.NOT_READY,
                    "Muse画面が読み込み直されたため、送信を中断しました",
                    "page started: $url",
                ),
            )
        }

        override fun onPageFinished(view: WebView, url: String?) {
            _status.value = _status.value.copy(url = url.orEmpty(), isLoading = false)
            CookieManager.getInstance().flush()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            // 画面遷移をページ内で行う作りのため、読み込み完了が来なくてもURL表示を更新する。
            _status.value = _status.value.copy(url = url.orEmpty())
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.e(TAG, "WebView renderer gone (crashed=${detail.didCrash()})")
            failPending(
                MuseBridgeException(
                    MuseBridgeException.Kind.NOT_READY,
                    "Muse画面が異常終了しました。作り直しています",
                ),
            )
            // 画面側にWebViewを作り直してもらう。trueを返さないとアプリごと落ちる。
            _webViewGeneration.value += 1
            return true
        }
    }

    private fun openExternally(view: WebView, url: Uri) {
        try {
            view.context.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no app can open $url")
        }
    }

    // ---- ヘルパー -----------------------------------------------------------

    /**
     * スクリプトを実行し、戻り値（文字列）を返す。
     * 文字列以外が返った場合やWebViewが無い場合は null。
     */
    private suspend fun evaluate(script: String): String? {
        val view = webView ?: return null
        return suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(script) { raw ->
                // 戻り値はJSON形式（文字列なら引用符つき）で届くので、元の値に戻す。
                val value = try {
                    JSONTokener(raw ?: "null").nextValue() as? String
                } catch (e: Exception) {
                    null
                }
                if (continuation.isActive) continuation.resume(value)
            }
        }
    }

    private fun setNotice(text: String) {
        _status.value = _status.value.copy(notice = text)
    }

    private fun notReady() = MuseBridgeException(
        MuseBridgeException.Kind.NOT_READY,
        "Muse画面がまだ用意できていません",
    )

    private fun noInput() = MuseBridgeException(
        MuseBridgeException.Kind.NO_INPUT,
        "入力欄が見つかりません。ログインが切れたか、画面が変わった可能性があります。Muse画面を確認してください",
    )
}
