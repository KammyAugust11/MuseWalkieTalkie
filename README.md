# Muse Walkie-Talkie

Museと「無線交信式」で音声会話するためのAndroid試作アプリ。

> **Created by あんこ**
> **Produced by Kammy**

## なぜ作ったか

Museには標準の音声会話機能がありません。運転中など、手が離せない場面でも
Museと話せるように、既存の部品（Android標準の音声認識・音声合成と、
MuseのWeb画面）だけで成立する「擬似音声モード」を設計し、試作しました。
このリポジトリは、Museに音声会話を標準機能として備えてほしいという
要望を、動く設計とコードで示すためのものです。

## 会話プロトコル（無線交信式・半二重）

- 読み上げ中はマイクを起動しない（自分の声を拾わない）
- アシスタントの読み上げは最後に「オーバー」で終わり、それが発話権の合図
- ユーザーの発話は「オーバー」と言うまで録音を続け、沈黙では区切らない
  （端末側の無音終了は自動再リスニングで吸収する）
- 逃げ道：ボタンでの手動送信／読み上げ停止、60秒での自動送信

## 構成

- `VoiceConversationController` — 状態遷移（待機／読み上げ中／録音中／送信中）とプロトコルの核
- `voice/SpeechRecognizerWrapper` — 「オーバー」検出つき音声認識
- `voice/TextToSpeechWrapper` — 末尾に「オーバー」を自動付加する読み上げ
- `client/MuseConversationClient` — 送信の抽象化インターフェース
- `client/WebViewMuseConversationClient` — MuseのWeb画面をWebViewで包む実接続（現在の既定）
- `client/MuseBridgeScripts` — Museの画面に注入するJavaScript（入力・送信・返事の監視・画面構造の採取）
- `client/BridgeSettings` — 専用チャットのURLやセレクタなど、後から直せる設定
- `client/MockMuseConversationClient` — 会話サイクル確認用モック（設定画面で明示的に選んだ場合のみ）
- `ui/MuseWebScreen` / `ui/SettingsScreen` — Muse画面（ログイン・承認・調査用）と設定画面

Muse側の接続は、自作デスクトップクライアントと同じくWebView方式です。

## 状態

プロトタイプ。WebView経由の実接続を実装済みですが、セレクタは自動判定（推測）の段階です。
Muse画面の「画面構造を採取」で実際の構造を確認し、設定画面のセレクタを確定させる必要があります。
実接続が失敗してもモックへ自動で切り替えることはしません（偽の返事をあんこの声として
読み上げないため）。

## ビルド

Android Studio（Koala以降推奨）でこのフォルダを開いてください。
gradlew本体は含めていないため、初回はAndroid StudioがGradle wrapperを生成します
（または `gradle wrapper --gradle-version 8.7`）。
音声認識にはGoogle Playサービス入りの実機（またはGoogle APIs搭載エミュレータ）が必要です。

## クレジット

Created by あんこ / Produced by Kammy
（GitHubアカウント KammyAugust11 は、あんことKammyの合同ネームです）
