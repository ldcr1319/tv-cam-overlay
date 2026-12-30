package com.tvcam.overlay

import com.tvcam.overlay.model.AlertPayload
import com.tvcam.overlay.model.AppConfig
import com.tvcam.overlay.web.LocalWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class AlertPayloadParserTest {

    @Test
    fun parsesAndClampsValues() {
        val json = JSONObject(
            """
            {
              "title": "小米看家助手",
              "message": "检测到人形移动",
              "stream": "xiaomi_zoom_sd",
              "autoOpenOverlay": true,
              "durationSec": 9999,
              "bannerSec": 1,
              "sound": false,
              "volume": 200
            }
            """.trimIndent()
        )
        val payload = AlertPayload.fromJson(json)
        assertEquals("小米看家助手", payload.title)
        assertEquals("检测到人形移动", payload.message)
        assertEquals("xiaomi_zoom_sd", payload.stream)
        assertEquals(true, payload.autoOpenOverlay)
        assertEquals(600, payload.durationSec)
        assertEquals(2, payload.bannerSec)
        assertFalse(payload.sound)
        assertEquals(150, payload.volume)
    }

    @Test
    fun appliesDefaultsWhenFieldsMissing() {
        val payload = AlertPayload.fromJson(JSONObject())
        assertEquals("监控报警", payload.title)
        assertEquals("收到监控报警事件", payload.message)
        assertNull(payload.stream)
        assertNull(payload.autoOpenOverlay)
        assertNull(payload.durationSec)
        assertNull(payload.volume)
        assertTrue(payload.sound)
    }

    @Test
    fun readExactUtf8_preservesChineseCharacters() {
        val raw = """{"title":"小米看家助手 · 人形提醒","message":"客厅检测到画面变动"}"""
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val decoded = LocalWebServer.readExactUtf8(ByteArrayInputStream(bytes), bytes.size)
        val parsed = AlertPayload.fromJson(JSONObject(decoded))
        assertEquals("小米看家助手 · 人形提醒", parsed.title)
        assertEquals("客厅检测到画面变动", parsed.message)
    }

    @Test
    fun normalizesBannerBgColorAndTheme() {
        assertEquals("#E61D4ED8", AppConfig.normalizeHexColor("#e61d4ed8"))
        assertEquals("#FF00AA", AppConfig.normalizeHexColor("#ff00aa"))
        assertEquals(AppConfig.DEFAULT_ALERT_BG_COLOR, AppConfig.normalizeHexColor("not-a-color"))
        assertEquals("light", AppConfig.normalizeTheme("LIGHT"))
        assertEquals("dark", AppConfig.normalizeTheme("unknown"))

        val payload = AlertPayload.fromJson(JSONObject("""{"title":"t","message":"m","bgColor":"#cc15803d"}"""))
        assertEquals("#CC15803D", payload.bgColor)
        assertFalse(payload.force)

        val forced = AlertPayload.fromJson(JSONObject("""{"title":"t","message":"m","force":true}"""))
        assertTrue(forced.force)
    }

    @Test
    fun appConfig_preservesEmptyExternalUrlAndCredentials() {
        val cfg = AppConfig(
            externalGo2RtcUrl = "",
            externalGo2RtcUsername = "admin",
            externalGo2RtcPassword = "p@ss word"
        )
        val roundTrip = AppConfig.fromJson(cfg.toJson())
        assertEquals("", roundTrip.externalGo2RtcUrl)
        assertEquals("admin", roundTrip.externalGo2RtcUsername)
        assertEquals("p@ss word", roundTrip.externalGo2RtcPassword)
    }

    @Test
    fun appConfig_roundTripsAutoResumeOnBootFlags() {
        val defaults = AppConfig.fromJson(JSONObject())
        assertFalse(defaults.autoStealthOnBoot)
        assertFalse(defaults.autoSoundHaOnBoot)
        assertFalse(defaults.autoMotionOnBoot)

        val enabled = AppConfig(
            autoStealthOnBoot = true,
            autoSoundHaOnBoot = true,
            autoMotionOnBoot = true
        )
        val parsed = AppConfig.fromJson(enabled.toJson())
        assertTrue(parsed.autoStealthOnBoot)
        assertTrue(parsed.autoSoundHaOnBoot)
        assertTrue(parsed.autoMotionOnBoot)
    }
}
