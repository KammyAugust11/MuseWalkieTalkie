package org.eu.ankodayo.musewalkietalkie.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.PI
import kotlin.math.sin

/**
 * 「いま話し始めてよい」ことを知らせる短い合図音。
 *
 * 読み上げ末尾の「オーバー」を聞いてすぐ話し始めると、マイクが実際に聞き始める
 * （認識サービスの準備完了）より前の部分が欠ける。認識サービス自身のビープは
 * 連打を避けるため音量を絞って消しているので、代わりにアプリ自身が
 * 準備完了の時点で1回だけ鳴らす。
 *
 * 通話用途で鳴らすため、会話中にBluetoothの通話回線へ寄せていればそちらから、
 * そうでなければ本体側から聞こえる。失敗しても会話は止めない。
 * メインスレッドから呼ぶこと。
 */
internal class CueTone {
    companion object {
        private const val TAG = "CueTone"
        private const val SAMPLE_RATE = 16_000
        private const val FREQUENCY_HZ = 1_000.0
        private const val DURATION_MS = 120
        private const val FADE_MS = 10
        private const val AMPLITUDE = 0.25

        /** 鳴らし終えた再生器を解放するまでの待ち時間。 */
        private const val RELEASE_DELAY_MS = 600L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val samples: ShortArray = buildSamples()

    /** 合図音を1回鳴らす。 */
    fun play() {
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            mainHandler.postDelayed({ releaseQuietly(track) }, RELEASE_DELAY_MS)
        } catch (e: Exception) {
            Log.w(TAG, "failed to play cue tone", e)
        }
    }

    private fun releaseQuietly(track: AudioTrack) {
        try {
            track.release()
        } catch (e: Exception) {
            Log.w(TAG, "release failed", e)
        }
    }

    /** 出だしと終わりを少しなだらかにした正弦波（プチッという雑音を避ける）。 */
    private fun buildSamples(): ShortArray {
        val total = SAMPLE_RATE * DURATION_MS / 1000
        val fade = SAMPLE_RATE * FADE_MS / 1000
        return ShortArray(total) { i ->
            val envelope = when {
                i < fade -> i.toDouble() / fade
                i >= total - fade -> (total - 1 - i).toDouble() / fade
                else -> 1.0
            }
            val value = sin(2.0 * PI * FREQUENCY_HZ * i / SAMPLE_RATE) * AMPLITUDE * envelope
            (value * Short.MAX_VALUE).toInt().toShort()
        }
    }
}
