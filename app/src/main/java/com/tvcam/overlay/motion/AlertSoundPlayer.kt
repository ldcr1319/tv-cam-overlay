package com.tvcam.overlay.motion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * 纯 PCM 合成清脆柔和提示音 / 测试铃声。
 * 使用 USAGE_MEDIA（媒体音量通道）确保在 TCL 等 Android TV 喇叭及回音壁上 100% 能响出声，
 * 且不申请 AudioFocus，不会暂停正在播放的电视影视 App。
 */
object AlertSoundPlayer {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "alert-sound-player").apply { isDaemon = true }
    }

    private const val SAMPLE_RATE = 44100

    fun playDingDong() {
        playNotes(
            listOf(
                Note(880.0, 140, 0.55),
                Note(0.0, 45, 0.0),
                Note(1174.66, 240, 0.50)
            )
        )
    }

    fun playTestRingtone() {
        // 一小段约 1.6 秒的清脆门铃测试旋律（C5 -> E5 -> G5 -> C6）
        playNotes(
            listOf(
                Note(523.25, 160, 0.55),
                Note(0.0, 40, 0.0),
                Note(659.25, 160, 0.55),
                Note(0.0, 40, 0.0),
                Note(783.99, 180, 0.55),
                Note(0.0, 50, 0.0),
                Note(1046.50, 320, 0.52),
                Note(0.0, 120, 0.0),
                Note(783.99, 140, 0.45),
                Note(0.0, 40, 0.0),
                Note(1046.50, 300, 0.52)
            )
        )
    }

    private data class Note(val freqHz: Double, val durationMs: Int, val amplitude: Double)

    private fun playNotes(notes: List<Note>) {
        executor.execute {
            var track: AudioTrack? = null
            try {
                val pcm = buildMelodyPcm(notes)
                val byteSize = pcm.size * 2
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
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
                val durationMs = (pcm.size * 1000L) / SAMPLE_RATE + 150L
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

    private fun buildMelodyPcm(notes: List<Note>): ShortArray {
        val segments = notes.map { note ->
            if (note.freqHz <= 0.0) {
                ShortArray((SAMPLE_RATE * note.durationMs) / 1000)
            } else {
                generateTone(note.freqHz, note.durationMs, note.amplitude)
            }
        }
        val total = segments.sumOf { it.size }
        val result = ShortArray(total)
        var offset = 0
        for (seg in segments) {
            System.arraycopy(seg, 0, result, offset, seg.size)
            offset += seg.size
        }
        return result
    }

    private fun generateTone(freqHz: Double, durationMs: Int, amplitude: Double): ShortArray {
        val count = (SAMPLE_RATE * durationMs) / 1000
        val samples = ShortArray(count)
        val fadeIn = min(count / 6, (SAMPLE_RATE * 0.015).toInt()).coerceAtLeast(1)
        val fadeOut = min(count / 2, (SAMPLE_RATE * 0.08).toInt()).coerceAtLeast(1)
        for (i in 0 until count) {
            val env = when {
                i < fadeIn -> i.toDouble() / fadeIn
                i > count - fadeOut -> (count - i).toDouble() / fadeOut
                else -> 1.0
            }
            // 基频 + 少量二次泛音，听感接近电子门铃更自然
            val t = 2.0 * PI * freqHz * i / SAMPLE_RATE
            val wave = sin(t) * 0.82 + sin(t * 2.0) * 0.18
            samples[i] = (wave * env * amplitude * Short.MAX_VALUE).toInt().coerceIn(
                Short.MIN_VALUE.toInt(),
                Short.MAX_VALUE.toInt()
            ).toShort()
        }
        return samples
    }
}
