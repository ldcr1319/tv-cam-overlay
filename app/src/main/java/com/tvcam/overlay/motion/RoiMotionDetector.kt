package com.tvcam.overlay.motion

import com.tvcam.overlay.model.RoiConfig
import kotlin.math.abs

data class MotionCheckResult(
    val triggered: Boolean,
    val changeRatio: Float,
    val consecutiveHits: Int,
    val skippedReason: String? = null,
    val isAboveThreshold: Boolean = false
)

/**
 * 轻量级端侧 ROI 灰度帧差变动检测器。
 * 不依赖 Android Bitmap / OpenCV / FFmpeg，可直接运行 JVM 单元测试。
 */
class RoiMotionDetector {

    private var prevGray: ByteArray? = null
    private var prevWidth: Int = 0
    private var prevHeight: Int = 0
    private var consecutiveHits: Int = 0
    private var lastTriggerMs: Long = 0L

    fun reset() {
        prevGray = null
        prevWidth = 0
        prevHeight = 0
        consecutiveHits = 0
    }

    fun analyze(
        grayFrame: ByteArray,
        width: Int,
        height: Int,
        config: RoiConfig,
        nowMs: Long = System.currentTimeMillis()
    ): MotionCheckResult {
        if (!config.enabled) {
            consecutiveHits = 0
            return MotionCheckResult(false, 0f, 0, "disabled")
        }
        if (width <= 0 || height <= 0 || grayFrame.size < width * height) {
            return MotionCheckResult(false, 0f, consecutiveHits, "invalid_frame")
        }

        val previous = prevGray
        if (previous == null || prevWidth != width || prevHeight != height) {
            prevGray = grayFrame.copyOf(width * height)
            prevWidth = width
            prevHeight = height
            consecutiveHits = 0
            return MotionCheckResult(false, 0f, 0, "baseline_init")
        }

        val norm = config.normalized()
        val x0 = (norm.x * width).toInt().coerceIn(0, width - 1)
        val y0 = (norm.y * height).toInt().coerceIn(0, height - 1)
        val x1 = ((norm.x + norm.w) * width).toInt().coerceIn(x0 + 1, width)
        val y1 = ((norm.y + norm.h) * height).toInt().coerceIn(y0 + 1, height)

        // 灵敏度 1..100 映射：越灵敏，单像素差阈值与面积占比阈值越低
        val pixelThreshold = (48.0 - norm.sensitivity * 0.36).toInt().coerceIn(10, 48)
        val ratioThreshold = (0.22 - norm.sensitivity * 0.0020).toFloat().coerceIn(0.015f, 0.22f)

        var totalPixels = 0
        var changedPixels = 0
        var sumPrev = 0L
        var sumCurr = 0L

        for (y in y0 until y1) {
            val rowOffset = y * width
            for (x in x0 until x1) {
                val idx = rowOffset + x
                val p = previous[idx].toInt() and 0xFF
                val c = grayFrame[idx].toInt() and 0xFF
                sumPrev += p
                sumCurr += c
                if (abs(c - p) >= pixelThreshold) {
                    changedPixels++
                }
                totalPixels++
            }
        }

        // 更新基准帧为当前帧
        System.arraycopy(grayFrame, 0, previous, 0, width * height)

        if (totalPixels == 0) {
            return MotionCheckResult(false, 0f, 0, "empty_roi")
        }

        // 防开灯/红外夜视切换误报：整块 ROI 平均亮度单帧跳变过大时视为光照突变
        val avgDiff = abs((sumCurr - sumPrev).toFloat() / totalPixels.toFloat())
        if (avgDiff >= LIGHT_SWITCH_AVG_DIFF) {
            consecutiveHits = 0
            return MotionCheckResult(false, 0f, 0, "light_change")
        }

        val changeRatio = changedPixels.toFloat() / totalPixels.toFloat()
        val isAboveThreshold = changeRatio >= ratioThreshold

        // 冷却期内只更新基准帧，不累计连续命中次数，防止冷却刚结束时被单帧噪点误触
        val cooldownMs = norm.cooldownSec * 1000L
        if (lastTriggerMs != 0L && nowMs - lastTriggerMs < cooldownMs) {
            consecutiveHits = 0
            return MotionCheckResult(false, changeRatio, 0, "cooldown", isAboveThreshold)
        }

        if (isAboveThreshold) {
            consecutiveHits++
        } else {
            consecutiveHits = 0
        }

        if (consecutiveHits >= norm.consecutiveFrames) {
            lastTriggerMs = nowMs
            consecutiveHits = 0
            return MotionCheckResult(true, changeRatio, norm.consecutiveFrames, null, true)
        }

        return MotionCheckResult(false, changeRatio, consecutiveHits, null, isAboveThreshold)
    }

    companion object {
        private const val LIGHT_SWITCH_AVG_DIFF = 38f

        /**
         * 将 ARGB IntArray 转为单字节灰度数组（ITU-R BT.601 近似）。
         */
        fun argbToGray(argb: IntArray): ByteArray {
            val out = ByteArray(argb.size)
            for (i in argb.indices) {
                val px = argb[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                out[i] = ((r * 77 + g * 150 + b * 29) ushr 8).toByte()
            }
            return out
        }
    }
}
