package com.tvcam.overlay.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.tvcam.overlay.R
import com.tvcam.overlay.model.CameraItem
import com.tvcam.overlay.model.OverlayConfig
import com.tvcam.overlay.model.RoiConfig
import com.tvcam.overlay.motion.AlertSoundPlayer
import com.tvcam.overlay.motion.RoiMotionDetector
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OverlayController(
    private val context: Context,
    private val onStateChange: () -> Unit,
    private val onRoiAlert: (title: String, message: String, changeRatio: Float) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val motionDetector = RoiMotionDetector()

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var textureView: TextureView? = null
    private var tvLoading: TextView? = null
    private var bottomBar: View? = null
    private var tvTitle: TextView? = null
    private var tvStatus: TextView? = null

    private var alertBannerView: View? = null
    private var hideBannerRunnable: Runnable? = null
    private var autoCloseOverlayRunnable: Runnable? = null

    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var surfaceReady = false
    private var reconnectRunnable: Runnable? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    @Volatile
    var currentCamera: CameraItem? = null
        private set

    @Volatile
    var playerStateText: String = "未开启"
        private set

    @Volatile
    var lastMotionRatio: Float = 0f
        private set

    private var currentOverlayConfig: OverlayConfig = OverlayConfig()
    private var currentRoiConfig: RoiConfig = RoiConfig()
    private var openedByAutoAlert = false
    private var forceSoftwareFallback = false
    @Volatile
    private var lastFrameUpdateMs: Long = 0L
    private var playbackStartMs: Long = 0L

    private val motionPollRunnable = object : Runnable {
        override fun run() {
            if (!isShowing) return
            checkPlaybackWatchdog()
            sampleMotionFrame()
            mainHandler.postDelayed(this, MOTION_POLL_INTERVAL_MS)
        }
    }

    fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(context)

    fun show(
        camera: CameraItem,
        overlayConfig: OverlayConfig,
        roiConfig: RoiConfig,
        autoCloseAfterSec: Int? = null
    ): Boolean {
        if (!hasOverlayPermission()) {
            playerStateText = "缺少悬浮窗权限"
            onStateChange()
            return false
        }

        mainHandler.post {
            val wasAlreadyShowing = isShowing
            currentCamera = camera
            currentOverlayConfig = overlayConfig.normalized()
            currentRoiConfig = roiConfig.normalized()
            motionDetector.reset()

            cancelAutoClose()
            if (autoCloseAfterSec != null && !wasAlreadyShowing) {
                openedByAutoAlert = true
                val task = Runnable {
                    if (openedByAutoAlert) {
                        hide()
                    }
                }
                autoCloseOverlayRunnable = task
                mainHandler.postDelayed(task, autoCloseAfterSec * 1000L)
            } else if (autoCloseAfterSec == null) {
                openedByAutoAlert = false
            }

            if (overlayView == null) {
                createOverlayWindow()
            } else {
                applyLayoutParamsInternal()
                applyOverlayUiInternal()
            }

            isShowing = true
            if (surfaceReady) {
                startPlaybackInternal(camera.rtspUrl)
            }
            mainHandler.removeCallbacks(motionPollRunnable)
            mainHandler.postDelayed(motionPollRunnable, MOTION_POLL_INTERVAL_MS)
            onStateChange()
        }
        return true
    }

    fun hide() {
        mainHandler.post {
            cancelAutoClose()
            cancelReconnect()
            mainHandler.removeCallbacks(motionPollRunnable)
            openedByAutoAlert = false
            isShowing = false
            surfaceReady = false
            releasePlayerInternal()
            overlayView?.let { view ->
                try {
                    windowManager.removeViewImmediate(view)
                } catch (_: Exception) {
                }
            }
            overlayView = null
            overlayParams = null
            textureView = null
            tvLoading = null
            bottomBar = null
            tvTitle = null
            tvStatus = null
            playerStateText = "未开启"
            motionDetector.reset()
            onStateChange()
        }
    }

    fun updateOverlayConfig(overlayConfig: OverlayConfig) {
        mainHandler.post {
            val oldHw = currentOverlayConfig.hardwareDecode
            val oldCache = currentOverlayConfig.networkCachingMs
            val oldAudioEnabled = currentOverlayConfig.volume > 0
            currentOverlayConfig = overlayConfig.normalized()
            val newAudioEnabled = currentOverlayConfig.volume > 0
            if (oldHw != currentOverlayConfig.hardwareDecode) {
                forceSoftwareFallback = false
            }
            if (!isShowing || overlayView == null) return@post

            applyLayoutParamsInternal()
            applyOverlayUiInternal()

            if (oldHw != currentOverlayConfig.hardwareDecode ||
                oldCache != currentOverlayConfig.networkCachingMs ||
                oldAudioEnabled != newAudioEnabled
            ) {
                currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
            } else {
                mediaPlayer?.setVolume(currentOverlayConfig.volume)
            }
            onStateChange()
        }
    }

    fun updateRoiConfig(roiConfig: RoiConfig) {
        mainHandler.post {
            currentRoiConfig = roiConfig.normalized()
            motionDetector.reset()
            applyOverlayUiInternal()
        }
    }

    fun reconnect() {
        mainHandler.post {
            if (!isShowing) return@post
            val cam = currentCamera ?: return@post
            if (surfaceReady) {
                startPlaybackInternal(cam.rtspUrl)
            }
        }
    }

    fun showAlertBanner(
        title: String,
        message: String,
        bannerSec: Int = 6,
        playSound: Boolean = true
    ) {
        if (playSound) {
            AlertSoundPlayer.playDingDong()
        }
        if (!hasOverlayPermission()) return

        mainHandler.post {
            hideBannerRunnable?.let { mainHandler.removeCallbacks(it) }
            removeAlertBannerInternal()

            val view = LayoutInflater.from(context).inflate(R.layout.overlay_alert_banner, null)
            view.findViewById<TextView>(R.id.tvAlertTitle).text = title
            view.findViewById<TextView>(R.id.tvAlertMessage).text = message
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            view.findViewById<TextView>(R.id.tvAlertTime).text = timeStr

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = 42
            }

            try {
                windowManager.addView(view, params)
                alertBannerView = view
                val hideTask = Runnable { removeAlertBannerInternal() }
                hideBannerRunnable = hideTask
                mainHandler.postDelayed(hideTask, bannerSec.coerceIn(2, 60) * 1000L)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 从正在渲染的 TextureView 抓取 JPEG 缩略图，供手机端 ROI 框选使用（零 FFmpeg）。
     */
    fun captureSnapshotJpeg(): ByteArray? {
        if (!isShowing) return null
        val latch = CountDownLatch(1)
        var bytes: ByteArray? = null
        mainHandler.post {
            try {
                val tv = textureView
                if (tv != null && tv.isAvailable) {
                    val bmp = tv.getBitmap(640, 360)
                    if (bmp != null) {
                        val out = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                        bmp.recycle()
                        bytes = out.toByteArray()
                    }
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        return bytes
    }

    fun releaseAll() {
        hide()
        mainHandler.post {
            hideBannerRunnable?.let { mainHandler.removeCallbacks(it) }
            removeAlertBannerInternal()
        }
    }

    private fun createOverlayWindow() {
        val view = LayoutInflater.from(context).inflate(R.layout.overlay_camera, null)
        overlayView = view
        textureView = view.findViewById(R.id.cameraTextureView)
        tvLoading = view.findViewById(R.id.tvOverlayLoading)
        bottomBar = view.findViewById(R.id.layoutOverlayBottomBar)
        tvTitle = view.findViewById(R.id.tvOverlayTitle)
        tvStatus = view.findViewById(R.id.tvOverlayStatus)

        val params = buildLayoutParams()
        overlayParams = params
        applyOverlayUiInternal()

        textureView?.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                surfaceReady = true
                currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                try {
                    mediaPlayer?.getVLCVout()?.setWindowSize(width, height)
                } catch (_: Exception) {
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                surfaceReady = false
                releasePlayerInternal()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                lastFrameUpdateMs = System.currentTimeMillis()
            }
        }

        windowManager.addView(view, params)
    }

    private fun startPlaybackInternal(rtspUrl: String) {
        cancelReconnect()
        releasePlayerInternal()

        val tv = textureView ?: return
        if (!tv.isAvailable) return

        val useHw = currentOverlayConfig.hardwareDecode && !forceSoftwareFallback
        val audioEnabled = currentOverlayConfig.volume > 0
        playbackStartMs = System.currentTimeMillis()
        lastFrameUpdateMs = playbackStartMs

        playerStateText = "连接中..."
        updateStatusUiInternal("连接中...", showLoading = true)

        try {
            val options = ArrayList<String>().apply {
                add("--rtsp-tcp")
                add("--network-caching=${currentOverlayConfig.networkCachingMs}")
                add("--live-caching=${currentOverlayConfig.networkCachingMs}")
                add("--clock-jitter=0")
                add("--clock-synchro=0")
                add("--no-stats")
                if (!audioEnabled) {
                    // 静音时不占用音频通道/焦点，避免与电视追剧 App 抢占音频导致画面暂停
                    add("--no-audio")
                }
                if (useHw) {
                    add("--avcodec-hw=any")
                } else {
                    // 强制纯软解，彻底避开电视芯片(MT9653)硬件 MediaCodec 被前景视频 App 抢占
                    add("--avcodec-hw=none")
                    add("--codec=avcodec,all")
                }
            }

            val vlc = LibVLC(context.applicationContext, options)
            val player = MediaPlayer(vlc)
            libVlc = vlc
            mediaPlayer = player

            val vout = player.getVLCVout()
            vout.setVideoView(tv)
            val w = tv.width.takeIf { it > 0 } ?: (overlayParams?.width ?: 480)
            val h = tv.height.takeIf { it > 0 } ?: (overlayParams?.height ?: 270)
            vout.setWindowSize(w, h)
            vout.attachViews()

            player.setEventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.Opening -> {
                        mainHandler.post {
                            playerStateText = "正在打开流..."
                            updateStatusUiInternal("打开中", showLoading = true)
                        }
                    }

                    MediaPlayer.Event.Playing -> {
                        mainHandler.post {
                            if (audioEnabled) {
                                player.setVolume(currentOverlayConfig.volume)
                            }
                            lastFrameUpdateMs = System.currentTimeMillis()
                            playerStateText = "播放中"
                            updateStatusUiInternal(buildPlayingBadge(), showLoading = false)
                            onStateChange()
                        }
                    }

                    MediaPlayer.Event.Paused -> {
                        mainHandler.post {
                            if (isShowing) {
                                // 若被系统/其他视频 App 意外暂停，尝试恢复并必要时降级软解重连
                                try {
                                    player.play()
                                } catch (_: Exception) {
                                    fallbackToSoftwareAndReconnect()
                                }
                            }
                        }
                    }

                    MediaPlayer.Event.EncounteredError,
                    MediaPlayer.Event.EndReached -> {
                        mainHandler.post {
                            if (useHw) {
                                forceSoftwareFallback = true
                                playerStateText = "硬解冲突，切软解重连..."
                            } else {
                                playerStateText = "已断开，3秒后重连"
                            }
                            updateStatusUiInternal("重连中...", showLoading = true)
                            onStateChange()
                            scheduleReconnectInternal()
                        }
                    }
                }
            }

            val media = Media(vlc, Uri.parse(rtspUrl)).apply {
                setHWDecoderEnabled(useHw, false)
                addOption(":rtsp-tcp")
                addOption(":network-caching=${currentOverlayConfig.networkCachingMs}")
                addOption(":live-caching=${currentOverlayConfig.networkCachingMs}")
                if (!audioEnabled) {
                    addOption(":no-audio")
                }
            }
            player.setMedia(media)
            media.release()
            if (audioEnabled) {
                player.setVolume(currentOverlayConfig.volume)
            }
            player.play()
        } catch (e: Exception) {
            playerStateText = "播放失败: ${e.message ?: "未知错误"}"
            updateStatusUiInternal("失败，将重试", showLoading = true)
            scheduleReconnectInternal()
            onStateChange()
        }
    }

    private fun checkPlaybackWatchdog() {
        if (!isShowing || !surfaceReady || reconnectRunnable != null) return
        val now = System.currentTimeMillis()
        // 画面若超过 7 秒无任何新帧渲染（常见于前景 App 抢占硬解或推流中断），自动恢复
        if (playerStateText == "播放中" && lastFrameUpdateMs > 0L && now - lastFrameUpdateMs >= STALL_TIMEOUT_MS) {
            fallbackToSoftwareAndReconnect()
        }
    }

    private fun fallbackToSoftwareAndReconnect() {
        if (!isShowing) return
        if (currentOverlayConfig.hardwareDecode && !forceSoftwareFallback) {
            forceSoftwareFallback = true
            playerStateText = "画面停滞，切软解恢复..."
        } else {
            playerStateText = "画面停滞，重连中..."
        }
        updateStatusUiInternal("恢复中...", showLoading = true)
        onStateChange()
        currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
    }

    private fun releasePlayerInternal() {
        val player = mediaPlayer
        mediaPlayer = null
        val vlc = libVlc
        libVlc = null

        try {
            player?.setEventListener(null)
            if (player?.getVLCVout()?.areViewsAttached() == true) {
                player.getVLCVout().detachViews()
            }
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        try {
            vlc?.release()
        } catch (_: Exception) {
        }
    }

    private fun scheduleReconnectInternal() {
        cancelReconnect()
        if (!isShowing) return
        val task = Runnable {
            if (isShowing && surfaceReady) {
                currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
            }
        }
        reconnectRunnable = task
        mainHandler.postDelayed(task, RECONNECT_DELAY_MS)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun cancelAutoClose() {
        autoCloseOverlayRunnable?.let { mainHandler.removeCallbacks(it) }
        autoCloseOverlayRunnable = null
    }

    private fun sampleMotionFrame() {
        if (!currentRoiConfig.enabled) return
        val tv = textureView ?: return
        if (!tv.isAvailable || playerStateText != "播放中") return

        val bmp = try {
            tv.getBitmap(SAMPLE_W, SAMPLE_H)
        } catch (_: Exception) {
            null
        } ?: return

        val argb = IntArray(SAMPLE_W * SAMPLE_H)
        bmp.getPixels(argb, 0, SAMPLE_W, 0, 0, SAMPLE_W, SAMPLE_H)
        bmp.recycle()

        val gray = RoiMotionDetector.argbToGray(argb)
        val result = motionDetector.analyze(gray, SAMPLE_W, SAMPLE_H, currentRoiConfig)
        lastMotionRatio = result.changeRatio

        if (result.triggered) {
            val camName = currentCamera?.name ?: "摄像头"
            val title = currentRoiConfig.alertTitle
            val message = "[$camName] ${currentRoiConfig.alertMessage}"
            showAlertBanner(
                title = title,
                message = message,
                bannerSec = currentRoiConfig.bannerSec,
                playSound = currentRoiConfig.soundEnabled
            )
            onRoiAlert(title, message, result.changeRatio)
        }
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val (screenW, screenH) = getScreenSize()
        val cfg = currentOverlayConfig
        val width: Int
        val height: Int
        if (cfg.sizePercent >= 100) {
            width = screenW
            height = screenH
        } else {
            width = (screenW * cfg.sizePercent / 100f).toInt().coerceAtLeast(240)
            height = (width * 9f / 16f).toInt().coerceAtMost(screenH)
        }
        val maxX = (screenW - width).coerceAtLeast(0)
        val maxY = (screenH - height).coerceAtLeast(0)

        return WindowManager.LayoutParams(
            width,
            height,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (maxX * cfg.posX).toInt()
            y = (maxY * cfg.posY).toInt()
        }
    }

    private fun applyLayoutParamsInternal() {
        val view = overlayView ?: return
        val params = buildLayoutParams()
        overlayParams = params
        try {
            windowManager.updateViewLayout(view, params)
            mediaPlayer?.getVLCVout()?.setWindowSize(params.width, params.height)
        } catch (_: Exception) {
        }
    }

    private fun applyOverlayUiInternal() {
        tvTitle?.text = currentCamera?.name ?: "摄像头"
        bottomBar?.visibility = if (currentOverlayConfig.showBottomBar) View.VISIBLE else View.GONE
        if (playerStateText == "播放中") {
            tvStatus?.text = buildPlayingBadge()
        }
    }

    private fun updateStatusUiInternal(status: String, showLoading: Boolean) {
        tvStatus?.text = status
        tvLoading?.visibility = if (showLoading) View.VISIBLE else View.GONE
        if (showLoading) {
            tvLoading?.text = "${currentCamera?.name ?: "摄像头"} · $status"
        }
    }

    private fun buildPlayingBadge(): String {
        val muteTag = if (currentOverlayConfig.volume == 0) "静音" else "音量${currentOverlayConfig.volume}%"
        val decTag = if (currentOverlayConfig.hardwareDecode && !forceSoftwareFallback) "硬解" else "软解"
        val roiTag = if (currentRoiConfig.enabled) " · 监测中" else ""
        return "$decTag · $muteTag$roiTag"
    }

    private fun removeAlertBannerInternal() {
        alertBannerView?.let { view ->
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Exception) {
            }
        }
        alertBannerView = null
    }

    @Suppress("DEPRECATION")
    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    @Suppress("DEPRECATION")
    private fun getScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                dm.widthPixels to dm.heightPixels
            } else {
                val pt = Point()
                windowManager.defaultDisplay.getRealSize(pt)
                pt.x.coerceAtLeast(1280) to pt.y.coerceAtLeast(720)
            }
        }
    }

    companion object {
        private const val SAMPLE_W = 160
        private const val SAMPLE_H = 90
        private const val MOTION_POLL_INTERVAL_MS = 1000L
        private const val RECONNECT_DELAY_MS = 3500L
        private const val STALL_TIMEOUT_MS = 7000L
    }
}
