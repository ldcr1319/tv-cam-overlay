package com.tvcam.overlay

import com.tvcam.overlay.data.Go2RtcClient
import org.junit.Assert.assertEquals
import org.junit.Test

class Go2RtcClientTest {

    @Test
    fun normalizeBaseUrl_addsHttpAndTrimsSlash() {
        assertEquals("http://192.168.1.2:1984", Go2RtcClient.normalizeBaseUrl("192.168.1.2:1984/"))
        assertEquals("http://192.168.1.2:1984", Go2RtcClient.normalizeBaseUrl("  http://192.168.1.2:1984/// "))
        assertEquals("https://nas.local:1984", Go2RtcClient.normalizeBaseUrl("https://nas.local:1984/"))
    }

    @Test
    fun buildRtspUrl_usesHostAndConfiguredPort() {
        assertEquals(
            "rtsp://192.168.31.10:8554/xiaomi_zoom_sd",
            Go2RtcClient.buildRtspUrl("http://192.168.31.10:1984", "xiaomi_zoom_sd", 8554)
        )
        assertEquals(
            "rtsp://192.168.31.10:9554/living%20room",
            Go2RtcClient.buildRtspUrl("http://192.168.31.10:1984", "living room", 9554)
        )
    }

    @Test
    fun parseStreamsJson_sortsStreamsAndBuildsItems() {
        val sample = """
            {
              "xiaomi_zoom_hd": {"producers": []},
              "xiaomi_zoom_sd": {"producers": []}
            }
        """.trimIndent()

        val items = Go2RtcClient.parseStreamsJson(sample, "http://192.168.1.5:1984", 8554)
        assertEquals(2, items.size)
        assertEquals("xiaomi_zoom_hd", items[0].name)
        assertEquals("go2rtc:xiaomi_zoom_hd", items[0].id)
        assertEquals("rtsp://192.168.1.5:8554/xiaomi_zoom_hd", items[0].rtspUrl)
        assertEquals("xiaomi_zoom_sd", items[1].name)
    }
}
