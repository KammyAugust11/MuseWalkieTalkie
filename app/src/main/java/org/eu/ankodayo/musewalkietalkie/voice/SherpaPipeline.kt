package org.eu.ankodayo.musewalkietalkie.voice

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 端末内認識の中身（音声区間の切り出し → 認識 → 終話判定）。
 *
 * 録音した音声（16kHz・モノラル・-1.0〜1.0の実数）を [accept] へ順に渡すと、
 * 声のある区間ごとに認識して、起きた出来事を [Event] として返す。
 *
 * 標準の音声認識と違う点:
 *  - 録音はアプリ自身が続けるので、区間の合間に「聞いていない時間」が無い
 *  - 無音で区切られても会話のターンは終わらない（区間をつないで1つの発話にする）
 *
 * ターンの終わりは次のどちらかで決まる:
 *  - 認識したテキストの末尾が「オーバー」（reason=over）
 *  - 話し終えてから指定時間の無音（reason=silence。0なら使わない）
 *
 * 録音やAndroidの機能には依存しない（音声の配列を受け取るだけ）ので、
 * PC上でも同じコードで動作確認できる。1つのスレッドから使うこと。
 */
internal class SherpaPipeline(
    private val files: SherpaModelFiles,
    private val keywordMatcher: EndKeywordMatcher,
    private val log: (String) -> Unit,
    private val numThreads: Int = 2,
) {
    companion object {
        const val SAMPLE_RATE = 16_000

        /** 声が途切れてから区間を閉じるまでの無音の長さ（秒）。 */
        private const val VAD_MIN_SILENCE_SEC = 0.5f

        /** これより短い音は声とみなさない（秒）。 */
        private const val VAD_MIN_SPEECH_SEC = 0.25f

        /** 1区間の最大長（秒）。モデルが扱えるのは約30秒までなので余裕を持たせる。 */
        private const val VAD_MAX_SPEECH_SEC = 20f

        /**
         * 優先語（「オーバー」「あんこ」）の強さ。
         * 手元の試験では、これが無いと文末の「オーバー」が落ちやすかった。
         * 強くしすぎると「オーバーオーバー」と重複したり、似た語を誤って
         * 「オーバー」にしたりするため、控えめにしている。
         */
        private const val HOTWORDS_SCORE = 2.0f

        /** 「単独で短く言った語」とみなす区間の長さの上限（秒）。 */
        private const val ISOLATED_SEGMENT_MAX_SEC = 1.5f

        /**
         * 認識へ渡すときに、声の区間の前へ足す余白（秒）。
         *
         * 手元の試験では、区間検出が切り出した音をそのまま認識させると、
         * 文頭の数文字（「東京から」「エンジンが」など）が欠けた。このモデルは
         * 声の前に0.8秒ほどの「助走」があると文頭まで取れる。余白には、できるだけ
         * 実際に録音した音を使う（区間検出の開始が遅れた場合の取りこぼしも救える）。
         * 足りないぶんは無音で埋める。
         */
        private const val LEAD_IN_SEC = 0.8f

        /** 同じく、区間の後ろへ足す余白（秒）。文末の語（「オーバー」）が落ちにくくなる。 */
        private const val TAIL_SEC = 0.3f

        /**
         * 1ターンぶんの録音を保持する長さの上限（秒）。
         * 会話側の録音時間の上限（60秒）より少し長くしておく。
         */
        private const val TURN_BUFFER_SEC = 70
    }

    /** [accept] が返す出来事。 */
    sealed class Event {
        /** 声を検出した（まだ認識前）。画面に「聞き取り中」を出すためのもの。 */
        data class Speaking(val textSoFar: String) : Event()

        /** 区間を1つ認識し、発話の途中経過が更新された。 */
        data class Partial(val textSoFar: String) : Event()

        /** 発話が確定した。reason は over（終話語）か silence（無音）。 */
        data class Finalized(val text: String, val reason: String) : Event()
    }

    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null
    private var vadConfig: VadModelConfig? = null

    /**
     * このターンで受け取った録音。区間の前後に余白を足して認識させるために保持する。
     * 区間検出が返す開始位置は「このターンで渡したサンプルの通し番号」なので、
     * ここから同じ位置を取り出せる（区間検出器をターンごとに作り直して、番号を0から始める）。
     * 約4.5MBあるので、端末内認識を実際に使うときに初めて確保する。
     */
    private val turnAudio: FloatArray by lazy { FloatArray(TURN_BUFFER_SEC * SAMPLE_RATE) }
    private var turnSamples = 0

    /** 直前の区間として認識に使った範囲の終わり（同じ音を二重に認識させないため）。 */
    private var previousSegmentEnd = 0

    /** このターンで認識済みのテキスト。 */
    private val accumulated = StringBuilder()

    /** 最後に声があってから受け取ったサンプル数（無音の長さの計測用）。 */
    private var samplesSinceSpeech = 0L
    private var speechActive = false
    private var silenceSendSamples = 0L
    private var finalized = false

    // ---- 計測（ターンごと）--------------------------------------------------
    var segmentCount = 0
        private set
    var decodeMsTotal = 0L
        private set
    var speechMsTotal = 0L
        private set

    val isLoaded: Boolean
        get() = recognizer != null && vad != null

    /** このターンで認識済みのテキスト（末尾の終話語は含まない）。 */
    val accumulatedText: String
        get() = accumulated.toString().trim()

    /**
     * モデルを読み込む（数秒かかる）。読み込み済みなら何もしない。
     * @throws Exception モデルファイルが無い・壊れているなど
     */
    fun load() {
        if (isLoaded) return
        val startedAt = System.nanoTime()
        val modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig(
                encoder = files.file(SherpaModelFiles.ENCODER).absolutePath,
                decoder = files.file(SherpaModelFiles.DECODER).absolutePath,
                joiner = files.file(SherpaModelFiles.JOINER).absolutePath,
            ),
            tokens = files.file(SherpaModelFiles.TOKENS).absolutePath,
            numThreads = numThreads,
            debug = false,
            provider = "cpu",
            // このモデルは文字単位。優先語を文字へ分解するために必要。
            modelingUnit = "cjkchar",
        )
        val recognizerConfig = OfflineRecognizerConfig(
            modelConfig = modelConfig,
            // 優先語は modified_beam_search でしか効かない。
            decodingMethod = "modified_beam_search",
            maxActivePaths = 4,
            hotwordsFile = files.hotwordsFile().absolutePath,
            hotwordsScore = HOTWORDS_SCORE,
        )
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = files.file(SherpaModelFiles.VAD).absolutePath,
                threshold = 0.5f,
                minSilenceDuration = VAD_MIN_SILENCE_SEC,
                minSpeechDuration = VAD_MIN_SPEECH_SEC,
                windowSize = 512,
                maxSpeechDuration = VAD_MAX_SPEECH_SEC,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        // 片方だけ作れた状態を残さないよう、両方そろってから保持する。
        val newRecognizer = OfflineRecognizer(config = recognizerConfig)
        val newVad = try {
            Vad(config = vadConfig)
        } catch (e: Throwable) {
            newRecognizer.release()
            throw e
        }
        recognizer = newRecognizer
        vad = newVad
        this.vadConfig = vadConfig
        log("model loaded in ${(System.nanoTime() - startedAt) / 1_000_000}ms threads=$numThreads")
    }

    /** モデルを解放する。 */
    fun release() {
        try {
            vad?.release()
        } catch (e: Throwable) {
            log("vad release failed: ${e.message}")
        }
        try {
            recognizer?.release()
        } catch (e: Throwable) {
            log("recognizer release failed: ${e.message}")
        }
        vad = null
        vadConfig = null
        recognizer = null
    }

    /**
     * 新しいターンを始める。
     * @param silenceSendMs 話し終えてからこの時間の無音で発話を確定する。0なら無音では確定しない
     */
    fun beginTurn(silenceSendMs: Long) {
        accumulated.setLength(0)
        samplesSinceSpeech = 0L
        speechActive = false
        finalized = false
        segmentCount = 0
        decodeMsTotal = 0L
        speechMsTotal = 0L
        // 区間検出そのものが無音を待つ時間（VAD_MIN_SILENCE_SEC）を差し引いて、
        // 設定値が「話し終えてからの合計の無音」になるようにする。
        val vadWaitMs = (VAD_MIN_SILENCE_SEC * 1000).toLong()
        silenceSendSamples = if (silenceSendMs <= 0L) {
            0L
        } else {
            (silenceSendMs - vadWaitMs).coerceAtLeast(200L) * SAMPLE_RATE / 1000
        }
        turnSamples = 0
        previousSegmentEnd = 0
        // 区間検出器はターンごとに作り直す（軽い）。こうすると、返ってくる開始位置が
        // 必ず「このターンの先頭から数えた番号」になる。
        val config = vadConfig ?: return
        try {
            vad?.release()
        } catch (e: Throwable) {
            log("vad release failed: ${e.message}")
        }
        vad = null
        vad = Vad(config = config)
    }

    /**
     * 録音した音声を渡す。起きた出来事を順に返す（何も無ければ空）。
     * 確定（[Event.Finalized]）を返したあとは、[beginTurn] まで何も返さない。
     */
    fun accept(samples: FloatArray): List<Event> {
        val detector = vad ?: return emptyList()
        if (finalized || samples.isEmpty()) return emptyList()
        val events = mutableListOf<Event>()

        // 余白の取り出し用に、このターンの録音を控えておく（上限を超えたぶんは控えない）。
        val room = turnAudio.size - turnSamples
        if (room > 0) {
            val count = minOf(room, samples.size)
            System.arraycopy(samples, 0, turnAudio, turnSamples, count)
            turnSamples += count
        }

        detector.acceptWaveform(samples)
        val speaking = detector.isSpeechDetected()
        if (speaking) {
            if (!speechActive) {
                events.add(Event.Speaking(accumulatedText))
            }
            samplesSinceSpeech = 0L
        } else {
            samplesSinceSpeech += samples.size
        }
        speechActive = speaking

        drainSegments(detector, events)
        if (finalized) return events

        if (silenceSendSamples > 0L && !speaking && accumulated.isNotBlank() &&
            samplesSinceSpeech >= silenceSendSamples
        ) {
            finalized = true
            log("finalized by silence ${samplesSinceSpeech * 1000 / SAMPLE_RATE}ms")
            events.add(Event.Finalized(accumulatedText, "silence"))
        }
        return events
    }

    /**
     * まだ区間として閉じていない声を強制的に閉じて認識し、ここまでのテキストを返す
     * （手動送信・60秒タイムアウト用。話している最中の内容を落とさないため）。
     */
    fun flush(): String {
        val detector = vad ?: return accumulatedText
        if (finalized) return accumulatedText
        detector.flush()
        drainSegments(detector, mutableListOf())
        return accumulatedText
    }

    private fun drainSegments(detector: Vad, events: MutableList<Event>) {
        while (!finalized && !detector.empty()) {
            val segment = detector.front()
            detector.pop()
            handleSegment(segment.start, segment.samples, events)
        }
    }

    /**
     * 区間の前後に余白を足した音を作る。
     * 余白は控えてある実際の録音から取り、直前の区間と重ならない範囲に限る。
     * 前側が足りないぶんは無音で埋める。控えが無い（上限超過など）場合は、区間そのままを返す。
     */
    private fun withMargins(start: Long, samples: FloatArray): FloatArray {
        val leadIn = (LEAD_IN_SEC * SAMPLE_RATE).toInt()
        val tail = (TAIL_SEC * SAMPLE_RATE).toInt()
        val segmentStart = start.toInt()
        val segmentEnd = segmentStart + samples.size
        if (start < 0 || start > Int.MAX_VALUE || segmentEnd > turnSamples) {
            // 位置を特定できない。無音の助走だけ足す。
            return FloatArray(leadIn + samples.size).also {
                System.arraycopy(samples, 0, it, leadIn, samples.size)
            }
        }
        val from = maxOf(previousSegmentEnd, segmentStart - leadIn, 0)
        val to = minOf(turnSamples, segmentEnd + tail)
        val silentLead = leadIn - (segmentStart - from)
        val result = FloatArray(silentLead + (to - from))
        System.arraycopy(turnAudio, from, result, silentLead, to - from)
        previousSegmentEnd = to
        return result
    }

    private fun handleSegment(start: Long, samples: FloatArray, events: MutableList<Event>) {
        val engine = recognizer ?: return
        val seconds = samples.size.toFloat() / SAMPLE_RATE
        val startedAt = System.nanoTime()
        val text = decode(engine, withMargins(start, samples)).trim()
        val decodeMs = (System.nanoTime() - startedAt) / 1_000_000
        segmentCount += 1
        decodeMsTotal += decodeMs
        speechMsTotal += (seconds * 1000).toLong()
        // 音量の目安も残す（マイクの音が小さすぎないかの切り分け用）。
        log(
            "segment #$segmentCount audioMs=${(seconds * 1000).toInt()} decodeMs=$decodeMs " +
                "peakDb=${peakDb(samples)} rmsDb=${rmsDb(samples)} chars=${text.length}",
        )
        if (text.isEmpty()) return

        val before = keywordMatcher.splitAtEndKeyword(text)
        if (before != null) {
            finalizeWith(before, events)
            return
        }
        // 間を置いて単独で言った「オーバー」は、短すぎて似た語に化けやすい。
        // すでに本文があり、短い区間がまるごと似た語だった場合に限って終話とみなす。
        if (seconds <= ISOLATED_SEGMENT_MAX_SEC && accumulated.isNotBlank() &&
            keywordMatcher.isIsolatedLookalike(text)
        ) {
            log("isolated lookalike adopted as end keyword")
            finalizeWith("", events)
            return
        }
        accumulated.append(text)
        events.add(Event.Partial(accumulatedText))
    }

    private fun finalizeWith(beforeKeyword: String, events: MutableList<Event>) {
        accumulated.append(beforeKeyword)
        finalized = true
        events.add(Event.Finalized(accumulatedText, "over"))
    }

    private fun decode(engine: OfflineRecognizer, samples: FloatArray): String {
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            engine.decode(stream)
            return engine.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    private fun peakDb(samples: FloatArray): Int {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        return toDb(peak.toDouble())
    }

    private fun rmsDb(samples: FloatArray): Int {
        if (samples.isEmpty()) return -99
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        return toDb(sqrt(sum / samples.size))
    }

    private fun toDb(value: Double): Int =
        if (value <= 1e-5) -99 else (20 * log10(value)).toInt()
}
