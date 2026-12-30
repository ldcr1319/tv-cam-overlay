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
    val hardwareDecode: Boolean = true,
    val useSurfaceView: Boolean = true,
    val networkCachingMs: Int = 350
) {
    fun normalized(): OverlayConfig = copy(
        posX = posX.coerceIn(0f, 1f),
        posY = posY.coerceIn(0f, 1f),
        sizePercent = sizePercent.coerceIn(15, 100),
        volume = volume.coerceIn(0, 150),
        networkCachingMs = networkCachingMs.coerceIn(100, 3000)
    )

    fun toJson(): JSONObject = JSONObject()
        .put("posX", posX.toDouble())
        .put("posY", posY.toDouble())
        .put("sizePercent", sizePercent)
        .put("volume", volume)
        .put("showBottomBar", showBottomBar)
        .put("hardwareDecode", hardwareDecode)
        .put("useSurfaceView", useSurfaceView)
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
                hardwareDecode = obj.optBoolean("hardwareDecode", true),
                useSurfaceView = obj.optBoolean("useSurfaceView", true),
                networkCachingMs = obj.optInt("networkCachingMs", 350)
            ).normalized()
        }
    }
}

data class RoiConfig(
    val enabled: Boolean = false,
    val autoPopupOnMotion: Boolean = false, // 平时隐身守望，有变动才自动显示小窗
    val popupDurationSec: Int = 20,         // 变动弹出后保持显示秒数（静止后自动隐身）
    val popupVolume: Int = 80,              // 自动弹出时的摄像头音量（0=静音，1..150=出声）
    val pauseTvOnSustainedMotion: Boolean = false, // 动作/声音持续 N 秒自动暂停电视播放
    val pauseTvDurationSec: Int = 5,               // 持续多少秒触发自动暂停（默认 5 秒）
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
            popupDurationSec = popupDurationSec.coerceIn(5, 600),
            popupVolume = popupVolume.coerceIn(0, 150),
            pauseTvDurationSec = pauseTvDurationSec.coerceIn(2, 60),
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
        .put("autoPopupOnMotion", autoPopupOnMotion)
        .put("popupDurationSec", popupDurationSec)
        .put("popupVolume", popupVolume)
        .put("pauseTvOnSustainedMotion", pauseTvOnSustainedMotion)
        .put("pauseTvDurationSec", pauseTvDurationSec)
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
                autoPopupOnMotion = obj.optBoolean("autoPopupOnMotion", false),
                popupDurationSec = obj.optInt("popupDurationSec", 20),
                popupVolume = obj.optInt("popupVolume", 80),
                pauseTvOnSustainedMotion = obj.optBoolean("pauseTvOnSustainedMotion", false),
                pauseTvDurationSec = obj.optInt("pauseTvDurationSec", 5),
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

data class AudioMonitorConfig(
    val enabled: Boolean = false,
    val threshold: Int = 42,               // 10..95 声音响度阈值
    val autoPopupOnSound: Boolean = true,  // 检测到叫声时自动弹出小窗
    val popupDurationSec: Int = 25,        // 弹出保持时长（秒）
    val popupVolume: Int = 80,             // 弹出时摄像头拾音音量（0..150）
    val cooldownSec: Int = 12,             // 普通叫声报警冷却（秒）
    val alertTitle: String = "检测到宝宝叫声/声音",
    val alertMessage: String = "摄像头检测到明显声音，请留意查看",
    val soundEnabled: Boolean = true,      // 触发时播叮咚提示音
    val sustainedSec: Int = 5,             // 实验性：持续发声多少秒触发放大/暂停（默认 5 秒）
    val pauseTvOnSustained: Boolean = true,// 实验性：持续满 N 秒自动暂停电视（已暂停则跳过）
    val zoomOnSustained: Boolean = true,   // 实验性：持续满 N 秒自动放大窗口
    val zoomSizePercent: Int = 80          // 实验性：放大窗口比例（默认 80%）
) {
    fun normalized(): AudioMonitorConfig = copy(
        threshold = threshold.coerceIn(10, 95),
        popupDurationSec = popupDurationSec.coerceIn(5, 600),
        popupVolume = popupVolume.coerceIn(0, 150),
        cooldownSec = cooldownSec.coerceIn(3, 300),
        alertTitle = alertTitle.trim().ifEmpty { "检测到宝宝叫声/声音" },
        alertMessage = alertMessage.trim().ifEmpty { "摄像头检测到明显声音，请留意查看" },
        sustainedSec = sustainedSec.coerceIn(2, 60),
        zoomSizePercent = zoomSizePercent.coerceIn(40, 100)
    )

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("threshold", threshold)
        .put("autoPopupOnSound", autoPopupOnSound)
        .put("popupDurationSec", popupDurationSec)
        .put("popupVolume", popupVolume)
        .put("cooldownSec", cooldownSec)
        .put("alertTitle", alertTitle)
        .put("alertMessage", alertMessage)
        .put("soundEnabled", soundEnabled)
        .put("sustainedSec", sustainedSec)
        .put("pauseTvOnSustained", pauseTvOnSustained)
        .put("zoomOnSustained", zoomOnSustained)
        .put("zoomSizePercent", zoomSizePercent)

    companion object {
        fun fromJson(obj: JSONObject?): AudioMonitorConfig {
            if (obj == null) return AudioMonitorConfig()
            return AudioMonitorConfig(
                enabled = obj.optBoolean("enabled", false),
                threshold = obj.optInt("threshold", 42),
                autoPopupOnSound = obj.optBoolean("autoPopupOnSound", true),
                popupDurationSec = obj.optInt("popupDurationSec", 25),
                popupVolume = obj.optInt("popupVolume", 80),
                cooldownSec = obj.optInt("cooldownSec", 12),
                alertTitle = obj.optString("alertTitle", "检测到宝宝叫声/声音"),
                alertMessage = obj.optString("alertMessage", "摄像头检测到明显声音，请留意查看"),
                soundEnabled = obj.optBoolean("soundEnabled", true),
                sustainedSec = obj.optInt("sustainedSec", 5),
                pauseTvOnSustained = obj.optBoolean("pauseTvOnSustained", true),
                zoomOnSustained = obj.optBoolean("zoomOnSustained", true),
                zoomSizePercent = obj.optInt("zoomSizePercent", 80)
            ).normalized()
        }
    }
}

data class AppConfig(
    val sourceMode: SourceMode = SourceMode.EXTERNAL_GO2RTC,
    val externalGo2RtcUrl: String = "http://192.168.1.2:1984",
    val externalGo2RtcUsername: String = "",
    val externalGo2RtcPassword: String = "",
    val externalRtspPort: Int = 8554,
    val builtinAutoStopOnClose: Boolean = false,
    val activeCameraId: String = "",
    val autoStartOnBoot: Boolean = true,
    val autoStealthOnBoot: Boolean = false,
    val autoSoundHaOnBoot: Boolean = false,
    val autoMotionOnBoot: Boolean = false,
    val webPort: Int = 8088,
    val uiTheme: String = "dark", // "dark" | "light"
    val alertBannerBgColor: String = DEFAULT_ALERT_BG_COLOR,
    val webhookAutoOpen: Boolean = true,
    val webhookDurationSec: Int = 20,
    val webhookVolume: Int = 80,
    val overlay: OverlayConfig = OverlayConfig(),
    val roi: RoiConfig = RoiConfig(),
    val audioMonitor: AudioMonitorConfig = AudioMonitorConfig(),
    val customCameras: List<CustomCamera> = emptyList()
) {
    fun toJson(): JSONObject {
        val customs = JSONArray()
        customCameras.forEach { customs.put(it.toJson()) }
        return JSONObject()
            .put("sourceMode", sourceMode.value)
            .put("externalGo2RtcUrl", externalGo2RtcUrl)
            .put("externalGo2RtcUsername", externalGo2RtcUsername)
            .put("externalGo2RtcPassword", externalGo2RtcPassword)
            .put("externalRtspPort", externalRtspPort)
            .put("builtinAutoStopOnClose", builtinAutoStopOnClose)
            .put("activeCameraId", activeCameraId)
            .put("autoStartOnBoot", autoStartOnBoot)
            .put("autoStealthOnBoot", autoStealthOnBoot)
            .put("autoSoundHaOnBoot", autoSoundHaOnBoot)
            .put("autoMotionOnBoot", autoMotionOnBoot)
            .put("webPort", webPort)
            .put("uiTheme", uiTheme)
            .put("alertBannerBgColor", alertBannerBgColor)
            .put("webhookAutoOpen", webhookAutoOpen)
            .put("webhookDurationSec", webhookDurationSec)
            .put("webhookVolume", webhookVolume)
            .put("overlay", overlay.toJson())
            .put("roi", roi.toJson())
            .put("audioMonitor", audioMonitor.toJson())
            .put("customCameras", customs)
    }

    companion object {
        const val DEFAULT_ALERT_BG_COLOR = "#E6B91C1C"

        fun normalizeTheme(raw: String?): String =
            if (raw.equals("light", ignoreCase = true)) "light" else "dark"

        fun normalizeHexColor(raw: String?, fallback: String = DEFAULT_ALERT_BG_COLOR): String {
            val s = raw?.trim().orEmpty()
            if (s.matches(Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$"))) {
                return s.uppercase()
            }
            return fallback
        }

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
                externalGo2RtcUsername = obj.optString("externalGo2RtcUsername", "").trim(),
                externalGo2RtcPassword = obj.optString("externalGo2RtcPassword", ""),
                externalRtspPort = obj.optInt("externalRtspPort", 8554).coerceIn(1, 65535),
                builtinAutoStopOnClose = obj.optBoolean("builtinAutoStopOnClose", false),
                activeCameraId = obj.optString("activeCameraId", ""),
                autoStartOnBoot = obj.optBoolean("autoStartOnBoot", true),
                autoStealthOnBoot = obj.optBoolean("autoStealthOnBoot", false),
                autoSoundHaOnBoot = obj.optBoolean("autoSoundHaOnBoot", false),
                autoMotionOnBoot = obj.optBoolean("autoMotionOnBoot", false),
                webPort = obj.optInt("webPort", 8088).coerceIn(1024, 65535),
                uiTheme = normalizeTheme(obj.optString("uiTheme", "dark")),
                alertBannerBgColor = normalizeHexColor(obj.optString("alertBannerBgColor", DEFAULT_ALERT_BG_COLOR)),
                webhookAutoOpen = obj.optBoolean("webhookAutoOpen", true),
                webhookDurationSec = obj.optInt("webhookDurationSec", 20).coerceIn(5, 600),
                webhookVolume = obj.optInt("webhookVolume", 80).coerceIn(0, 150),
                overlay = OverlayConfig.fromJson(obj.optJSONObject("overlay")),
                roi = RoiConfig.fromJson(obj.optJSONObject("roi")),
                audioMonitor = AudioMonitorConfig.fromJson(obj.optJSONObject("audioMonitor")),
                customCameras = list
            )
        }
    }
}

data class AlertPayload(
    val title: String,
    val message: String,
    val stream: String? = null,
    val autoOpenOverlay: Boolean? = null,
    val durationSec: Int? = null,
    val bannerSec: Int = 8,
    val sound: Boolean = true,
    val volume: Int? = null,
    val bgColor: String? = null,
    val pauseTv: Boolean = false,
    val force: Boolean = false
) {
    companion object {
        fun fromJson(obj: JSONObject): AlertPayload {
            val title = obj.optString("title", "监控报警").trim().ifEmpty { "监控报警" }
            val message = obj.optString("message", "收到监控报警事件").trim().ifEmpty { "收到监控报警事件" }
            val streamRaw = obj.optString("stream", "").trim()
            val autoOpen = if (obj.has("autoOpenOverlay") && !obj.isNull("autoOpenOverlay")) {
                obj.optBoolean("autoOpenOverlay")
            } else {
                null
            }
            val duration = if (obj.has("durationSec") && !obj.isNull("durationSec")) {
                obj.optInt("durationSec", 15).coerceIn(3, 600)
            } else {
                null
            }
            val volume = if (obj.has("volume") && !obj.isNull("volume")) {
                obj.optInt("volume", 80).coerceIn(0, 150)
            } else {
                null
            }
            val bgColorRaw = if (obj.has("bgColor") && !obj.isNull("bgColor")) {
                val c = obj.optString("bgColor", "").trim()
                if (c.matches(Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$"))) c.uppercase() else null
            } else {
                null
            }
            return AlertPayload(
                title = title,
                message = message,
                stream = streamRaw.ifEmpty { null },
                autoOpenOverlay = autoOpen,
                durationSec = duration,
                bannerSec = obj.optInt("bannerSec", 8).coerceIn(2, 60),
                sound = obj.optBoolean("sound", true),
                volume = volume,
                bgColor = bgColorRaw,
                pauseTv = obj.optBoolean("pauseTv", false),
                force = obj.optBoolean("force", false)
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
