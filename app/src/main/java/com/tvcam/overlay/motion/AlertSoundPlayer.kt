package com.tvcam.overlay.motion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * 纯 PCM 合成柔和双音“叮咚”提示音。
 * 不依赖电视系统自带铃声，不抢占追剧 App 的音频焦点。
 */
object AlertSoundPlayer {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "alert-sound-player").apply { isDaemon = true }
    }

    private const val SAMPLE_RATE = 22050

    fun playDingDong() {
        executor.execute {
            var track: AudioTrack? = null
            try {
                val pcm = buildDingDongPcm()
                val byteSize = pcm.size * 2
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(byteSize)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                val durationMs = (pcm.size * 1000L) / SAMPLE_RATE + 120L
                Thread.sleep(durationMs)
            } catch (_: Exception) {
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun buildDingDongPcm(): ShortArray {
        val tone1 = generateTone(freqHz = 880.0, durationMs = 130, amplitude = 0.35)
        val gap = ShortArray((SAMPLE_RATE * 0.04).toInt())
        val tone2 = generateTone(freqHz = 1174.66, durationMs = 220, amplitude = 0.32)

        val result = ShortArray(tone1.size + gap.size + tone2.size)
        System.arraycopy(tone1, 0, result, 0, tone1.size)
        System.arraycopy(gap, 0, result, tone1.size, gap.size)
        System.arraycopy(tone2, 0, result, tone1.size + gap.size, tone2.size)
        return result
    }

    private fun generateTone(freqHz: Double, durationMs: Int, amplitude: Double): ShortArray {
        val count = (SAMPLE_RATE * durationMs) / 1000
        val samples = ShortArray(count)
        val fadeSamples = min(count / 5, (SAMPLE_RATE * 0.025).toInt()).coerceAtLeast(1)
        for (i in 0 until count) {
            val env = when {
                i < fadeSamples -> i.toDouble() / fadeSamples
                i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                else -> 1.0
            }
            val wave = sin(2.0 * PI * freqHz * i / SAMPLE_RATE)
            samples[i] = (wave * env * amplitude * Short.MAX_VALUE).toInt().toShort()
        }
        return samples
    }
}
