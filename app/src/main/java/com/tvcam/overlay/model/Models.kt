package com.tvcam.overlay.model

import org.json.JSONArray
import org.json.JSONObject

enum class SourceMode(val value: String) {
    EXTERNAL_GO2RTC("external"),
    BUILTIN_GO2RTC("builtin");

    companion object {
        fun fromValue(raw: String?): SourceMode {
            return entries.firstOrNull { it.value.equals(raw, ignoreCase = true) }
                ?: EXTERNAL_GO2RTC
        }
    }
}

data class CustomCamera(
    val id: String,
    val name: String,
    val rtspUrl: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("rtspUrl", rtspUrl)

    companion object {
        fun fromJson(obj: JSONObject): CustomCamera? {
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            val rtspUrl = obj.optString("rtspUrl").trim()
            if (id.isEmpty() || rtspUrl.isEmpty()) return null
            return CustomCamera(
                id = id,
                name = name.ifEmpty { id },
                rtspUrl = rtspUrl
            )
        }
    }
}

data class CameraItem(
    val id: String,
    val name: String,
    val rtspUrl: String,
    val sourceType: String // "go2rtc" or "custom"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("rtspUrl", rtspUrl)
        .put("sourceType", sourceType)
}

data class OverlayConfig(
    val posX: Float = 0.03f,
    val posY: Float = 0.04f,
    val sizePercent: Int = 26,
    val volume: Int = 0,
    val showBottomBar: Boolean = true,
    val hardwareDecode: Boolean = false,
    val networkCachingMs: Int = 350
) {
    fun normalized(): OverlayConfig = copy(
        posX = posX.coerceIn(0f, 1f),
        posY = posY.coerceIn(0f, 1f),
        sizePercent = sizePercent.coerceIn(15, 100),
        volume = volume.coerceIn(0, 100),
        networkCachingMs = networkCachingMs.coerceIn(100, 3000)
    )

    fun toJson(): JSONObject = JSONObject()
        .put("posX", posX.toDouble())
        .put("posY", posY.toDouble())
        .put("sizePercent", sizePercent)
        .put("volume", volume)
        .put("showBottomBar", showBottomBar)
        .put("hardwareDecode", hardwareDecode)
        .put("networkCachingMs", networkCachingMs)

    companion object {
        fun fromJson(obj: JSONObject?): OverlayConfig {
            if (obj == null) return OverlayConfig()
            return OverlayConfig(
                posX = obj.optDouble("posX", 0.03).toFloat(),
                posY = obj.optDouble("posY", 0.04).toFloat(),
                sizePercent = obj.optInt("sizePercent", 26),
                volume = obj.optInt("volume", 0),
                showBottomBar = obj.optBoolean("showBottomBar", true),
                hardwareDecode = obj.optBoolean("hardwareDecode", false),
                networkCachingMs = obj.optInt("networkCachingMs", 350)
            ).normalized()
        }
    }
}

data class RoiConfig(
    val enabled: Boolean = false,
    val x: Float = 0.2f,
    val y: Float = 0.2f,
    val w: Float = 0.6f,
    val h: Float = 0.6f,
    val sensitivity: Int = 55, // 1..100, 越大越灵敏
    val consecutiveFrames: Int = 2,
    val cooldownSec: Int = 15,
    val alertTitle: String = "画面变动提醒",
    val alertMessage: String = "警戒区域检测到画面变动",
    val soundEnabled: Boolean = true,
    val bannerSec: Int = 6
) {
    fun normalized(): RoiConfig {
        val nx = x.coerceIn(0f, 0.95f)
        val ny = y.coerceIn(0f, 0.95f)
        val nw = w.coerceIn(0.05f, 1f - nx)
        val nh = h.coerceIn(0.05f, 1f - ny)
        return copy(
            x = nx,
            y = ny,
            w = nw,
            h = nh,
            sensitivity = sensitivity.coerceIn(1, 100),
            consecutiveFrames = consecutiveFrames.coerceIn(1, 10),
            cooldownSec = cooldownSec.coerceIn(3, 300),
            alertTitle = alertTitle.trim().ifEmpty { "画面变动提醒" },
            alertMessage = alertMessage.trim().ifEmpty { "警戒区域检测到画面变动" },
            bannerSec = bannerSec.coerceIn(2, 60)
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("x", x.toDouble())
        .put("y", y.toDouble())
        .put("w", w.toDouble())
        .put("h", h.toDouble())
        .put("sensitivity", sensitivity)
        .put("consecutiveFrames", consecutiveFrames)
        .put("cooldownSec", cooldownSec)
        .put("alertTitle", alertTitle)
        .put("alertMessage", alertMessage)
        .put("soundEnabled", soundEnabled)
        .put("bannerSec", bannerSec)

    companion object {
        fun fromJson(obj: JSONObject?): RoiConfig {
            if (obj == null) return RoiConfig()
            return RoiConfig(
                enabled = obj.optBoolean("enabled", false),
                x = obj.optDouble("x", 0.2).toFloat(),
                y = obj.optDouble("y", 0.2).toFloat(),
                w = obj.optDouble("w", 0.6).toFloat(),
                h = obj.optDouble("h", 0.6).toFloat(),
                sensitivity = obj.optInt("sensitivity", 55),
                consecutiveFrames = obj.optInt("consecutiveFrames", 2),
                cooldownSec = obj.optInt("cooldownSec", 15),
                alertTitle = obj.optString("alertTitle", "画面变动提醒"),
                alertMessage = obj.optString("alertMessage", "警戒区域检测到画面变动"),
                soundEnabled = obj.optBoolean("soundEnabled", true),
                bannerSec = obj.optInt("bannerSec", 6)
            ).normalized()
        }
    }
}

data class AppConfig(
    val sourceMode: SourceMode = SourceMode.EXTERNAL_GO2RTC,
    val externalGo2RtcUrl: String = "http://192.168.1.2:1984",
    val externalRtspPort: Int = 8554,
    val builtinAutoStopOnClose: Boolean = false,
    val activeCameraId: String = "",
    val autoStartOnBoot: Boolean = true,
    val webPort: Int = 8088,
    val overlay: OverlayConfig = OverlayConfig(),
    val roi: RoiConfig = RoiConfig(),
    val customCameras: List<CustomCamera> = emptyList()
) {
    fun toJson(): JSONObject {
        val customs = JSONArray()
        customCameras.forEach { customs.put(it.toJson()) }
        return JSONObject()
            .put("sourceMode", sourceMode.value)
            .put("externalGo2RtcUrl", externalGo2RtcUrl)
            .put("externalRtspPort", externalRtspPort)
            .put("builtinAutoStopOnClose", builtinAutoStopOnClose)
            .put("activeCameraId", activeCameraId)
            .put("autoStartOnBoot", autoStartOnBoot)
            .put("webPort", webPort)
            .put("overlay", overlay.toJson())
            .put("roi", roi.toJson())
            .put("customCameras", customs)
    }

    companion object {
        fun fromJson(obj: JSONObject?): AppConfig {
            if (obj == null) return AppConfig()
            val list = mutableListOf<CustomCamera>()
            val arr = obj.optJSONArray("customCameras")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i)?.let { CustomCamera.fromJson(it) }
                    if (item != null) list.add(item)
                }
            }
            return AppConfig(
                sourceMode = SourceMode.fromValue(obj.optString("sourceMode", "external")),
                externalGo2RtcUrl = obj.optString("externalGo2RtcUrl", "http://192.168.1.2:1984").trim(),
                externalRtspPort = obj.optInt("externalRtspPort", 8554).coerceIn(1, 65535),
                builtinAutoStopOnClose = obj.optBoolean("builtinAutoStopOnClose", false),
                activeCameraId = obj.optString("activeCameraId", ""),
                autoStartOnBoot = obj.optBoolean("autoStartOnBoot", true),
                webPort = obj.optInt("webPort", 8088).coerceIn(1024, 65535),
                overlay = OverlayConfig.fromJson(obj.optJSONObject("overlay")),
                roi = RoiConfig.fromJson(obj.optJSONObject("roi")),
                customCameras = list
            )
        }
    }
}

data class AlertPayload(
    val title: String,
    val message: String,
    val stream: String? = null,
    val autoOpenOverlay: Boolean = false,
    val durationSec: Int = 15,
    val bannerSec: Int = 8,
    val sound: Boolean = true
) {
    companion object {
        fun fromJson(obj: JSONObject): AlertPayload {
            val title = obj.optString("title", "监控报警").trim().ifEmpty { "监控报警" }
            val message = obj.optString("message", "收到监控报警事件").trim().ifEmpty { "收到监控报警事件" }
            val streamRaw = obj.optString("stream", "").trim()
            return AlertPayload(
                title = title,
                message = message,
                stream = streamRaw.ifEmpty { null },
                autoOpenOverlay = obj.optBoolean("autoOpenOverlay", false),
                durationSec = obj.optInt("durationSec", 15).coerceIn(3, 600),
                bannerSec = obj.optInt("bannerSec", 8).coerceIn(2, 60),
                sound = obj.optBoolean("sound", true)
            )
        }
    }
}

data class AlertRecord(
    val timestamp: Long,
    val source: String,
    val title: String,
    val message: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestamp", timestamp)
        .put("source", source)
        .put("title", title)
        .put("message", message)
}
