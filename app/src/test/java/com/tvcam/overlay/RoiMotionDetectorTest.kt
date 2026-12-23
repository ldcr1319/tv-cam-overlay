package com.tvcam.overlay

import com.tvcam.overlay.model.RoiConfig
import com.tvcam.overlay.motion.RoiMotionDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoiMotionDetectorTest {

    private fun solidFrame(w: Int, h: Int, value: Int): ByteArray =
        ByteArray(w * h) { value.toByte() }

    private fun drawRect(frame: ByteArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int, value: Int) {
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                frame[y * w + x] = value.toByte()
            }
        }
    }

    @Test
    fun triggersOnlyWhenMotionInsideRoiAndRespectsConsecutiveAndCooldown() {
        val detector = RoiMotionDetector()
        val w = 100
        val h = 100
        val cfg = RoiConfig(
            enabled = true,
            x = 0.0f,
            y = 0.0f,
            w = 0.5f,
            h = 0.5f,
            sensitivity = 60,
            consecutiveFrames = 2,
            cooldownSec = 10
        )

        // 基准帧
        val base = solidFrame(w, h, 80)
        assertFalse(detector.analyze(base, w, h, cfg, nowMs = 1000L).triggered)

        // ROI 外（右下角）变化不应触发
        val outside = solidFrame(w, h, 80)
        drawRect(outside, w, 60, 60, 95, 95, 220)
        assertFalse(detector.analyze(outside, w, h, cfg, nowMs = 2000L).triggered)

        // 第 1 帧 ROI 内变动（小于 consecutiveFrames=2，未触发）
        val inside1 = solidFrame(w, h, 80)
        drawRect(inside1, w, 10, 10, 30, 30, 210)
        val r1 = detector.analyze(inside1, w, h, cfg, nowMs = 3000L)
        assertFalse(r1.triggered)
        assertTrue(r1.changeRatio > 0.1f)

        // 第 2 帧 ROI 内继续变动（达到 consecutiveFrames=2，触发报警）
        val inside2 = solidFrame(w, h, 80)
        drawRect(inside2, w, 15, 15, 35, 35, 220)
        val r2 = detector.analyze(inside2, w, h, cfg, nowMs = 4000L)
        assertTrue(r2.triggered)

        // 冷却期内即使连续变动也不应重复触发
        val inside3 = solidFrame(w, h, 80)
        drawRect(inside3, w, 5, 5, 25, 25, 220)
        assertFalse(detector.analyze(inside3, w, h, cfg, nowMs = 5000L).triggered)
        val inside4 = solidFrame(w, h, 80)
        drawRect(inside4, w, 20, 20, 40, 40, 220)
        assertFalse(detector.analyze(inside4, w, h, cfg, nowMs = 6000L).triggered)

        // 超过冷却期（10s）后恢复触发
        val inside5 = solidFrame(w, h, 80)
        drawRect(inside5, w, 5, 5, 25, 25, 220)
        assertFalse(detector.analyze(inside5, w, h, cfg, nowMs = 15000L).triggered)
        val inside6 = solidFrame(w, h, 80)
        drawRect(inside6, w, 20, 20, 40, 40, 220)
        assertTrue(detector.analyze(inside6, w, h, cfg, nowMs = 16000L).triggered)
    }

    @Test
    fun ignoresSuddenFullFrameLightSwitch() {
        val detector = RoiMotionDetector()
        val w = 80
        val h = 80
        val cfg = RoiConfig(enabled = true, x = 0f, y = 0f, w = 1f, h = 1f, consecutiveFrames = 1)

        detector.analyze(solidFrame(w, h, 30), w, h, cfg, nowMs = 1000L)
        val bright = solidFrame(w, h, 180)
        val result = detector.analyze(bright, w, h, cfg, nowMs = 2000L)
        assertFalse(result.triggered)
    }
}
