package com.tvcam.overlay.motion

import com.tvcam.overlay.model.AudioMonitorConfig
import kotlin.math.log10
import kotlin.math.sqrt

data class AudioTriggerDecision(
    val level: Int,
    val soundDetected: Boolean,
    val sustainedTriggered: Boolean,
    val activeDurationMs: Long
)

/**
 * 纯 Kotlin 声音响度计算与持续叫声状态机（无 Android 依赖，可直接跑 JVM 单测）。
 */
class AudioLevelAnalyzer {

    private var activeStartMs: Long = 0L
    private var lastAboveMs: Long = 0L
    private var lastAlertMs: Long = 0L
    private var lastSustainedMs: Long = 0L

    fun reset() {
        activeStartMs = 0L
        lastAboveMs = 0L
    }

    fun feedLevel(level: Int, config: AudioMonitorConfig, nowMs: Long = System.currentTimeMillis()): AudioTriggerDecision {
        val norm = config.normalized()
        if (!norm.enabled) {
            reset()
            return AudioTriggerDecision(level, false, false, 0L)
        }

        // 无论当前帧是否有声，只要距上一次高于阈值已超过允许的换气间隙，就重置持续计时
        if (activeStartMs != 0L && nowMs - lastAboveMs > BREATH_GAP_TOLERANCE_MS) {
            activeStartMs = 0L
        }

        val above = level >= norm.threshold
        if (above) {
            if (activeStartMs == 0L) {
                activeStartMs = nowMs
            }
            lastAboveMs = nowMs
        }

        val durationMs = if (activeStartMs != 0L) (nowMs - activeStartMs).coerceAtLeast(0L) else 0L

        // 1. 普通叫声触发（需持续 >= 600ms 过滤瞬间“咔哒”杂音）
        var soundAlert = false
        if (above && durationMs >= MIN_SOUND_HOLD_MS) {
            val cooldownMs = norm.cooldownSec * 1000L
            if (lastAlertMs == 0L || nowMs - lastAlertMs >= cooldownMs) {
                lastAlertMs = nowMs
                soundAlert = true
            }
        }

        // 2. 实验性持续发声触发（默认持续 >= 5 秒：触发自动暂停电视 + 放大窗口到 80%）
        var sustained = false
        val sustainedMs = norm.sustainedSec * 1000L
        if (above && durationMs >= sustainedMs && (norm.pauseTvOnSustained || norm.zoomOnSustained)) {
            if (lastSustainedMs == 0L || nowMs - lastSustainedMs >= SUSTAINED_COOLDOWN_MS) {
                lastSustainedMs = nowMs
                sustained = true
            }
        }

        return AudioTriggerDecision(
            level = level,
            soundDetected = soundAlert,
            sustainedTriggered = sustained,
            activeDurationMs = durationMs
        )
    }

    companion object {
        private const val MIN_SOUND_HOLD_MS = 600L
        private const val BREATH_GAP_TOLERANCE_MS = 1500L
        private const val SUSTAINED_COOLDOWN_MS = 25000L

        /**
         * 将 16-bit Little-Endian PCM 数据转为 0..100 直观声音响度值。
         */
        fun pcm16LeToLevel(pcm: ByteArray, length: Int = pcm.size): Int {
            val sampleCount = (length / 2).coerceAtMost(pcm.size / 2)
            if (sampleCount <= 0) return 0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < sampleCount * 2) {
                val lo = pcm[i].toInt() and 0xFF
                val hi = pcm[i + 1].toInt()
                val sample = (hi shl 8) or lo
                sumSq += sample.toDouble() * sample.toDouble()
                i += 2
            }
            val rms = sqrt(sumSq / sampleCount)
            if (rms < 1.0) return 0
            val dbfs = 20.0 * log10(rms / 32768.0) // -90 .. 0 dB
            // 将 -62dB（极安静底噪）.. -8dB（大声哭喊）线性映射到 0..100
            return (((dbfs + 62.0) / 54.0) * 100.0).toInt().coerceIn(0, 100)
        }

        /**
         * 对 16-bit LE PCM 按百分比（0..150）调节音量，带防溢出削波保护。
         */
        fun applyVolumePcm16Le(pcm: ByteArray, volumePercent: Int): ByteArray {
            val pct = volumePercent.coerceIn(0, 150)
            if (pct == 100) return pcm
            val out = ByteArray(pcm.size)
            if (pct == 0) return out
            val gain = pct / 100.0
            var i = 0
            while (i + 1 < pcm.size) {
                val lo = pcm[i].toInt() and 0xFF
                val hi = pcm[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val scaled = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[i] = (scaled and 0xFF).toByte()
                out[i + 1] = ((scaled ushr 8) and 0xFF).toByte()
                i += 2
            }
            return out
        }

        /**
         * 解码 G.711 A-law (PCMA) 为 16-bit LE PCM。
         */
        fun decodePcmaToPcm16Le(data: ByteArray, offset: Int, length: Int): ByteArray {
            val out = ByteArray(length * 2)
            for (i in 0 until length) {
                var a = (data[offset + i].toInt() and 0xFF) xor 0x55
                var t = (a and 0x0F) shl 4
                val seg = (a and 0x70) ushr 4
                t = when (seg) {
                    0 -> t + 8
                    1 -> t + 0x108
                    else -> (t + 0x108) shl (seg - 1)
                }
                val sample = if ((a and 0x80) != 0) t else -t
                out[i * 2] = (sample and 0xFF).toByte()
                out[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
            return out
        }

        /**
         * 解码 G.711 μ-law (PCMU) 为 16-bit LE PCM。
         */
        fun decodePcmuToPcm16Le(data: ByteArray, offset: Int, length: Int): ByteArray {
            val out = ByteArray(length * 2)
            for (i in 0 until length) {
                val u = (data[offset + i].toInt() and 0xFF).inv() and 0xFF
                var t = ((u and 0x0F) shl 3) + 0x84
                t = t shl ((u and 0x70) ushr 4)
                val sample = if ((u and 0x80) != 0) (0x84 - t) else (t - 0x84)
                out[i * 2] = (sample and 0xFF).toByte()
                out[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}
