package com.tvcam.overlay.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.tvcam.overlay.R
import com.tvcam.overlay.data.ConfigStore
import com.tvcam.overlay.data.Go2RtcClient
import com.tvcam.overlay.go2rtc.BuiltinGo2RtcManager
import com.tvcam.overlay.model.AlertPayload
import com.tvcam.overlay.model.AlertRecord
import com.tvcam.overlay.model.AppConfig
import com.tvcam.overlay.model.AudioMonitorConfig
import com.tvcam.overlay.model.CameraItem
import com.tvcam.overlay.model.CustomCamera
import com.tvcam.overlay.model.OverlayConfig
import com.tvcam.overlay.model.RoiConfig
import com.tvcam.overlay.model.SourceMode
import com.tvcam.overlay.motion.AudioFallbackPlayer
import com.tvcam.overlay.motion.RtspAudioMonitor
import com.tvcam.overlay.ui.MainActivity
import com.tvcam.overlay.util.NetworkUtils
import com.tvcam.overlay.util.TvPlaybackPauser
import com.tvcam.overlay.web.LocalWebServer
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class OverlayService : Service() {

    lateinit var configStore: ConfigStore
        private set
    lateinit var builtinGo2Rtc: BuiltinGo2RtcManager
        private set
    lateinit var overlayController: OverlayController
        private set
    lateinit var audioMonitor: RtspAudioMonitor
        private set
    private lateinit var audioFallbackPlayer: AudioFallbackPlayer
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var fallbackCheckRunnable: Runnable? = null

    private var webServer: LocalWebServer? = null
    private val ioExecutor = Executors.newCachedThreadPool()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val alertHistory = ArrayDeque<AlertRecord>(MAX_ALERT_HISTORY)
    private var webhookBurstStartMs: Long = 0L
    private var lastWebhookMs: Long = 0L
    private var lastWebhookPauseMs: Long = 0L

    @Volatile
    private var isDestroyed: Boolean = false

    @Volatile
    private var lastScreenOffMs: Long = 0L

    private val autoResumeGen = AtomicInteger(0)
    private var screenReceiverRegistered: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    lastScreenOffMs = System.currentTimeMillis()
                }
                Intent.ACTION_SCREEN_ON -> {
                    val offAt = lastScreenOffMs
                    lastScreenOffMs = 0L
                    if (offAt > 0L && System.currentTimeMillis() - offAt >= MIN_STANDBY_WAKE_MS) {
                        triggerAutoResumeOnBootOrWake()
                    }
                }
            }
        }
    }

    @Volatile
    private var cachedGo2RtcCameras: List<CameraItem> = emptyList()

    @Volatile
    var lastSyncError: String? = null
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        configStore = ConfigStore(this)
        builtinGo2Rtc = BuiltinGo2RtcManager(this)
        overlayController = OverlayController(
            context = this,
            onStateChange = {
                syncAudioMonitorState()
                notifyListeners()
            },
            onRoiAlert = { title, message, _ ->
                recordAlert("roi", title, message)
            },
            onDisableAllMonitoring = {
                disableAllMonitoringAndClose()
            }
        ).apply {
            defaultBannerBgColor = configStore.get().alertBannerBgColor
        }
        audioMonitor = RtspAudioMonitor(
            configProvider = { configStore.get().audioMonitor },
            onSoundAlert = { level -> handleSoundAlert(level) },
            onSustainedSound = { level, sec -> handleSustainedSound(level, sec) }
        )
        audioFallbackPlayer = AudioFallbackPlayer(this)

        startForegroundNotification()
        startWebServer(configStore.get().webPort)
        registerScreenStateReceiver()

        if (configStore.get().sourceMode == SourceMode.BUILTIN_GO2RTC) {
            ioExecutor.execute {
                builtinGo2Rtc.start()
                builtinGo2Rtc.waitUntilHealthy()
                refreshCamerasSync()
                syncAudioMonitorState()
            }
        } else {
            ioExecutor.execute {
                refreshCamerasSync()
                syncAudioMonitorState()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true) {
            triggerAutoResumeOnBootOrWake()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isDestroyed = true
        autoResumeGen.incrementAndGet()
        unregisterScreenStateReceiver()
        instance = null
        try {
            webServer?.stop()
        } catch (_: Exception) {
        }
        cancelAudioFallbackCheck()
        if (::audioFallbackPlayer.isInitialized) audioFallbackPlayer.stop()
        audioMonitor.stop()
        overlayController.releaseAll()
        builtinGo2Rtc.stop()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun addStateListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach { listener ->
            try {
                listener()
            } catch (_: Exception) {
            }
        }
    }

    fun getWebControlUrl(): String {
        val ip = NetworkUtils.getLocalIpAddress() ?: "127.0.0.1"
        return "http://$ip:${configStore.get().webPort}"
    }

    fun getBuiltinGo2RtcWebUrl(): String {
        val ip = NetworkUtils.getLocalIpAddress() ?: "127.0.0.1"
        return "http://$ip:${BuiltinGo2RtcManager.BUILTIN_HTTP_PORT}"
    }

    fun getEffectiveGo2RtcBaseUrl(cfg: AppConfig = configStore.get()): String {
        return when (cfg.sourceMode) {
            SourceMode.EXTERNAL_GO2RTC -> Go2RtcClient.normalizeBaseUrl(cfg.externalGo2RtcUrl)
            SourceMode.BUILTIN_GO2RTC -> BuiltinGo2RtcManager.BUILTIN_BASE_URL
        }
    }

    fun getEffectiveRtspPort(cfg: AppConfig = configStore.get()): Int {
        return when (cfg.sourceMode) {
            SourceMode.EXTERNAL_GO2RTC -> cfg.externalRtspPort
            SourceMode.BUILTIN_GO2RTC -> BuiltinGo2RtcManager.BUILTIN_RTSP_PORT
        }
    }

    fun getAllCameras(): List<CameraItem> {
        val customs = configStore.get().customCameras.map {
            CameraItem(
                id = "custom:${it.id}",
                name = it.name,
                rtspUrl = it.rtspUrl,
                sourceType = "custom"
            )
        }
        return cachedGo2RtcCameras + customs
    }

    fun refreshCamerasAsync(onDone: ((Result<List<CameraItem>>) -> Unit)? = null) {
        ioExecutor.execute {
            val res = refreshCamerasSync()
            onDone?.invoke(res)
        }
    }

    fun refreshCamerasSync(): Result<List<CameraItem>> {
        val cfg = configStore.get()
        if (cfg.sourceMode == SourceMode.EXTERNAL_GO2RTC && cfg.externalGo2RtcUrl.isBlank()) {
            cachedGo2RtcCameras = emptyList()
            lastSyncError = null
            notifyListeners()
            return Result.success(getAllCameras())
        }

        if (cfg.sourceMode == SourceMode.BUILTIN_GO2RTC && !builtinGo2Rtc.isRunning()) {
            val startRes = builtinGo2Rtc.start()
            if (startRes.isFailure) {
                lastSyncError = startRes.exceptionOrNull()?.message
                notifyListeners()
                return Result.failure(startRes.exceptionOrNull()!!)
            }
            builtinGo2Rtc.waitUntilHealthy()
        }

        val baseUrl = getEffectiveGo2RtcBaseUrl(cfg)
        val rtspPort = getEffectiveRtspPort(cfg)
        val result = if (cfg.sourceMode == SourceMode.EXTERNAL_GO2RTC) {
            Go2RtcClient.fetchStreams(
                baseUrl = baseUrl,
                rtspPort = rtspPort,
                username = cfg.externalGo2RtcUsername,
                password = cfg.externalGo2RtcPassword
            )
        } else {
            Go2RtcClient.fetchStreams(baseUrl, rtspPort)
        }
        if (result.isSuccess) {
            cachedGo2RtcCameras = result.getOrDefault(emptyList())
            lastSyncError = null
            if (cfg.audioMonitor.enabled && !audioMonitor.isRunning()) {
                syncAudioMonitorState()
            }
        } else {
            cachedGo2RtcCameras = emptyList()
            lastSyncError = result.exceptionOrNull()?.message ?: "无法连接 go2rtc"
        }
        notifyListeners()
        return Result.success(getAllCameras())
    }

    fun openCameraById(
        cameraId: String? = null,
        autoCloseAfterSec: Int? = null,
        stealth: Boolean = false,
        volumeOverride: Int? = null,
        sizeOverridePercent: Int? = null,
        centerOverride: Boolean = false
    ): Result<CameraItem> {
        val cfg = configStore.get()
        val cameras = getAllCameras()
        val target = when {
            !cameraId.isNullOrBlank() -> findCameraMatch(cameras, cameraId)
            cfg.activeCameraId.isNotBlank() -> findCameraMatch(cameras, cfg.activeCameraId)
            else -> cameras.firstOrNull()
        } ?: return Result.failure(IllegalStateException("没有可用摄像头，请先配置 go2rtc 或自定义 RTSP"))

        if (cfg.sourceMode == SourceMode.BUILTIN_GO2RTC && !builtinGo2Rtc.isRunning()) {
            builtinGo2Rtc.start()
            builtinGo2Rtc.waitUntilHealthy()
        }

        if (autoCloseAfterSec == null) {
            configStore.update { it.copy(activeCameraId = target.id) }
        }
        val ok = overlayController.show(
            camera = target,
            overlayConfig = cfg.overlay,
            roiConfig = cfg.roi,
            autoCloseAfterSec = autoCloseAfterSec,
            stealth = stealth,
            volumeOverride = volumeOverride,
            sizeOverridePercent = sizeOverridePercent,
            centerOverride = centerOverride
        )
        if (!ok) {
            return Result.failure(IllegalStateException("未授予悬浮窗权限，请按界面提示开启"))
        }
        syncAudioMonitorState(target)
        notifyListeners()
        return Result.success(target)
    }

    fun startStealthMonitor(cameraId: String? = null): Result<CameraItem> {
        val cfg = configStore.get()
        // 如果动作监控和声音监控都还没开，点隐身守护时自动帮用户开启“动作监控 + 隐身弹出”
        if (!cfg.roi.enabled && !cfg.audioMonitor.enabled) {
            val updated = configStore.update {
                it.copy(roi = it.roi.copy(enabled = true, autoPopupOnMotion = true).normalized())
            }
            overlayController.updateRoiConfig(updated.roi)
        } else if (cfg.roi.enabled && !cfg.roi.autoPopupOnMotion) {
            val updated = configStore.update {
                it.copy(roi = it.roi.copy(autoPopupOnMotion = true).normalized())
            }
            overlayController.updateRoiConfig(updated.roi)
        }
        val res = openCameraById(cameraId = cameraId, stealth = true)
        syncAudioMonitorState()
        return res
    }

    fun updateAudioMonitorConfig(updater: (AudioMonitorConfig) -> AudioMonitorConfig): AppConfig {
        val updated = configStore.update { it.copy(audioMonitor = updater(it.audioMonitor).normalized()) }
        syncAudioMonitorState()
        notifyListeners()
        return updated
    }

    fun syncAudioMonitorState(preferredCamera: CameraItem? = null) {
        if (!::audioMonitor.isInitialized) return
        val cfg = configStore.get()
        val needMonitor = cfg.audioMonitor.enabled
        val visibleVol = if (overlayController.isShowing && !overlayController.isStealthHidden) {
            overlayController.effectiveVolume()
        } else {
            0
        }
        val needPlayback = visibleVol > 0

        if (!needPlayback) {
            cancelAudioFallbackCheck()
            if (::audioFallbackPlayer.isInitialized) audioFallbackPlayer.stop()
        }

        if (!needMonitor && !needPlayback) {
            audioMonitor.playbackVolumePercent = 0
            audioMonitor.stop()
            return
        }
        val target = preferredCamera
            ?: overlayController.currentCamera
            ?: resolveActiveCamera(cfg)
        if (target == null) {
            audioMonitor.playbackVolumePercent = 0
            audioMonitor.stop()
            cancelAudioFallbackCheck()
            if (::audioFallbackPlayer.isInitialized) audioFallbackPlayer.stop()
            return
        }

        // 若兜底纯音频 LibVLC 已经在播，保持由兜底播放器出声并实时调音量（避免双音回声）
        if (needPlayback && ::audioFallbackPlayer.isInitialized && audioFallbackPlayer.isPlaying()) {
            audioMonitor.playbackVolumePercent = 0
            audioFallbackPlayer.playOrUpdate(target.rtspUrl, visibleVol)
        } else {
            audioMonitor.playbackVolumePercent = visibleVol
        }

        audioMonitor.start(target.rtspUrl)

        // 若需要出声但 1.6 秒后 RtspAudioMonitor 仍未吐出 PCM，则自动切纯音频 LibVLC 兜底（不重连视频）
        if (needPlayback) {
            scheduleAudioFallbackCheck(target.rtspUrl)
        }
    }

    private fun scheduleAudioFallbackCheck(rtspUrl: String) {
        cancelAudioFallbackCheck()
        val task = Runnable {
            val vol = if (overlayController.isShowing && !overlayController.isStealthHidden) {
                overlayController.effectiveVolume()
            } else {
                0
            }
            if (vol <= 0) return@Runnable
            if (!audioMonitor.hasHealthyPcmOutput()) {
                audioMonitor.playbackVolumePercent = 0
                if (::audioFallbackPlayer.isInitialized) {
                    audioFallbackPlayer.playOrUpdate(rtspUrl, vol)
                }
            }
        }
        fallbackCheckRunnable = task
        mainHandler.postDelayed(task, 1600L)
    }

    private fun cancelAudioFallbackCheck() {
        fallbackCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackCheckRunnable = null
    }

    fun triggerSustainedSoundAction(level: Int, durationSec: Int, isTest: Boolean = false): String {
        val cfg = configStore.get()
        val audioCfg = cfg.audioMonitor
        val pauseMsg = if (audioCfg.pauseTvOnSustained) {
            val pauseRes = pauseTvPlayback()
            if (pauseRes.attempted) "已自动暂停电视" else "电视原已暂停(未重复操作)"
        } else {
            "未启用暂停电视"
        }

        val zoomPct = if (audioCfg.zoomOnSustained) audioCfg.zoomSizePercent else null
        val targetMsg = buildString {
            append(if (isTest) "[测试] " else "")
            append("声音持续达 ${durationSec} 秒（响度 $level），")
            if (zoomPct != null) append("已放大窗口至 ${zoomPct}% · ")
            append(pauseMsg)
        }
        val title = if (isTest) "持续叫声联动测试" else "${audioCfg.alertTitle}（持续${durationSec}秒）"
        recordAlert("audio", title, targetMsg)
        if (audioCfg.zoomOnSustained || audioCfg.autoPopupOnSound) {
            openCameraById(
                autoCloseAfterSec = audioCfg.popupDurationSec,
                stealth = false,
                volumeOverride = audioCfg.popupVolume,
                sizeOverridePercent = zoomPct,
                centerOverride = zoomPct != null
            )
        }
        overlayController.showAlertBanner(
            title = title,
            message = targetMsg,
            bannerSec = 8,
            playSound = audioCfg.soundEnabled,
            bgColorHex = cfg.alertBannerBgColor
        )
        notifyListeners()
        return targetMsg
    }

    private fun handleSoundAlert(level: Int) {
        val cfg = configStore.get()
        val audioCfg = cfg.audioMonitor
        if (!audioCfg.enabled) return
        val msg = "${audioCfg.alertMessage}（响度 $level / 阈值 ${audioCfg.threshold}）"
        recordAlert("audio", audioCfg.alertTitle, msg)
        if (audioCfg.autoPopupOnSound) {
            openCameraById(
                autoCloseAfterSec = audioCfg.popupDurationSec,
                stealth = false,
                volumeOverride = audioCfg.popupVolume
            )
        }
        overlayController.showAlertBanner(
            title = audioCfg.alertTitle,
            message = msg,
            bannerSec = 6,
            playSound = audioCfg.soundEnabled,
            bgColorHex = cfg.alertBannerBgColor
        )
        notifyListeners()
    }

    private fun handleSustainedSound(level: Int, durationSec: Int) {
        if (!configStore.get().audioMonitor.enabled) return
        triggerSustainedSoundAction(level, durationSec, isTest = false)
    }

    private fun resolveActiveCamera(cfg: AppConfig): CameraItem? {
        val cameras = getAllCameras()
        return when {
            cfg.activeCameraId.isNotBlank() -> findCameraMatch(cameras, cfg.activeCameraId) ?: cameras.firstOrNull()
            else -> cameras.firstOrNull()
        }
    }

    fun closeOverlay() {
        autoResumeGen.incrementAndGet()
        overlayController.hide()
        syncAudioMonitorState()
        val cfg = configStore.get()
        if (cfg.sourceMode == SourceMode.BUILTIN_GO2RTC && cfg.builtinAutoStopOnClose) {
            ioExecutor.execute { builtinGo2Rtc.stop() }
        }
        notifyListeners()
    }

    /**
     * 报警弹窗「一键关闭监控」：关闭悬浮窗并同时关闭动作监控与声音/HA监控总开关，弹出清晰提示告知后续开启方式。
     */
    fun disableAllMonitoringAndClose() {
        autoResumeGen.incrementAndGet()
        val updated = configStore.update { cfg ->
            cfg.copy(
                roi = cfg.roi.copy(enabled = false).normalized(),
                audioMonitor = cfg.audioMonitor.copy(enabled = false).normalized()
            )
        }
        overlayController.updateRoiConfig(updated.roi)
        closeOverlay()
        syncAudioMonitorState()
        overlayController.showAlertBanner(
            title = "已关闭悬浮窗与监控提醒",
            message = "动作监控与声音/HA推送均已关闭，后续需要请在手机网页端或电视「电视小窗」App 中重新开启",
            bannerSec = 6,
            playSound = false,
            bgColorHex = "#E61E293B"
        )
        notifyListeners()
    }

    fun updateOverlayConfig(updater: (OverlayConfig) -> OverlayConfig): AppConfig {
        val updated = configStore.update { it.copy(overlay = updater(it.overlay).normalized()) }
        overlayController.updateOverlayConfig(updated.overlay)
        notifyListeners()
        return updated
    }

    fun updateRoiConfig(updater: (RoiConfig) -> RoiConfig): AppConfig {
        val updated = configStore.update { it.copy(roi = updater(it.roi).normalized()) }
        overlayController.updateRoiConfig(updated.roi)
        if (updated.roi.enabled && updated.roi.autoPopupOnMotion && !overlayController.isShowing) {
            openCameraById(stealth = true)
        }
        notifyListeners()
        return updated
    }

    fun updateWebhookSettings(
        webhookAutoOpen: Boolean?,
        webhookDurationSec: Int?,
        webhookVolume: Int?
    ): AppConfig {
        val updated = configStore.update { cfg ->
            cfg.copy(
                webhookAutoOpen = webhookAutoOpen ?: cfg.webhookAutoOpen,
                webhookDurationSec = webhookDurationSec?.coerceIn(5, 600) ?: cfg.webhookDurationSec,
                webhookVolume = webhookVolume?.coerceIn(0, 150) ?: cfg.webhookVolume
            )
        }
        notifyListeners()
        return updated
    }

    fun updateAppearanceSettings(
        uiTheme: String?,
        alertBannerBgColor: String?
    ): AppConfig {
        val updated = configStore.update { cfg ->
            cfg.copy(
                uiTheme = if (uiTheme != null) AppConfig.normalizeTheme(uiTheme) else cfg.uiTheme,
                alertBannerBgColor = if (alertBannerBgColor != null) {
                    AppConfig.normalizeHexColor(alertBannerBgColor, cfg.alertBannerBgColor)
                } else {
                    cfg.alertBannerBgColor
                }
            )
        }
        overlayController.defaultBannerBgColor = updated.alertBannerBgColor
        notifyListeners()
        return updated
    }

    fun updateSourceSettings(
        mode: SourceMode,
        externalUrl: String?,
        externalRtspPort: Int?,
        builtinAutoStopOnClose: Boolean?,
        autoStartOnBoot: Boolean?,
        externalUsername: String? = null,
        externalPassword: String? = null,
        autoStealthOnBoot: Boolean? = null,
        autoSoundHaOnBoot: Boolean? = null,
        autoMotionOnBoot: Boolean? = null
    ): AppConfig {
        val updated = configStore.update { cfg ->
            cfg.copy(
                sourceMode = mode,
                externalGo2RtcUrl = externalUrl?.trim() ?: cfg.externalGo2RtcUrl,
                externalGo2RtcUsername = externalUsername?.trim() ?: cfg.externalGo2RtcUsername,
                externalGo2RtcPassword = externalPassword ?: cfg.externalGo2RtcPassword,
                externalRtspPort = externalRtspPort?.coerceIn(1, 65535) ?: cfg.externalRtspPort,
                builtinAutoStopOnClose = builtinAutoStopOnClose ?: cfg.builtinAutoStopOnClose,
                autoStartOnBoot = autoStartOnBoot ?: cfg.autoStartOnBoot,
                autoStealthOnBoot = autoStealthOnBoot ?: cfg.autoStealthOnBoot,
                autoSoundHaOnBoot = autoSoundHaOnBoot ?: cfg.autoSoundHaOnBoot,
                autoMotionOnBoot = autoMotionOnBoot ?: cfg.autoMotionOnBoot
            )
        }
        ioExecutor.execute {
            if (updated.sourceMode == SourceMode.BUILTIN_GO2RTC) {
                builtinGo2Rtc.start()
                builtinGo2Rtc.waitUntilHealthy()
            } else {
                builtinGo2Rtc.stop()
            }
            refreshCamerasSync()
        }
        notifyListeners()
        return updated
    }

    fun addOrUpdateCustomCamera(name: String, rtspUrl: String): AppConfig {
        val cleanUrl = rtspUrl.trim()
        val cleanName = name.trim().ifEmpty { "自定义摄像头" }
        val id = System.currentTimeMillis().toString()
        val updated = configStore.update { cfg ->
            cfg.copy(customCameras = cfg.customCameras + CustomCamera(id, cleanName, cleanUrl))
        }
        notifyListeners()
        return updated
    }

    fun removeCustomCamera(customId: String): AppConfig {
        val cleanId = customId.removePrefix("custom:")
        val updated = configStore.update { cfg ->
            cfg.copy(customCameras = cfg.customCameras.filterNot { it.id == cleanId })
        }
        notifyListeners()
        return updated
    }

    fun pauseTvPlayback(): TvPlaybackPauser.PauseResult {
        val selfAudio = overlayController.isShowing && overlayController.effectiveVolume() > 0
        return TvPlaybackPauser.pauseIfPlaying(this, selfAudio)
    }

    /**
     * 处理 HA / 外部 Webhook 报警推送。
     * 与「声音监控」共用总开关（cfg.audioMonitor.enabled）：开关关闭时直接拦截，不弹横幅、不出声、不弹窗口、不暂停电视。
     * 返回 Result.success(true) 表示已触发，Result.success(false) 表示被总开关拦截。
     */
    fun triggerWebhookAlert(payload: AlertPayload): Result<Boolean> {
        val cfg = configStore.get()
        if (!payload.force && !cfg.audioMonitor.enabled) {
            return Result.success(false)
        }
        recordAlert("webhook", payload.title, payload.message)
        overlayController.showAlertBanner(
            title = payload.title,
            message = payload.message,
            bannerSec = payload.bannerSec,
            playSound = payload.sound,
            bgColorHex = payload.bgColor ?: cfg.alertBannerBgColor
        )

        // 若推送显式要求暂停，或开启了“持续N秒自动暂停”且短时间内持续收到推送达到阈值，则暂停电视（已暂停会跳过）
        val now = System.currentTimeMillis()
        if (payload.pauseTv) {
            pauseTvPlayback()
            lastWebhookPauseMs = now
        } else if (cfg.roi.pauseTvOnSustainedMotion) {
            if (webhookBurstStartMs == 0L || now - lastWebhookMs > 10_000L) {
                webhookBurstStartMs = now
            }
            lastWebhookMs = now
            if (now - webhookBurstStartMs >= cfg.roi.pauseTvDurationSec * 1000L &&
                now - lastWebhookPauseMs >= 20_000L
            ) {
                pauseTvPlayback()
                lastWebhookPauseMs = now
                webhookBurstStartMs = 0L
            }
        }

        val shouldAutoOpen = payload.autoOpenOverlay ?: cfg.webhookAutoOpen
        if (shouldAutoOpen) {
            val durationSec = payload.durationSec ?: cfg.webhookDurationSec
            val popupVolume = payload.volume ?: cfg.webhookVolume
            val streamKey = payload.stream
            val openRes = if (!streamKey.isNullOrBlank() && streamKey.startsWith("rtsp://", ignoreCase = true)) {
                val adHoc = CameraItem(
                    id = "adhoc",
                    name = payload.title,
                    rtspUrl = streamKey,
                    sourceType = "custom"
                )
                val ok = overlayController.show(
                    camera = adHoc,
                    overlayConfig = cfg.overlay,
                    roiConfig = cfg.roi,
                    autoCloseAfterSec = durationSec,
                    stealth = false,
                    volumeOverride = popupVolume
                )
                if (ok) Result.success(adHoc) else Result.failure(IllegalStateException("无悬浮窗权限"))
            } else {
                openCameraById(
                    cameraId = streamKey,
                    autoCloseAfterSec = durationSec,
                    stealth = false,
                    volumeOverride = popupVolume
                )
            }
            if (openRes.isFailure) {
                return Result.failure(openRes.exceptionOrNull()!!)
            }
        }
        notifyListeners()
        return Result.success(true)
    }

    fun getAlertHistory(): List<AlertRecord> {
        synchronized(alertHistory) {
            return alertHistory.toList()
        }
    }

    private fun recordAlert(source: String, title: String, message: String) {
        synchronized(alertHistory) {
            if (alertHistory.size >= MAX_ALERT_HISTORY) {
                alertHistory.removeLast()
            }
            alertHistory.addFirst(AlertRecord(System.currentTimeMillis(), source, title, message))
        }
        notifyListeners()
    }

    private fun findCameraMatch(cameras: List<CameraItem>, key: String): CameraItem? {
        return cameras.firstOrNull { it.id == key }
            ?: cameras.firstOrNull { it.name.equals(key, ignoreCase = true) }
            ?: cameras.firstOrNull { it.id.equals("go2rtc:$key", ignoreCase = true) }
    }

    private fun startWebServer(port: Int) {
        try {
            webServer?.stop()
            webServer = LocalWebServer(this, port).apply {
                start(5000, false)
            }
        } catch (_: Exception) {
        }
    }

    private fun startForegroundNotification() {
        val channelId = "tv_cam_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                channelId,
                getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }

        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, pendingFlags)

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.service_notification_title))
            .setContentText("手机访问 ${getWebControlUrl()} 控制悬浮窗")
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun registerScreenStateReceiver() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(this, screenStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        } finally {
            screenReceiverRegistered = false
        }
    }

    /**
     * 冷开机或待机息屏 ≥ 10 秒后重新亮屏时，按用户配置自动恢复隐身守护、声音/HA监控、动作监控。
     * 开机初期电视网络往往尚未就绪，因此后台带退避重试拉取摄像头列表，一旦就绪立即启动并退出。
     */
    private fun triggerAutoResumeOnBootOrWake() {
        val initialCfg = configStore.get()
        if (!initialCfg.autoStealthOnBoot && !initialCfg.autoSoundHaOnBoot && !initialCfg.autoMotionOnBoot) {
            return
        }
        val updated = configStore.update { cfg ->
            cfg.copy(
                audioMonitor = if (cfg.autoSoundHaOnBoot) cfg.audioMonitor.copy(enabled = true).normalized() else cfg.audioMonitor,
                roi = if (cfg.autoMotionOnBoot) cfg.roi.copy(enabled = true).normalized() else cfg.roi
            )
        }
        overlayController.updateRoiConfig(updated.roi)
        notifyListeners()

        val gen = autoResumeGen.incrementAndGet()
        ioExecutor.execute {
            val retryDelaysMs = longArrayOf(0L, 3_000L, 5_000L, 8_000L, 12_000L, 15_000L)
            for (delayMs in retryDelaysMs) {
                if (delayMs > 0L) {
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                }
                if (isDestroyed || gen != autoResumeGen.get()) return@execute

                val curCfg = configStore.get()
                if (curCfg.sourceMode == SourceMode.BUILTIN_GO2RTC && !builtinGo2Rtc.isRunning()) {
                    builtinGo2Rtc.start()
                    builtinGo2Rtc.waitUntilHealthy()
                }
                refreshCamerasSync()
                if (isDestroyed || gen != autoResumeGen.get()) return@execute

                if (getAllCameras().isNotEmpty()) {
                    val latestCfg = configStore.get()
                    if (latestCfg.audioMonitor.enabled) {
                        syncAudioMonitorState()
                    }
                    if (latestCfg.autoStealthOnBoot && !overlayController.isShowing) {
                        openCameraById(stealth = true)
                    }
                    notifyListeners()
                    return@execute
                }
            }
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val MAX_ALERT_HISTORY = 30
        private const val EXTRA_FROM_BOOT = "extra_from_boot"
        private const val MIN_STANDBY_WAKE_MS = 10_000L

        @Volatile
        var instance: OverlayService? = null
            private set

        fun start(context: Context, fromBoot: Boolean = false) {
            val intent = Intent(context.applicationContext, OverlayService::class.java).apply {
                if (fromBoot) putExtra(EXTRA_FROM_BOOT, true)
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }
    }
}
