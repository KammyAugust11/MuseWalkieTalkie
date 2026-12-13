package org.eu.ankodayo.musewalkietalkie.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.eu.ankodayo.musewalkietalkie.DiagnosticLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 端末内で動く音声認識エンジン（sherpa-onnx）。
 *
 * Android標準の認識（[SpeechRecognizerWrapper]）との違い:
 *  - 録音をアプリ自身が行う。無音で区切られても録音は止まらないので、
 *    区間の合間に「聞いていない時間」が無い（録音し直しによる取りこぼしが無い）
 *  - 通信が要らない（圏外や電波の弱い場所でも同じように動く）
 *  - 使うマイクを選べる（車のマイク／本体のマイク）
 *  - 代わりに、短い語を単独で言うと取り違えやすい。「オーバー」を聞き落とした
 *    ときの保険として、無音が続いたら送信する設定を持つ
 *
 * 認識の中身は [SherpaPipeline]、モデルファイルの管理は [SherpaModelFiles]。
 * このクラスは録音とスレッドの受け渡しだけを受け持つ。
 *
 * スレッド構成（ターンごとに作る）:
 *  - 録音スレッド: マイクから読み続けて、待ち行列へ積む（認識中も取りこぼさない）
 *  - 認識スレッド: 待ち行列から取り出して [SherpaPipeline] へ渡す
 * 公開メソッドはメインスレッドから呼ぶこと。コールバックもメインスレッドで呼ばれる。
 */
class SherpaOnnxSpeechEngine(
    context: Context,
    private val settings: VoiceSettings,
    private val modelFiles: SherpaModelFiles,
) : SpeechEngine {
    companion object {
        private const val TAG = "SherpaOnnxSpeechEngine"
        private const val SAMPLE_RATE = SherpaPipeline.SAMPLE_RATE

        /** 1回に読む量（100ミリ秒ぶん）。 */
        private const val CHUNK_SAMPLES = SAMPLE_RATE / 10

        /**
         * 合図音を鳴らす場合に、録音の先頭で読み捨てる長さ。
         * 合図音そのものを声として拾わないためのもの（合図音は約120ミリ秒）。
         */
        private const val SKIP_AFTER_CUE_MS = 350L

        /** 手動送信のとき、話している最中の内容の認識を待つ上限。 */
        private const val FLUSH_WAIT_MS = 2_500L

        /** 認識スレッドへの終了の合図。 */
        private val STOP_MARKER = Any()

        /**
         * 認識ライブラリ（ネイティブ）を読み込めるかどうか。
         * このアプリは arm64 向けのライブラリだけを同梱している。
         */
        private val nativeLibraryAvailable: Boolean by lazy {
            try {
                System.loadLibrary("sherpa-onnx-jni")
                true
            } catch (e: Throwable) {
                Log.w(TAG, "native library is not available", e)
                false
            }
        }
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** モデルの読み込み・認識・解放が重ならないようにするための鍵。 */
    private val pipelineLock = Any()
    private val pipeline = SherpaPipeline(
        files = modelFiles,
        keywordMatcher = EndKeywordMatcher(),
        log = { DiagnosticLog.add("ASR", it) },
    )

    /**
     * いまのターンの録音・認識。ターン外は null。
     * 書き換えるのはメインスレッドだけ。認識スレッドは「自分がまだ現役か」の確認に読む。
     */
    @Volatile
    private var session: Session? = null

    /** 直近のターンで、ここまでに認識できたテキスト（どのスレッドからも読める）。 */
    @Volatile
    private var latestText = ""

    @Volatile
    private var firstReadyLatencyMs = -1L

    @Volatile
    private var finalizeReason = "over"

    override val engineName: String = "sherpa-onnx"

    override val isAvailable: Boolean
        get() = nativeLibraryAvailable && modelFiles.isInstalled()

    override val lastFinalizeReason: String
        get() = finalizeReason

    /** 手動送信のときに、認識スレッドへ「残りを確定して返して」と頼むための伝票。 */
    private class FlushRequest {
        val done = CountDownLatch(1)

        @Volatile
        var text: String = ""
    }

    /** 1ターンぶんの録音・認識の状態。 */
    private inner class Session(val listener: SpeechEngine.Listener) {
        val queue = LinkedBlockingQueue<Any>()

        @Volatile
        var active = true

        @Volatile
        var record: AudioRecord? = null
        val startedAtMs = SystemClock.elapsedRealtime()
    }

    /** モデルを先に読み込み始める（会話開始の案内を読み上げている間に済ませる）。 */
    override fun prepare() {
        if (!isAvailable) return
        Thread({
            try {
                synchronized(pipelineLock) { pipeline.load() }
            } catch (e: Throwable) {
                // ここでは知らせない。start() が同じ失敗を検出して通知する。
                DiagnosticLog.add("ASR", "prepare failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }, "mwt-asr-prepare").start()
    }

    override fun start(listener: SpeechEngine.Listener) {
        if (session != null) {
            DiagnosticLog.add("ASR", "start ignored (already listening)")
            return
        }
        DiagnosticLog.add(
            "ASR",
            "start engine=$engineName mic=${settings.onDeviceMic} " +
                "silenceSendMs=${settings.onDeviceSilenceSendMs}",
        )
        latestText = ""
        firstReadyLatencyMs = -1L
        finalizeReason = "over"
        if (!isAvailable) {
            listener.onError("端末内認識を使えません（モデルが未ダウンロードか、この端末に非対応です）")
            return
        }
        val newSession = Session(listener)
        session = newSession
        Thread({ runSession(newSession) }, "mwt-asr-worker").start()
    }

    override fun stop() {
        val current = session ?: return
        session = null
        DiagnosticLog.add("ASR", "stop engine=$engineName")
        endSession(current)
    }

    /**
     * 現在までに認識できているテキストを返す。
     * 話している最中（まだ区間として閉じていない声）があれば、それも認識して含める。
     * そのぶん少し待つことがある（最大 [FLUSH_WAIT_MS]）。
     */
    override fun currentAccumulatedText(): String {
        val current = session ?: return latestText
        // すでに確定して止まりかけているターンには頼まない（返事が来ないため）。
        if (!current.active) return latestText
        val request = FlushRequest()
        current.queue.offer(request)
        return try {
            if (request.done.await(FLUSH_WAIT_MS, TimeUnit.MILLISECONDS)) request.text else latestText
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            latestText
        }
    }

    override fun turnStats(): SpeechEngine.TurnStats =
        SpeechEngine.TurnStats(
            // 録音し直しも、聞いていない時間も、この方式では発生しない。
            restarts = 0,
            firstReadyLatencyMs = firstReadyLatencyMs,
            deafMs = 0L,
            errorCodes = emptyList(),
        )

    /** アプリ終了時に呼ぶ。録音を止め、モデルを解放する。 */
    fun shutdown() {
        stop()
        Thread({
            synchronized(pipelineLock) { pipeline.release() }
        }, "mwt-asr-release").start()
    }

    // ---- 認識スレッド ------------------------------------------------------

    private fun runSession(current: Session) {
        var reader: Thread? = null
        try {
            synchronized(pipelineLock) {
                if (!current.active) return
                pipeline.load()
                pipeline.beginTurn(settings.onDeviceSilenceSendMs)
            }
            val record = createRecord()
            current.record = record
            if (!current.active) return
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("録音を開始できません（他のアプリがマイクを使用中の可能性）")
            }
            firstReadyLatencyMs = SystemClock.elapsedRealtime() - current.startedAtMs
            DiagnosticLog.add(
                "ASR",
                "recording started startToReadyMs=$firstReadyLatencyMs ${describeRoute(record)}",
            )
            postToListener(current) { it.onReadyForSpeech(true) }

            reader = Thread({ readLoop(current, record) }, "mwt-asr-reader")
            reader.start()

            // 合図音を鳴らす設定なら、その音を声として拾わないよう先頭を読み捨てる。
            var samplesToSkip =
                if (settings.playReadyTone) SKIP_AFTER_CUE_MS * SAMPLE_RATE / 1000 else 0L
            while (current.active) {
                val item = current.queue.take()
                if (item === STOP_MARKER) break
                if (item is FlushRequest) {
                    item.text = synchronized(pipelineLock) {
                        if (current.active) pipeline.flush() else latestText
                    }
                    latestText = item.text
                    item.done.countDown()
                    continue
                }
                val samples = item as FloatArray
                if (samplesToSkip > 0L) {
                    samplesToSkip -= samples.size
                    continue
                }
                val events = synchronized(pipelineLock) {
                    if (current.active) pipeline.accept(samples) else emptyList()
                }
                for (event in events) {
                    dispatch(current, event)
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "recognition session failed", e)
            DiagnosticLog.add("ASR", "session failed: ${e.javaClass.simpleName}: ${e.message}")
            if (current.active) {
                current.active = false
                val message = "端末内認識でエラーが発生しました:${e.message}"
                mainHandler.post {
                    if (session === current) session = null
                    current.listener.onError(message)
                }
            }
        } finally {
            current.active = false
            // 手動送信の返事を待っている呼び出しがあれば、待たせたままにしない。
            drainFlushRequests(current)
            // 録音を止める → 録音スレッドの終了を待つ → 解放、の順にする
            // （読み込み中の録音スレッドがいるまま解放しないため）。
            stopRecord(current)
            try {
                reader?.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            releaseRecord(current)
            logTurn()
        }
    }

    private fun dispatch(current: Session, event: SherpaPipeline.Event) {
        // 止められたあとのターンの結果で、次のターンの状態を上書きしない。
        if (session !== current || !current.active) return
        when (event) {
            is SherpaPipeline.Event.Speaking ->
                postToListener(current) { it.onPartialText(event.textSoFar + "…") }

            is SherpaPipeline.Event.Partial -> {
                latestText = event.textSoFar
                postToListener(current) { it.onPartialText(event.textSoFar) }
            }

            is SherpaPipeline.Event.Finalized -> {
                latestText = event.text
                finalizeReason = event.reason
                DiagnosticLog.add(
                    "ASR",
                    "finalized reason=${event.reason} len=${event.text.length} " +
                        "tail=「${DiagnosticLog.tail(event.text)}」",
                )
                // 先に録音を止めてから確定を知らせる（次の読み上げを拾わないため）。
                current.active = false
                mainHandler.post {
                    if (session === current) {
                        session = null
                        current.listener.onUtteranceFinalized(event.text)
                    }
                }
            }
        }
    }

    /** いまのターンがまだ有効な場合だけ、メインスレッドでリスナーを呼ぶ。 */
    private fun postToListener(current: Session, block: (SpeechEngine.Listener) -> Unit) {
        mainHandler.post {
            if (session === current && current.active) block(current.listener)
        }
    }

    private fun logTurn() {
        val (segments, speechMs, decodeMs) = synchronized(pipelineLock) {
            Triple(pipeline.segmentCount, pipeline.speechMsTotal, pipeline.decodeMsTotal)
        }
        // decodeMs / speechMs が1より十分小さければ、認識が実時間に追いついている。
        DiagnosticLog.add(
            "ASR",
            "on-device turn segments=$segments speechMs=$speechMs decodeMs=$decodeMs",
        )
    }

    // ---- 録音スレッド ------------------------------------------------------

    private fun readLoop(current: Session, record: AudioRecord) {
        val buffer = ShortArray(CHUNK_SAMPLES)
        try {
            while (current.active) {
                val read = record.read(buffer, 0, buffer.size)
                if (read < 0) {
                    if (current.active) {
                        DiagnosticLog.add("ASR", "record read failed code=$read")
                        current.queue.offer(STOP_MARKER)
                    }
                    return
                }
                if (read == 0) continue
                val samples = FloatArray(read) { buffer[it] / 32768f }
                current.queue.offer(samples)
            }
        } catch (e: Throwable) {
            if (current.active) {
                DiagnosticLog.add("ASR", "record loop stopped: ${e.javaClass.simpleName}: ${e.message}")
                current.queue.offer(STOP_MARKER)
            }
        }
    }

    // ---- 録音の準備・後始末 ------------------------------------------------

    // マイク権限は、録音に入る前に呼び出し側（VoiceConversationController）が確認している。
    @SuppressLint("MissingPermission")
    private fun createRecord(): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) throw IllegalStateException("録音の設定に失敗しました（$minBuffer）")
        val record = AudioRecord.Builder()
            // 音声認識向けの入力（余計な音量調整などが掛からない）。
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            // 16bitモノラルなので 1サンプル=2バイト。最低でも約2秒ぶん確保する。
            .setBufferSizeInBytes(maxOf(minBuffer, SAMPLE_RATE * 2 * 2))
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("録音を初期化できません")
        }
        if (settings.onDeviceMic == VoiceSettings.MIC_BUILT_IN) {
            val builtIn = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val accepted = builtIn != null && record.setPreferredDevice(builtIn)
            DiagnosticLog.add("ASR", "built-in mic requested accepted=$accepted")
        }
        return record
    }

    /** 実際に使われているマイクを記録する（車のマイクか本体のマイクかの確認用）。 */
    private fun describeRoute(record: AudioRecord): String {
        val device = try {
            record.routedDevice
        } catch (e: Exception) {
            null
        }
        return "micDevice=${device?.productName} micType=${device?.type}"
    }

    private fun endSession(current: Session) {
        current.active = false
        // 読み込み待ちの録音スレッドと、取り出し待ちの認識スレッドを起こす。
        stopRecord(current)
        current.queue.offer(STOP_MARKER)
    }

    private fun stopRecord(current: Session) {
        try {
            current.record?.stop()
        } catch (e: Exception) {
            // 初期化前・すでに停止済みの場合など。
        }
    }

    private fun releaseRecord(current: Session) {
        val record = current.record ?: return
        current.record = null
        try {
            record.release()
        } catch (e: Exception) {
            Log.w(TAG, "record release failed", e)
        }
    }

    private fun drainFlushRequests(current: Session) {
        while (true) {
            val item = current.queue.poll() ?: break
            if (item is FlushRequest) {
                item.text = latestText
                item.done.countDown()
            }
        }
    }
}
