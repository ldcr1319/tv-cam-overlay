package com.tvcam.overlay.web

import com.tvcam.overlay.data.Go2RtcClient
import com.tvcam.overlay.model.AlertPayload
import com.tvcam.overlay.model.AudioMonitorConfig
import com.tvcam.overlay.model.RoiConfig
import com.tvcam.overlay.model.SourceMode
import com.tvcam.overlay.motion.AlertSoundPlayer
import com.tvcam.overlay.overlay.OverlayService
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

class LocalWebServer(
    private val service: OverlayService,
    port: Int
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return addCors(newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, ""))
        }

        val path = session.uri ?: "/"
        val resp = try {
            when {
                path == "/" || path == "/index.html" -> serveIndexHtml()
                path == "/api/status" && session.method == Method.GET -> handleStatus()
                path == "/api/snapshot.jpg" && session.method == Method.GET -> handleSnapshot()
                path == "/api/overlay/open" && session.method == Method.POST -> handleOverlayOpen(session)
                path == "/api/overlay/stealth" && session.method == Method.POST -> handleOverlayStealth(session)
                path == "/api/overlay/close" && session.method == Method.POST -> {
                    service.closeOverlay()
                    okJson(JSONObject().put("overlayShowing", false))
                }
                path == "/api/overlay/reconnect" && session.method == Method.POST -> {
                    service.overlayController.reconnect()
                    okJson()
                }
                path == "/api/overlay/config" && session.method == Method.POST -> handleOverlayConfig(session)
                path == "/api/settings" && session.method == Method.POST -> handleSettings(session)
                path == "/api/appearance" && session.method == Method.POST -> handleAppearance(session)
                path == "/api/webhook/settings" && session.method == Method.POST -> handleWebhookSettings(session)
                path == "/api/cameras/refresh" && session.method == Method.POST -> handleRefreshCameras()
                path == "/api/cameras/custom" && session.method == Method.POST -> handleAddCustomCamera(session)
                path == "/api/cameras/custom" && session.method == Method.DELETE -> handleDeleteCustomCamera(session)
                path == "/api/roi" && session.method == Method.POST -> handleRoiConfig(session)
                path == "/api/audio-monitor" && session.method == Method.POST -> handleAudioMonitorConfig(session)
                path == "/api/audio-monitor/test-sustained" && session.method == Method.POST -> {
                    val cfg = service.configStore.get().audioMonitor
                    val msg = service.triggerSustainedSoundAction(
                        level = (cfg.threshold + 15).coerceAtMost(95),
                        durationSec = cfg.sustainedSec,
                        isTest = true
                    )
                    okJson(JSONObject().put("message", msg))
                }
                path == "/api/alert" && session.method == Method.POST -> handleAlertWebhook(session)
                path == "/api/sound/test" && session.method == Method.POST -> {
                    AlertSoundPlayer.playTestRingtone()
                    okJson(JSONObject().put("played", true))
                }
                path == "/api/tv/pause" && session.method == Method.POST -> {
                    val res = service.pauseTvPlayback()
                    okJson(JSONObject().put("attempted", res.attempted).put("reason", res.reason))
                }
                path == "/api/builtin/info" && session.method == Method.GET -> handleBuiltinInfo()
                path == "/api/builtin/control" && session.method == Method.POST -> handleBuiltinControl(session)
                path == "/api/builtin/config" && session.method == Method.POST -> handleBuiltinSaveConfig(session)
                path == "/api/builtin/stream" && session.method == Method.POST -> handleBuiltinAddStream(session)
                else -> errorJson(Response.Status.NOT_FOUND, "未找到接口: $path")
            }
        } catch (e: Exception) {
            errorJson(Response.Status.INTERNAL_ERROR, e.message ?: "服务器内部错误")
        }

        return addCors(resp)
    }

    private fun serveIndexHtml(): Response {
        val html = service.assets.open("web/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun handleStatus(): Response {
        val cfg = service.configStore.get()
        val cams = JSONArray()
        service.getAllCameras().forEach { cams.put(it.toJson()) }

        val alerts = JSONArray()
        service.getAlertHistory().forEach { alerts.put(it.toJson()) }

        val data = JSONObject()
            .put("config", cfg.toJson())
            .put("cameras", cams)
            .put("overlayShowing", service.overlayController.isShowing)
            .put("stealthHidden", service.overlayController.isStealthHidden)
            .put("stealthMonitorMode", service.overlayController.stealthMonitorMode)
            .put("effectiveVolume", service.overlayController.effectiveVolume())
            .put("currentCamera", service.overlayController.currentCamera?.toJson() ?: JSONObject.NULL)
            .put("playerState", service.overlayController.playerStateText)
            .put("debugInfo", service.overlayController.getDebugInfo())
            .put("hasOverlayPermission", service.overlayController.hasOverlayPermission())
            .put("webUrl", service.getWebControlUrl())
            .put("builtinGo2RtcUrl", service.getBuiltinGo2RtcWebUrl())
            .put("builtinBinaryAvailable", service.builtinGo2Rtc.isBinaryAvailable())
            .put("builtinRunning", service.builtinGo2Rtc.isRunning())
            .put("lastSyncError", service.lastSyncError ?: JSONObject.NULL)
            .put("lastMotionRatio", service.overlayController.lastMotionRatio.toDouble())
            .put("audioLevel", service.audioMonitor.currentLevel)
            .put("audioMonitorStatus", service.audioMonitor.statusText)
            .put("audioMonitorRunning", service.audioMonitor.isRunning())
            .put("alerts", alerts)

        return okJson(data)
    }

    private fun handleSnapshot(): Response {
        val bytes = service.overlayController.captureSnapshotJpeg()
            ?: return errorJson(Response.Status.NOT_FOUND, "请先在电视上开启监控小窗并等待画面出图后再抓帧")
        return newFixedLengthResponse(
            Response.Status.OK,
            "image/jpeg",
            ByteArrayInputStream(bytes),
            bytes.size.toLong()
        ).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handleOverlayOpen(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val cameraId = body.optString("cameraId", "").trim().ifEmpty { null }
        val result = service.openCameraById(cameraId)
        return if (result.isSuccess) {
            okJson(JSONObject().put("camera", result.getOrThrow().toJson()))
        } else {
            errorJson(Response.Status.BAD_REQUEST, result.exceptionOrNull()?.message ?: "开启失败")
        }
    }

    private fun handleOverlayStealth(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val cameraId = body.optString("cameraId", "").trim().ifEmpty { null }
        val result = service.startStealthMonitor(cameraId)
        return if (result.isSuccess) {
            okJson(JSONObject().put("camera", result.getOrThrow().toJson()))
        } else {
            errorJson(Response.Status.BAD_REQUEST, result.exceptionOrNull()?.message ?: "启动静默守望失败")
        }
    }

    private fun handleAppearance(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val theme = if (body.has("uiTheme")) body.optString("uiTheme") else null
        val bgColor = if (body.has("alertBannerBgColor")) body.optString("alertBannerBgColor") else null
        val updated = service.updateAppearanceSettings(theme, bgColor)
        return okJson(JSONObject().put("config", updated.toJson()))
    }

    private fun handleWebhookSettings(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val autoOpen = if (body.has("webhookAutoOpen")) body.optBoolean("webhookAutoOpen") else null
        val duration = if (body.has("webhookDurationSec")) body.optInt("webhookDurationSec") else null
        val volume = if (body.has("webhookVolume")) body.optInt("webhookVolume") else null
        val updated = service.updateWebhookSettings(autoOpen, duration, volume)
        return okJson(JSONObject().put("config", updated.toJson()))
    }

    private fun handleOverlayConfig(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val updated = service.updateOverlayConfig { cur ->
            cur.copy(
                posX = if (body.has("posX")) body.optDouble("posX", cur.posX.toDouble()).toFloat() else cur.posX,
                posY = if (body.has("posY")) body.optDouble("posY", cur.posY.toDouble()).toFloat() else cur.posY,
                sizePercent = if (body.has("sizePercent")) body.optInt("sizePercent", cur.sizePercent) else cur.sizePercent,
                volume = if (body.has("volume")) body.optInt("volume", cur.volume) else cur.volume,
                showBottomBar = if (body.has("showBottomBar")) body.optBoolean("showBottomBar", cur.showBottomBar) else cur.showBottomBar,
                hardwareDecode = if (body.has("hardwareDecode")) body.optBoolean("hardwareDecode", cur.hardwareDecode) else cur.hardwareDecode,
                useSurfaceView = if (body.has("useSurfaceView")) body.optBoolean("useSurfaceView", cur.useSurfaceView) else cur.useSurfaceView,
                networkCachingMs = if (body.has("networkCachingMs")) body.optInt("networkCachingMs", cur.networkCachingMs) else cur.networkCachingMs
            )
        }
        return okJson(JSONObject().put("overlay", updated.overlay.toJson()))
    }

    private fun handleSettings(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val cur = service.configStore.get()
        val mode = if (body.has("sourceMode")) SourceMode.fromValue(body.optString("sourceMode")) else cur.sourceMode
        val extUrl = if (body.has("externalGo2RtcUrl")) body.optString("externalGo2RtcUrl") else null
        val extUser = if (body.has("externalGo2RtcUsername")) body.optString("externalGo2RtcUsername") else null
        val extPass = if (body.has("externalGo2RtcPassword")) body.optString("externalGo2RtcPassword") else null
        val rtspPort = if (body.has("externalRtspPort")) body.optInt("externalRtspPort", cur.externalRtspPort) else null
        val autoStop = if (body.has("builtinAutoStopOnClose")) body.optBoolean("builtinAutoStopOnClose") else null
        val autoBoot = if (body.has("autoStartOnBoot")) body.optBoolean("autoStartOnBoot") else null
        val autoStealthBoot = if (body.has("autoStealthOnBoot")) body.optBoolean("autoStealthOnBoot") else null
        val autoSoundHaBoot = if (body.has("autoSoundHaOnBoot")) body.optBoolean("autoSoundHaOnBoot") else null
        val autoMotionBoot = if (body.has("autoMotionOnBoot")) body.optBoolean("autoMotionOnBoot") else null

        val updated = service.updateSourceSettings(
            mode = mode,
            externalUrl = extUrl,
            externalRtspPort = rtspPort,
            builtinAutoStopOnClose = autoStop,
            autoStartOnBoot = autoBoot,
            externalUsername = extUser,
            externalPassword = extPass,
            autoStealthOnBoot = autoStealthBoot,
            autoSoundHaOnBoot = autoSoundHaBoot,
            autoMotionOnBoot = autoMotionBoot
        )
        return okJson(JSONObject().put("config", updated.toJson()))
    }

    private fun handleRefreshCameras(): Response {
        val res = service.refreshCamerasSync()
        val arr = JSONArray()
        service.getAllCameras().forEach { arr.put(it.toJson()) }
        return okJson(
            JSONObject()
                .put("cameras", arr)
                .put("lastSyncError", service.lastSyncError ?: JSONObject.NULL)
                .put("ok", res.isSuccess)
        )
    }

    private fun handleAddCustomCamera(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val name = body.optString("name", "").trim()
        val rtspUrl = body.optString("rtspUrl", "").trim()
        if (!rtspUrl.startsWith("rtsp://", ignoreCase = true) &&
            !rtspUrl.startsWith("http://", ignoreCase = true) &&
            !rtspUrl.startsWith("https://", ignoreCase = true)
        ) {
            return errorJson(Response.Status.BAD_REQUEST, "请输入有效的 rtsp:// 或 http(s):// 地址")
        }
        service.addOrUpdateCustomCamera(name, rtspUrl)
        return handleStatus()
    }

    private fun handleDeleteCustomCamera(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull()?.trim().orEmpty()
        if (id.isEmpty()) {
            return errorJson(Response.Status.BAD_REQUEST, "缺少 id 参数")
        }
        service.removeCustomCamera(id)
        return handleStatus()
    }

    private fun handleRoiConfig(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val updated = service.updateRoiConfig { cur ->
            RoiConfig(
                enabled = if (body.has("enabled")) body.optBoolean("enabled", cur.enabled) else cur.enabled,
                autoPopupOnMotion = if (body.has("autoPopupOnMotion")) body.optBoolean("autoPopupOnMotion", cur.autoPopupOnMotion) else cur.autoPopupOnMotion,
                popupDurationSec = if (body.has("popupDurationSec")) body.optInt("popupDurationSec", cur.popupDurationSec) else cur.popupDurationSec,
                popupVolume = if (body.has("popupVolume")) body.optInt("popupVolume", cur.popupVolume) else cur.popupVolume,
                pauseTvOnSustainedMotion = if (body.has("pauseTvOnSustainedMotion")) body.optBoolean("pauseTvOnSustainedMotion", cur.pauseTvOnSustainedMotion) else cur.pauseTvOnSustainedMotion,
                pauseTvDurationSec = if (body.has("pauseTvDurationSec")) body.optInt("pauseTvDurationSec", cur.pauseTvDurationSec) else cur.pauseTvDurationSec,
                x = if (body.has("x")) body.optDouble("x", cur.x.toDouble()).toFloat() else cur.x,
                y = if (body.has("y")) body.optDouble("y", cur.y.toDouble()).toFloat() else cur.y,
                w = if (body.has("w")) body.optDouble("w", cur.w.toDouble()).toFloat() else cur.w,
                h = if (body.has("h")) body.optDouble("h", cur.h.toDouble()).toFloat() else cur.h,
                sensitivity = if (body.has("sensitivity")) body.optInt("sensitivity", cur.sensitivity) else cur.sensitivity,
                consecutiveFrames = if (body.has("consecutiveFrames")) body.optInt("consecutiveFrames", cur.consecutiveFrames) else cur.consecutiveFrames,
                cooldownSec = if (body.has("cooldownSec")) body.optInt("cooldownSec", cur.cooldownSec) else cur.cooldownSec,
                alertTitle = if (body.has("alertTitle")) body.optString("alertTitle", cur.alertTitle) else cur.alertTitle,
                alertMessage = if (body.has("alertMessage")) body.optString("alertMessage", cur.alertMessage) else cur.alertMessage,
                soundEnabled = if (body.has("soundEnabled")) body.optBoolean("soundEnabled", cur.soundEnabled) else cur.soundEnabled,
                bannerSec = if (body.has("bannerSec")) body.optInt("bannerSec", cur.bannerSec) else cur.bannerSec
            )
        }
        return okJson(JSONObject().put("roi", updated.roi.toJson()))
    }

    private fun handleAudioMonitorConfig(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val updated = service.updateAudioMonitorConfig { cur ->
            AudioMonitorConfig(
                enabled = if (body.has("enabled")) body.optBoolean("enabled", cur.enabled) else cur.enabled,
                threshold = if (body.has("threshold")) body.optInt("threshold", cur.threshold) else cur.threshold,
                autoPopupOnSound = if (body.has("autoPopupOnSound")) body.optBoolean("autoPopupOnSound", cur.autoPopupOnSound) else cur.autoPopupOnSound,
                popupDurationSec = if (body.has("popupDurationSec")) body.optInt("popupDurationSec", cur.popupDurationSec) else cur.popupDurationSec,
                popupVolume = if (body.has("popupVolume")) body.optInt("popupVolume", cur.popupVolume) else cur.popupVolume,
                cooldownSec = if (body.has("cooldownSec")) body.optInt("cooldownSec", cur.cooldownSec) else cur.cooldownSec,
                alertTitle = if (body.has("alertTitle")) body.optString("alertTitle", cur.alertTitle) else cur.alertTitle,
                alertMessage = if (body.has("alertMessage")) body.optString("alertMessage", cur.alertMessage) else cur.alertMessage,
                soundEnabled = if (body.has("soundEnabled")) body.optBoolean("soundEnabled", cur.soundEnabled) else cur.soundEnabled,
                sustainedSec = if (body.has("sustainedSec")) body.optInt("sustainedSec", cur.sustainedSec) else cur.sustainedSec,
                pauseTvOnSustained = if (body.has("pauseTvOnSustained")) body.optBoolean("pauseTvOnSustained", cur.pauseTvOnSustained) else cur.pauseTvOnSustained,
                zoomOnSustained = if (body.has("zoomOnSustained")) body.optBoolean("zoomOnSustained", cur.zoomOnSustained) else cur.zoomOnSustained,
                zoomSizePercent = if (body.has("zoomSizePercent")) body.optInt("zoomSizePercent", cur.zoomSizePercent) else cur.zoomSizePercent
            )
        }
        return okJson(JSONObject().put("audioMonitor", updated.audioMonitor.toJson()))
    }

    private fun handleAlertWebhook(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val payload = AlertPayload.fromJson(body)
        val res = service.triggerWebhookAlert(payload)
        return when {
            res.isSuccess && res.getOrNull() == false -> okJson(
                JSONObject()
                    .put("triggered", false)
                    .put("ignored", true)
                    .put("reason", "声音/HA 监控开关已关闭，已忽略本次推送")
            )
            res.isSuccess -> okJson(JSONObject().put("triggered", true))
            else -> okJson(
                JSONObject()
                    .put("triggered", true)
                    .put("warning", res.exceptionOrNull()?.message ?: "")
            )
        }
    }

    private fun handleBuiltinInfo(): Response {
        val logs = JSONArray()
        service.builtinGo2Rtc.getLogs().forEach { logs.put(it) }
        val data = JSONObject()
            .put("binaryAvailable", service.builtinGo2Rtc.isBinaryAvailable())
            .put("running", service.builtinGo2Rtc.isRunning())
            .put("webUrl", service.getBuiltinGo2RtcWebUrl())
            .put("yaml", service.builtinGo2Rtc.getConfigYaml())
            .put("logs", logs)
        return okJson(data)
    }

    private fun handleBuiltinControl(session: IHTTPSession): Response {
        val action = readJsonBody(session).optString("action", "").lowercase()
        val result = when (action) {
            "start" -> service.builtinGo2Rtc.start().also { service.builtinGo2Rtc.waitUntilHealthy() }
            "restart" -> service.builtinGo2Rtc.restart().also { service.builtinGo2Rtc.waitUntilHealthy() }
            "stop" -> {
                service.builtinGo2Rtc.stop()
                Result.success(Unit)
            }
            else -> return errorJson(Response.Status.BAD_REQUEST, "未知操作: $action")
        }
        if (action == "start" || action == "restart") {
            service.refreshCamerasSync()
        }
        return if (result.isSuccess) {
            handleBuiltinInfo()
        } else {
            errorJson(Response.Status.BAD_REQUEST, result.exceptionOrNull()?.message ?: "操作失败")
        }
    }

    private fun handleBuiltinSaveConfig(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val yaml = body.optString("yaml", "")
        if (yaml.isBlank()) {
            return errorJson(Response.Status.BAD_REQUEST, "配置内容不能为空")
        }
        service.builtinGo2Rtc.saveConfigYaml(yaml)
        if (body.optBoolean("restart", true)) {
            service.builtinGo2Rtc.restart()
            service.builtinGo2Rtc.waitUntilHealthy()
            service.refreshCamerasSync()
        }
        return handleBuiltinInfo()
    }

    private fun handleBuiltinAddStream(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val name = body.optString("name", "").trim()
        val src = body.optString("src", "").trim()
        if (name.isEmpty() || src.isEmpty()) {
            return errorJson(Response.Status.BAD_REQUEST, "名称与流地址不能为空")
        }
        if (!service.builtinGo2Rtc.isRunning()) {
            service.builtinGo2Rtc.start()
            service.builtinGo2Rtc.waitUntilHealthy()
        }
        val res = Go2RtcClient.putStream(service.getEffectiveGo2RtcBaseUrl(), name, src)
        return if (res.isSuccess) {
            service.refreshCamerasSync()
            handleStatus()
        } else {
            errorJson(Response.Status.BAD_REQUEST, res.exceptionOrNull()?.message ?: "添加失败")
        }
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val raw = readUtf8Body(session).trim()
        if (raw.isEmpty()) return JSONObject()
        return JSONObject(raw)
    }

    private fun readUtf8Body(session: IHTTPSession): String {
        val contentLength = session.headers["content-length"]?.trim()?.toIntOrNull()
        if (contentLength != null && contentLength > 0 && contentLength <= MAX_BODY_BYTES) {
            return readExactUtf8(session.inputStream, contentLength)
        }
        // 兜底：若无 content-length（如分块传输），强制补充 UTF-8 避免 NanoHTTPD 2.3.1 默认 US-ASCII 乱码
        val ct = session.headers["content-type"]
        if (ct == null || !ct.contains("charset", ignoreCase = true)) {
            @Suppress("UNCHECKED_CAST")
            (session.headers as? MutableMap<String, String>)?.put(
                "content-type",
                (ct ?: "application/json") + "; charset=UTF-8"
            )
        }
        val files = HashMap<String, String>()
        session.parseBody(files)
        return files["postData"].orEmpty()
    }

    companion object {
        private const val MAX_BODY_BYTES = 1024 * 1024

        fun readExactUtf8(stream: java.io.InputStream, length: Int): String {
            val buffer = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val read = stream.read(buffer, offset, length - offset)
                if (read <= 0) break
                offset += read
            }
            return String(buffer, 0, offset, Charsets.UTF_8)
        }
    }

    private fun okJson(extra: JSONObject = JSONObject()): Response {
        extra.put("ok", true)
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", extra.toString())
    }

    private fun errorJson(status: Response.Status, message: String): Response {
        val obj = JSONObject().put("ok", false).put("error", message)
        return newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())
    }

    private fun addCors(resp: Response): Response {
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
        resp.addHeader("Access-Control-Allow-Headers", "Content-Type")
        return resp
    }
}
