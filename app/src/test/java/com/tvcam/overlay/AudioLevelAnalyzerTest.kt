package com.tvcam.overlay

import com.tvcam.overlay.model.AudioMonitorConfig
import com.tvcam.overlay.motion.AudioLevelAnalyzer
import com.tvcam.overlay.motion.RtspAudioMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioLevelAnalyzerTest {

    private fun buildSinePcm16Le(samples: Int, amplitude: Double): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val s = (sin(2.0 * PI * 440.0 * i / 8000.0) * amplitude * Short.MAX_VALUE).toInt().toShort()
            out[i * 2] = (s.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun pcm16LeToLevel_distinguishesSilenceAndLoudSound() {
        val silence = ByteArray(640)
        assertEquals(0, AudioLevelAnalyzer.pcm16LeToLevel(silence))

        val quiet = buildSinePcm16Le(320, 0.01)
        val loud = buildSinePcm16Le(320, 0.45)
        val quietLevel = AudioLevelAnalyzer.pcm16LeToLevel(quiet)
        val loudLevel = AudioLevelAnalyzer.pcm16LeToLevel(loud)
        assertTrue("Expected quiet($quietLevel) < loud($loudLevel)", quietLevel < loudLevel)
        assertTrue("Expected loudLevel >= 70, got $loudLevel", loudLevel >= 70)
    }

    @Test
    fun stateMachine_triggersNormalSoundAndSustained5sWithBreathGapTolerance() {
        val analyzer = AudioLevelAnalyzer()
        val cfg = AudioMonitorConfig(
            enabled = true,
            threshold = 45,
            cooldownSec = 10,
            sustainedSec = 5,
            pauseTvOnSustained = true,
            zoomOnSustained = true
        )

        // 瞬间 200ms 杂音不应触发
        assertFalse(analyzer.feedLevel(70, cfg, nowMs = 1000L).soundDetected)
        assertFalse(analyzer.feedLevel(20, cfg, nowMs = 1200L).soundDetected)

        // 间隔超过 1.5s 重置计时后，开始持续叫声
        val d0 = analyzer.feedLevel(65, cfg, nowMs = 5000L)
        assertFalse(d0.soundDetected)
        assertFalse(d0.sustainedTriggered)

        // 持续 700ms -> 触发普通叫声报警，但未满 5 秒
        val d1 = analyzer.feedLevel(68, cfg, nowMs = 5700L)
        assertTrue(d1.soundDetected)
        assertFalse(d1.sustainedTriggered)

        // 中间换气停顿 1.4 秒（<= 1.5s），持续计时不重置
        assertFalse(analyzer.feedLevel(15, cfg, nowMs = 6400L).sustainedTriggered)
        assertFalse(analyzer.feedLevel(66, cfg, nowMs = 7100L).sustainedTriggered)
        assertFalse(analyzer.feedLevel(70, cfg, nowMs = 8500L).sustainedTriggered)

        // 到第 5 秒（nowMs = 10000L -> duration = 5000ms）触发持续叫声联动（暂停电视 + 放大80%）
        val dSustained = analyzer.feedLevel(72, cfg, nowMs = 10000L)
        assertTrue(dSustained.sustainedTriggered)

        // 冷却期内（25s）不再重复触发持续联动
        assertFalse(analyzer.feedLevel(75, cfg, nowMs = 12000L).sustainedTriggered)
    }

    @Test
    fun applyVolumePcm16Le_scalesAndClampsWithoutOverflow() {
        val src = buildSinePcm16Le(160, 0.8)
        val muted = AudioLevelAnalyzer.applyVolumePcm16Le(src, 0)
        assertEquals(0, AudioLevelAnalyzer.pcm16LeToLevel(muted))

        val same = AudioLevelAnalyzer.applyVolumePcm16Le(src, 100)
        assertTrue(src.contentEquals(same))

        val boosted = AudioLevelAnalyzer.applyVolumePcm16Le(src, 150)
        assertTrue(AudioLevelAnalyzer.pcm16LeToLevel(boosted) >= AudioLevelAnalyzer.pcm16LeToLevel(src))
    }

    @Test
    fun rtspSdpAndTransportParser_skipsBackchannelAndParsesInterleaved() {
        val sdp = """
            v=0
            o=- 1 1 IN IP4 127.0.0.1
            s=go2rtc
            m=video 0 RTP/AVP 96
            a=rtpmap:96 H265/90000
            a=control:trackID=0
            m=audio 0 RTP/AVP 97
            a=rtpmap:97 OPUS/48000/2
            a=control:trackID=1
            a=recvonly
            m=audio 0 RTP/AVP 98
            a=rtpmap:98 OPUS/48000/2
            a=control:trackID=2
            a=sendonly
        """.trimIndent()

        val track = RtspAudioMonitor.parseAudioTrackFromSdp(sdp, "rtsp://192.168.1.2:8554/xiaomi_zoom_sd")
        assertNotNull(track)
        assertEquals("OPUS", track!!.codec)
        assertEquals("rtsp://192.168.1.2:8554/xiaomi_zoom_sd/trackID=2", track.controlUrl)
        assertEquals(2, RtspAudioMonitor.parseInterleavedRtpChannel("RTP/AVP/TCP;unicast;interleaved=2-3"))
        assertEquals(0, RtspAudioMonitor.parseInterleavedRtpChannel(null))
    }
}
