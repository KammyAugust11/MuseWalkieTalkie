package org.eu.ankodayo.musewalkietalkie.voice

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 端末内認識（sherpa-onnx）で使うモデルファイルの一覧と、その入手・検証・削除。
 *
 * モデルは合計で約160MBあるためAPKには同梱せず、利用者が設定画面で
 * ダウンロードを押したときにだけ取得する。取得元のアドレスとファイルの
 * ハッシュ値（SHA-256）はここに固定で持ち、ハッシュが一致したファイルしか使わない
 * （取得元が差し替わっても、別物を読み込まないようにするため）。
 *
 * Androidの機能に依存しない（保存先フォルダを受け取るだけ）ので、
 * PC上でも同じコードで動作確認できる。
 *
 * 使用モデル:
 *  - 日本語の音声認識: ReazonSpeech k2 v2（Zipformer transducer、Apache-2.0）
 *    https://huggingface.co/reazon-research/reazonspeech-k2-v2
 *  - 音声区間検出: Silero VAD（MIT）
 */
class SherpaModelFiles(private val directory: File) {
    companion object {
        /** 取得元を特定の版に固定する（後から中身が変わらないようにする）。 */
        private const val MODEL_BASE_URL =
            "https://huggingface.co/reazon-research/reazonspeech-k2-v2/resolve/" +
                "291488c8151be24d7da4bf7af26e533fad96e407/"
        private const val VAD_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"

        const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
        const val DECODER = "decoder-epoch-99-avg-1.int8.onnx"
        const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"
        const val TOKENS = "tokens.txt"
        const val VAD = "silero_vad.onnx"
        private const val HOTWORDS = "hotwords.txt"

        /** 優先語（ホットワード）。制御語と呼び名だけに絞る。 */
        val HOTWORD_LIST = listOf("オーバー", "あんこ")

        val ITEMS = listOf(
            Item(
                ENCODER, MODEL_BASE_URL + ENCODER, 154_670_139L,
                "2c7bd08a8a99f9ddd0d9e458456577b1f6279214e51426f114f9eced44c54e1d",
            ),
            Item(
                DECODER, MODEL_BASE_URL + DECODER, 2_959_337L,
                "8f0bff94d38797b03b762634ed03211a8e303d06cc4603cdd0cf4199d6eb1485",
            ),
            Item(
                JOINER, MODEL_BASE_URL + JOINER, 2_696_970L,
                "49cc7ea1d3d35a40a27442db5e89996da64bf0e683a903dce76e99e57a12e4de",
            ),
            Item(
                TOKENS, MODEL_BASE_URL + TOKENS, 45_754L,
                "2c3ac659818a48a0c04010e0593bbc4d7c8a24a054340b01131499c05fd52def",
            ),
            Item(
                VAD, VAD_URL, 643_854L,
                "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
            ),
        )

        /** ダウンロードする合計サイズ（バイト）。 */
        val TOTAL_BYTES: Long = ITEMS.sumOf { it.sizeBytes }

        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_BYTES = 64 * 1024
    }

    /** ダウンロード対象の1ファイル。 */
    data class Item(
        val name: String,
        val url: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    fun file(name: String): File = File(directory, name)

    /** 検証済みの印（ハッシュ照合に通ったときだけ作る）。 */
    private fun verifiedMarker(item: Item): File = File(directory, item.name + ".ok")

    /** 1ファイルが導入済みか（サイズ一致、かつ検証済みの印がある）。 */
    private fun isItemInstalled(item: Item): Boolean {
        val target = file(item.name)
        return target.isFile && target.length() == item.sizeBytes && verifiedMarker(item).isFile
    }

    /** すべてのファイルが導入済みかどうか。 */
    fun isInstalled(): Boolean = ITEMS.all { isItemInstalled(it) }

    /**
     * 優先語ファイルの場所を返す（無ければ作る）。
     * 中身はアプリが決める固定の語なので、ダウンロードではなくその場で書き出す。
     */
    fun hotwordsFile(): File {
        val target = File(directory, HOTWORDS)
        val content = HOTWORD_LIST.joinToString(separator = "\n", postfix = "\n")
        if (!target.isFile || target.readText(Charsets.UTF_8) != content) {
            directory.mkdirs()
            target.writeText(content, Charsets.UTF_8)
        }
        return target
    }

    /**
     * 未導入のファイルをダウンロードして検証する。導入済みのファイルは飛ばすので、
     * 途中で失敗した場合はもう一度呼べば続きから取得できる。
     *
     * 時間のかかる処理なので、メインスレッド以外から呼ぶこと。
     *
     * @param onProgress 取得済みバイト数と合計バイト数（導入済みのぶんも含む）
     * @param isCancelled true を返すと中断する
     * @throws IOException 通信の失敗、サイズ・ハッシュの不一致、中断
     */
    @Throws(IOException::class)
    fun download(
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean = { false },
    ) {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("保存先フォルダを作成できません")
        }
        var doneBytes = ITEMS.filter { isItemInstalled(it) }.sumOf { it.sizeBytes }
        onProgress(doneBytes, TOTAL_BYTES)
        for (item in ITEMS) {
            if (isItemInstalled(item)) continue
            val baseBytes = doneBytes
            downloadItem(item, isCancelled) { itemBytes ->
                onProgress(baseBytes + itemBytes, TOTAL_BYTES)
            }
            doneBytes = baseBytes + item.sizeBytes
            onProgress(doneBytes, TOTAL_BYTES)
        }
    }

    /** ダウンロードしたファイルをすべて削除する。 */
    fun delete() {
        directory.listFiles()?.forEach { it.delete() }
    }

    @Throws(IOException::class)
    private fun downloadItem(
        item: Item,
        isCancelled: () -> Boolean,
        onItemProgress: (Long) -> Unit,
    ) {
        val target = file(item.name)
        val partial = File(directory, item.name + ".part")
        verifiedMarker(item).delete()
        target.delete()
        partial.delete()

        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        val connection = URL(item.url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("${item.name} を取得できません（HTTP $code）")
            }
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var lastReported = 0L
                    while (true) {
                        if (isCancelled()) throw IOException("ダウンロードを中断しました")
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        received += read
                        if (received > item.sizeBytes) {
                            throw IOException("${item.name} のサイズが想定より大きいため中止しました")
                        }
                        // 進み具合の通知は1MBごとに間引く。
                        if (received - lastReported >= 1_000_000L) {
                            lastReported = received
                            onItemProgress(received)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            partial.delete()
            throw e
        } finally {
            connection.disconnect()
        }

        if (received != item.sizeBytes) {
            partial.delete()
            throw IOException("${item.name} のサイズが一致しません（$received / ${item.sizeBytes}）")
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(item.sha256, ignoreCase = true)) {
            partial.delete()
            throw IOException("${item.name} の検証に失敗しました（ハッシュ不一致）")
        }
        if (!partial.renameTo(target)) {
            partial.delete()
            throw IOException("${item.name} を保存できません")
        }
        verifiedMarker(item).writeText("sha256=${item.sha256}\n")
    }
}
