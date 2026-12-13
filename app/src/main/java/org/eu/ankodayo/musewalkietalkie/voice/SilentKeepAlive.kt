package org.eu.ankodayo.musewalkietalkie.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log

/**
 * 通話用途の無音を再生し続けるだけの小さな再生器。
 *
 * 目的は音を出すことではなく、「このアプリ自身が通話用途で再生中である」状態を
 * 会話セッションのあいだ保つこと。Android 11以降は、通信モード
 * （MODE_IN_COMMUNICATION）を要求したアプリ自身が約6秒間なにも再生・録音して
 * いないと、OSが通信モードを取り消し、Bluetoothの通話回線（SCO）も閉じられる。
 * 標準の音声認識の録音も、読み上げの再生も別アプリのプロセスで行われるため、
 * 何もしないとこのアプリは「無音のアプリ」と見なされてしまう。
 *
 * 音量を0にするのではなく、値が0の音声データを通常どおり流す
 * （音量0の再生は「再生中」と見なされない端末がありうるため）。
 * メインスレッドから呼ぶこと（書き込みは内部の専用スレッドで行う）。
 */
internal class SilentKeepAlive {
    companion object {
        private const val TAG = "SilentKeepAlive"
        private const val SAMPLE_RATE = 16_000

        /** 1回の書き込み量（100ミリ秒ぶん）。 */
        private const val CHUNK_SAMPLES = SAMPLE_RATE / 10

        /** 停止時に書き込みスレッドの終了を待つ上限。 */
        private const val JOIN_TIMEOUT_MS = 500L
    }

    @Volatile
    private var running = false
    private var track: AudioTrack? = null
    private var writer: Thread? = null

    /** 再生中かどうか。書き込みスレッドがエラーで止まった場合も false になる。 */
    val isActive: Boolean
        get() = running

    /**
     * 無音の再生を始める。すでに再生中なら何もしない。
     * @return 再生中になっていれば true
     */
    fun start(): Boolean {
        if (running) return true
        // エラーで止まった残骸があれば片付けてから作り直す。
        releaseQuietly()
        return try {
            val minBuffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) {
                Log.w(TAG, "getMinBufferSize failed: $minBuffer")
                return false
            }
            val newTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                // 16bitモノラルなので 1サンプル=2バイト。最低でも約200ミリ秒ぶん確保する。
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK_SAMPLES * 2 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "AudioTrack was not initialized")
                newTrack.release()
                return false
            }
            newTrack.play()
            track = newTrack
            running = true
            val thread = Thread({ writeLoop(newTrack) }, "mwt-keepalive")
            thread.isDaemon = true
            writer = thread
            thread.start()
            true
        } catch (e: Exception) {
            Log.w(TAG, "failed to start keep-alive", e)
            running = false
            releaseQuietly()
            false
        }
    }

    /** 再生を止めて資源を解放する。未開始なら何もしない。 */
    fun stop() {
        running = false
        releaseQuietly()
    }

    private fun writeLoop(target: AudioTrack) {
        val silence = ShortArray(CHUNK_SAMPLES)
        try {
            while (running) {
                // ブロッキング書き込み。バッファが空くまで待つので、自然に実時間で進む。
                val written = target.write(silence, 0, silence.size)
                if (written < 0) {
                    Log.w(TAG, "write failed: $written")
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "keep-alive writer stopped", e)
        } finally {
            // エラーで抜けた場合に、外から「止まっている」と分かるようにする。
            running = false
        }
    }

    private fun releaseQuietly() {
        val oldTrack = track
        val oldWriter = writer
        track = null
        writer = null
        if (oldTrack == null) return
        try {
            // 一時停止すると、待たされている書き込みが戻ってくる。
            oldTrack.pause()
            oldTrack.flush()
        } catch (e: Exception) {
            Log.w(TAG, "pause failed", e)
        }
        try {
            oldWriter?.join(JOIN_TIMEOUT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            oldTrack.release()
        } catch (e: Exception) {
            Log.w(TAG, "release failed", e)
        }
    }
}
