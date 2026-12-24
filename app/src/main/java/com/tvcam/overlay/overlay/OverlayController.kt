package com.tvcam.overlay.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.tvcam.overlay.R
import com.tvcam.overlay.model.AppConfig
import com.tvcam.overlay.model.CameraItem
import com.tvcam.overlay.model.OverlayConfig
import com.tvcam.overlay.model.RoiConfig
import com.tvcam.overlay.motion.AlertSoundPlayer
import com.tvcam.overlay.motion.RoiMotionDetector
import com.tvcam.overlay.util.TvPlaybackPauser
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
    private var surfaceView: SurfaceView? = null
    private var activeUsingSurfaceView = false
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

    /**
     * 当前是否处于“隐身守望中”（后台软解持续做画面变动检测，但屏幕完全透明隐藏且静音）。
     */
    @Volatile
    var isStealthHidden: Boolean = false
        private set

    /**
     * 是否开启了“隐身守望模式”（自动弹出倒计时结束后退回隐身，而不是彻底关闭监测）。
     */
    @Volatile
    var stealthMonitorMode: Boolean = false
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
    @Volatile
    var defaultBannerBgColor: String = AppConfig.DEFAULT_ALERT_BG_COLOR
    private var openedByAutoAlert = false
    private var activeVolumeOverride: Int? = null
    private var activeSizeOverridePercent: Int? = null
    private var activeCenterOverride: Boolean = false
    private var forceSoftwareFallback = false
    @Volatile
    private var lastFrameUpdateMs: Long = 0L
    @Volatile
    private var renderedFrames: Long = 0L
    @Volatile
    private var lastVoutCount: Int = 0
    @Volatile
    private var lastVlcEvent: String = "init"
    private var playbackStartMs: Long = 0L
    private var sustainedMotionStartMs: Long = 0L
    private var lastMotionActiveMs: Long = 0L
    private var lastAutoPauseTvMs: Long = 0L

    fun getDebugInfo(): String {
        val render = if (activeUsingSurfaceView) "SurfaceView" else "TextureView"
        val dec = if (currentOverlayConfig.hardwareDecode && !forceSoftwareFallback) "硬解" else "软解"
        return "$render / $dec | vout=$lastVoutCount | frames=$renderedFrames | event=$lastVlcEvent"
    }

    fun effectiveVolume(): Int {
        if (isStealthHidden) return 0
        return (activeVolumeOverride ?: currentOverlayConfig.volume).coerceIn(0, 150)
    }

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
        autoCloseAfterSec: Int? = null,
        stealth: Boolean = false,
        volumeOverride: Int? = null,
        sizeOverridePercent: Int? = null,
        centerOverride: Boolean = false
    ): Boolean {
        if (!hasOverlayPermission()) {
            playerStateText = "缺少悬浮窗权限"
            onStateChange()
            return false
        }

        mainHandler.post {
            val wasAlreadyShowing = isShowing
            val prevCameraUrl = currentCamera?.rtspUrl
            val prevAudioEnabled = effectiveVolume() > 0

            currentCamera = camera
            currentOverlayConfig = overlayConfig.normalized()
            currentRoiConfig = roiConfig.normalized()
            if (prevCameraUrl != camera.rtspUrl) {
                motionDetector.reset()
            }

            cancelAutoClose()
            when {
                stealth -> {
                    // 进入隐身守望：移出屏幕外 + 窗口级全透明 + 静音，有画面变动/声音才弹出
                    stealthMonitorMode = true
                    isStealthHidden = true
                    openedByAutoAlert = false
                    activeVolumeOverride = null
                    activeSizeOverridePercent = null
                    activeCenterOverride = false
                }

                autoCloseAfterSec != null -> {
                    // 推送/动作/声音自动弹出：
                    // - 若原本关闭：定时关闭
                    // - 若原本隐身守望：定时退回彻底不可见的隐身
                    // - 若原本手动开着：若带了临时放大/音量覆盖，到期仅恢复原尺寸音量，不误关窗口
                    val wasVisibleManual = wasAlreadyShowing && !isStealthHidden && !openedByAutoAlert && !stealthMonitorMode
                    isStealthHidden = false
                    if (volumeOverride != null) {
                        activeVolumeOverride = volumeOverride.coerceIn(0, 150)
                    }
                    if (sizeOverridePercent != null) {
                        activeSizeOverridePercent = sizeOverridePercent.coerceIn(40, 100)
                        activeCenterOverride = centerOverride
                    }
                    if (!wasVisibleManual) {
                        if (!stealthMonitorMode) {
                            openedByAutoAlert = true
                        }
                        scheduleAutoReturnOrClose(autoCloseAfterSec)
                    } else if (sizeOverridePercent != null || volumeOverride != null) {
                        // 手动开着的小窗遇到“娃叫5秒放大80%”：到期只恢复原始小窗尺寸与音量，保持常驻不关
                        scheduleRestoreManualOverrides(autoCloseAfterSec)
                    }
                }

                else -> {
                    // 用户主动点「正常显示」：无论当前是关闭还是隐身守护，直接切为可见常驻小窗
                    stealthMonitorMode = false
                    isStealthHidden = false
                    openedByAutoAlert = false
                    activeVolumeOverride = null
                    activeSizeOverridePercent = null
                    activeCenterOverride = false
                }
            }

            val newAudioEnabled = effectiveVolume() > 0
            val wantSurface = currentOverlayConfig.useSurfaceView && !isStealthHidden

            if (overlayView == null) {
                createOverlayWindow()
            } else if (wantSurface != activeUsingSurfaceView) {
                recreateOverlayWindowInternal()
            } else {
                applyLayoutParamsInternal()
                applyOverlayUiInternal()
            }

            isShowing = true
            val needRestartStream = !wasAlreadyShowing ||
                prevCameraUrl != camera.rtspUrl ||
                prevAudioEnabled != newAudioEnabled
            if (surfaceReady && needRestartStream) {
                startPlaybackInternal(camera.rtspUrl)
            } else if (surfaceReady && newAudioEnabled) {
                mediaPlayer?.setVolume(effectiveVolume())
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
            stealthMonitorMode = false
            isStealthHidden = false
            activeVolumeOverride = null
            activeSizeOverridePercent = null
            activeCenterOverride = false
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
            surfaceView = null
            activeUsingSurfaceView = false
            tvLoading = null
            bottomBar = null
            tvTitle = null
            tvStatus = null
            playerStateText = "未开启"
            motionDetector.reset()
            sustainedMotionStartMs = 0L
            lastMotionActiveMs = 0L
            onStateChange()
        }
    }

    fun updateOverlayConfig(overlayConfig: OverlayConfig) {
        mainHandler.post {
            val oldHw = currentOverlayConfig.hardwareDecode
            val oldSurface = currentOverlayConfig.useSurfaceView
            val oldCache = currentOverlayConfig.networkCachingMs
            val oldAudioEnabled = effectiveVolume() > 0
            val oldVolume = currentOverlayConfig.volume
            val oldSize = currentOverlayConfig.sizePercent
            currentOverlayConfig = overlayConfig.normalized()
            if (oldVolume != currentOverlayConfig.volume) {
                activeVolumeOverride = null
            }
            if (oldSize != currentOverlayConfig.sizePercent) {
                activeSizeOverridePercent = null
                activeCenterOverride = false
            }
            val newAudioEnabled = effectiveVolume() > 0
            if (oldHw != currentOverlayConfig.hardwareDecode) {
                forceSoftwareFallback = false
            }
            if (!isShowing || overlayView == null) return@post

            if (oldSurface != currentOverlayConfig.useSurfaceView && !isStealthHidden) {
                // 切换 SurfaceView / TextureView 需要重建悬浮窗承载视图
                recreateOverlayWindowInternal()
                return@post
            }

            applyLayoutParamsInternal()
            applyOverlayUiInternal()

            if (oldHw != currentOverlayConfig.hardwareDecode ||
                oldCache != currentOverlayConfig.networkCachingMs ||
                oldAudioEnabled != newAudioEnabled
            ) {
                currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
            } else if (newAudioEnabled) {
                mediaPlayer?.setVolume(effectiveVolume())
            }
            onStateChange()
        }
    }

    fun updateRoiConfig(roiConfig: RoiConfig) {
        mainHandler.post {
            currentRoiConfig = roiConfig.normalized()
            motionDetector.reset()
            if (!currentRoiConfig.enabled || !currentRoiConfig.autoPopupOnMotion) {
                if (stealthMonitorMode && isStealthHidden) {
                    // 关掉隐身守望开关时直接退出隐身释放资源
                    hide()
                    return@post
                }
                stealthMonitorMode = false
            }
            applyOverlayUiInternal()
            onStateChange()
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
        playSound: Boolean = true,
        bgColorHex: String? = null
    ) {
        if (playSound) {
            AlertSoundPlayer.playDingDong()
        }
        if (!hasOverlayPermission()) return

        mainHandler.post {
            hideBannerRunnable?.let { mainHandler.removeCallbacks(it) }
            removeAlertBannerInternal()

            val view = LayoutInflater.from(context).inflate(R.layout.overlay_alert_banner, null)
            val tvTitleView = view.findViewById<TextView>(R.id.tvAlertTitle)
            val tvMessageView = view.findViewById<TextView>(R.id.tvAlertMessage)
            val tvTimeView = view.findViewById<TextView>(R.id.tvAlertTime)
            tvTitleView.text = title
            tvMessageView.text = message
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            tvTimeView.text = timeStr

            // 动态应用自定义背景色，并根据亮度自适应文字对比色
            val resolvedHex = AppConfig.normalizeHexColor(bgColorHex ?: defaultBannerBgColor)
            val bgColorInt = try {
                Color.parseColor(resolvedHex)
            } catch (_: Exception) {
                Color.parseColor(AppConfig.DEFAULT_ALERT_BG_COLOR)
            }
            val luminance = (0.299 * Color.red(bgColorInt) + 0.587 * Color.green(bgColorInt) + 0.114 * Color.blue(bgColorInt)) / 255.0
            val isLightBg = luminance > 0.65
            val density = context.resources.displayMetrics.density
            val bgDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(bgColorInt)
                val strokeColor = if (isLightBg) Color.argb(90, 15, 23, 42) else Color.argb(110, 255, 255, 255)
                setStroke((1.5f * density).toInt().coerceAtLeast(1), strokeColor)
            }
            view.background = bgDrawable
            if (isLightBg) {
                tvTitleView.setTextColor(Color.parseColor("#0F172A"))
                tvMessageView.setTextColor(Color.parseColor("#1E293B"))
                tvTimeView.setTextColor(Color.parseColor("#475569"))
            } else {
                tvTitleView.setTextColor(Color.WHITE)
                tvMessageView.setTextColor(Color.parseColor("#F8FAFC"))
                tvTimeView.setTextColor(Color.parseColor("#E2E8F0"))
            }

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

    private fun recreateOverlayWindowInternal() {
        cancelReconnect()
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
        surfaceView = null
        createOverlayWindow()
        onStateChange()
    }

    private fun createOverlayWindow() {
        val view = LayoutInflater.from(context).inflate(R.layout.overlay_camera, null)
        overlayView = view
        textureView = view.findViewById(R.id.cameraTextureView)
        surfaceView = view.findViewById(R.id.cameraSurfaceView)
        tvLoading = view.findViewById(R.id.tvOverlayLoading)
        bottomBar = view.findViewById(R.id.layoutOverlayBottomBar)
        tvTitle = view.findViewById(R.id.tvOverlayTitle)
        tvStatus = view.findViewById(R.id.tvOverlayStatus)

        // 隐身守望必须走 TextureView 才能做 ROI 截帧；普通显示时按用户渲染设置
        activeUsingSurfaceView = currentOverlayConfig.useSurfaceView && !isStealthHidden

        val params = buildLayoutParams()
        overlayParams = params
        applyOverlayUiInternal()

        if (activeUsingSurfaceView) {
            textureView?.visibility = View.GONE
            val sv = surfaceView!!
            sv.visibility = View.VISIBLE
            sv.setZOrderMediaOverlay(true)
            sv.holder.setFormat(PixelFormat.OPAQUE)
            sv.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceReady = true
                    currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    try {
                        mediaPlayer?.getVLCVout()?.setWindowSize(width, height)
                    } catch (_: Exception) {
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = false
                    releasePlayerInternal()
                }
            })
        } else {
            surfaceView?.visibility = View.GONE
            val tv = textureView!!
            tv.visibility = View.VISIBLE
            tv.isOpaque = !isStealthHidden
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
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
                    renderedFrames++
                }
            }
        }

        windowManager.addView(view, params)
    }

    private fun startPlaybackInternal(rtspUrl: String) {
        cancelReconnect()
        releasePlayerInternal()

        val useSurface = activeUsingSurfaceView
        val sv = surfaceView
        val tv = textureView
        if (useSurface) {
            if (sv == null || !surfaceReady) return
        } else {
            if (tv == null || !tv.isAvailable) return
        }

        val useHw = currentOverlayConfig.hardwareDecode && !forceSoftwareFallback
        val targetVolume = effectiveVolume()
        val audioEnabled = targetVolume > 0
        playbackStartMs = System.currentTimeMillis()
        lastFrameUpdateMs = playbackStartMs
        renderedFrames = 0L
        lastVoutCount = 0
        lastVlcEvent = "starting(hw=$useHw,surface=$useSurface,audio=$audioEnabled)"

        playerStateText = "连接中..."
        updateStatusUiInternal("连接中...", showLoading = true)

        try {
            // 注意：不要传 --codec=avcodec,all，否则会破坏 LibVLC Android 模块链导致画面透明/无帧
            val options = ArrayList<String>().apply {
                add("--rtsp-tcp")
                add("--network-caching=${currentOverlayConfig.networkCachingMs}")
                add("--live-caching=${currentOverlayConfig.networkCachingMs}")
                add("--no-stats")
                if (!audioEnabled) {
                    add("--no-audio")
                }
                if (!useHw) {
                    add("--avcodec-hw=none")
                }
            }

            val vlc = LibVLC(context.applicationContext, options)
            val player = MediaPlayer(vlc)
            libVlc = vlc
            mediaPlayer = player

            val vout = player.getVLCVout()
            if (useSurface && sv != null) {
                vout.setVideoView(sv)
            } else if (tv != null) {
                vout.setVideoView(tv)
            }
            val viewW = if (useSurface) sv?.width ?: 0 else tv?.width ?: 0
            val viewH = if (useSurface) sv?.height ?: 0 else tv?.height ?: 0
            val w = viewW.takeIf { it > 0 } ?: (overlayParams?.width ?: 480)
            val h = viewH.takeIf { it > 0 } ?: (overlayParams?.height ?: 270)
            vout.setWindowSize(w, h)
            vout.attachViews()

            player.setEventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.Opening -> {
                        mainHandler.post {
                            lastVlcEvent = "Opening"
                            playerStateText = "正在打开流..."
                            updateStatusUiInternal("打开中", showLoading = true)
                        }
                    }

                    MediaPlayer.Event.Vout -> {
                        mainHandler.post {
                            lastVoutCount = event.voutCount
                            lastVlcEvent = "Vout(${event.voutCount})"
                            onStateChange()
                        }
                    }

                    MediaPlayer.Event.Playing -> {
                        mainHandler.post {
                            lastVlcEvent = "Playing"
                            val vol = effectiveVolume()
                            if (audioEnabled && vol > 0) {
                                player.setVolume(vol)
                            }
                            lastFrameUpdateMs = System.currentTimeMillis()
                            playerStateText = if (isStealthHidden) "静默守望中" else "播放中"
                            updateStatusUiInternal(buildPlayingBadge(), showLoading = false)
                            onStateChange()
                        }
                    }

                    MediaPlayer.Event.Paused -> {
                        mainHandler.post {
                            lastVlcEvent = "Paused"
                            if (isShowing) {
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
                            lastVlcEvent = if (event.type == MediaPlayer.Event.EncounteredError) "Error" else "EndReached"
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
            if (audioEnabled && targetVolume > 0) {
                player.setVolume(targetVolume)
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
        // SurfaceView 不回调 onSurfaceTextureUpdated，因此仅对 TextureView 执行停帧超时看门狗
        if (activeUsingSurfaceView) return
        val now = System.currentTimeMillis()
        val isPlaying = playerStateText == "播放中" || playerStateText == "静默守望中"
        if (isPlaying && lastFrameUpdateMs > 0L && now - lastFrameUpdateMs >= STALL_TIMEOUT_MS) {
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
        val isPlaying = playerStateText == "播放中" || playerStateText == "静默守望中"
        if (!tv.isAvailable || !isPlaying) return

        val bmp = try {
            tv.getBitmap(SAMPLE_W, SAMPLE_H)
        } catch (_: Exception) {
            null
        } ?: return

        val argb = IntArray(SAMPLE_W * SAMPLE_H)
        bmp.getPixels(argb, 0, SAMPLE_W, 0, 0, SAMPLE_W, SAMPLE_H)
        bmp.recycle()

        val gray = RoiMotionDetector.argbToGray(argb)
        val now = System.currentTimeMillis()
        val result = motionDetector.analyze(gray, SAMPLE_W, SAMPLE_H, currentRoiConfig, now)
        lastMotionRatio = result.changeRatio

        // 持续动作 N 秒（默认 5 秒）自动暂停电视播放；若电视已暂停则跳过
        if (currentRoiConfig.pauseTvOnSustainedMotion) {
            if (result.isAboveThreshold) {
                if (sustainedMotionStartMs == 0L) {
                    sustainedMotionStartMs = now
                }
                lastMotionActiveMs = now
                val requiredMs = currentRoiConfig.pauseTvDurationSec * 1000L
                if (now - sustainedMotionStartMs >= requiredMs && now - lastAutoPauseTvMs >= AUTO_PAUSE_COOLDOWN_MS) {
                    lastAutoPauseTvMs = now
                    sustainedMotionStartMs = 0L
                    val pauseRes = TvPlaybackPauser.pauseIfPlaying(context, effectiveVolume() > 0)
                    if (pauseRes.attempted) {
                        val camName = currentCamera?.name ?: "摄像头"
                        val title = "已自动暂停电视"
                        val msg = "[$camName] 画面持续变动已达 ${currentRoiConfig.pauseTvDurationSec} 秒"
                        showAlertBanner(
                            title = title,
                            message = msg,
                            bannerSec = currentRoiConfig.bannerSec,
                            playSound = false
                        )
                        onRoiAlert(title, msg, result.changeRatio)
                    }
                }
            } else if (sustainedMotionStartMs != 0L && now - lastMotionActiveMs > SUSTAINED_GAP_TOLERANCE_MS) {
                sustainedMotionStartMs = 0L
            }
        } else {
            sustainedMotionStartMs = 0L
        }

        if (result.triggered) {
            val camName = currentCamera?.name ?: "摄像头"
            val title = currentRoiConfig.alertTitle
            val message = "[$camName] ${currentRoiConfig.alertMessage}"

            // 若开启了“仅变动才弹出”隐身守望，立刻秒弹恢复可见并按配置出声，静止后自动回隐身
            if (currentRoiConfig.autoPopupOnMotion && stealthMonitorMode) {
                revealFromStealthForMotion()
            }

            showAlertBanner(
                title = title,
                message = message,
                bannerSec = currentRoiConfig.bannerSec,
                playSound = currentRoiConfig.soundEnabled
            )
            onRoiAlert(title, message, result.changeRatio)
        }
    }

    private fun revealFromStealthForMotion() {
        val wasHidden = isStealthHidden
        val prevAudioEnabled = effectiveVolume() > 0
        isStealthHidden = false
        val popupVol = currentRoiConfig.popupVolume.coerceIn(0, 150)
        activeVolumeOverride = popupVol
        playerStateText = "播放中"

        if (wasHidden) {
            applyLayoutParamsInternal()
            applyOverlayUiInternal()
        }
        val newAudioEnabled = effectiveVolume() > 0
        if (prevAudioEnabled != newAudioEnabled && surfaceReady) {
            // 隐身期 --no-audio 切到有声播报：先立即可见画面，再无缝重连带音轨
            currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
        } else if (newAudioEnabled) {
            mediaPlayer?.setVolume(effectiveVolume())
        }
        scheduleAutoReturnOrClose(currentRoiConfig.popupDurationSec)
        onStateChange()
    }

    private fun scheduleAutoReturnOrClose(durationSec: Int) {
        cancelAutoClose()
        val task = Runnable {
            if (!isShowing) return@Runnable
            if (stealthMonitorMode && currentRoiConfig.autoPopupOnMotion && currentRoiConfig.enabled) {
                returnToStealthInternal()
            } else if (openedByAutoAlert) {
                hide()
            }
        }
        autoCloseOverlayRunnable = task
        mainHandler.postDelayed(task, durationSec.coerceIn(3, 600) * 1000L)
    }

    private fun scheduleRestoreManualOverrides(durationSec: Int) {
        cancelAutoClose()
        val task = Runnable {
            if (!isShowing || isStealthHidden) return@Runnable
            val prevAudio = effectiveVolume() > 0
            activeSizeOverridePercent = null
            activeCenterOverride = false
            activeVolumeOverride = null
            applyLayoutParamsInternal()
            applyOverlayUiInternal()
            val newAudio = effectiveVolume() > 0
            if (prevAudio != newAudio && surfaceReady) {
                currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
            } else if (newAudio) {
                mediaPlayer?.setVolume(effectiveVolume())
            }
            onStateChange()
        }
        autoCloseOverlayRunnable = task
        mainHandler.postDelayed(task, durationSec.coerceIn(3, 600) * 1000L)
    }

    private fun returnToStealthInternal() {
        val prevAudioEnabled = effectiveVolume() > 0
        isStealthHidden = true
        activeVolumeOverride = null
        activeSizeOverridePercent = null
        activeCenterOverride = false
        playerStateText = "静默守望中"
        if (activeUsingSurfaceView) {
            // SurfaceView 不支持透明隐藏且不能抓帧，退回隐身时重建为全透明屏幕外 TextureView
            recreateOverlayWindowInternal()
            return
        }
        applyLayoutParamsInternal()
        applyOverlayUiInternal()
        if (prevAudioEnabled && surfaceReady) {
            // 退回隐身时切回 --no-audio 释放音轨，零音频打扰
            currentCamera?.let { startPlaybackInternal(it.rtspUrl) }
        }
        onStateChange()
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        if (isStealthHidden) {
            // 窗口级 alpha=0 + FLAG_LAYOUT_NO_LIMITS 移到屏幕外，彻底杜绝左上角露出迷你画面
            return WindowManager.LayoutParams(
                SAMPLE_W,
                SAMPLE_H,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = -SAMPLE_W * 2
                y = -SAMPLE_H * 2
                alpha = 0f
            }
        }

        val (screenW, screenH) = getScreenSize()
        val cfg = currentOverlayConfig
        val effectiveSizePct = activeSizeOverridePercent ?: cfg.sizePercent
        val width: Int
        val height: Int
        if (effectiveSizePct >= 100) {
            width = screenW
            height = screenH
        } else {
            width = (screenW * effectiveSizePct / 100f).toInt().coerceAtLeast(240)
            height = (width * 9f / 16f).toInt().coerceAtMost(screenH)
        }
        val maxX = (screenW - width).coerceAtLeast(0)
        val maxY = (screenH - height).coerceAtLeast(0)
        val effectivePosX = if (activeCenterOverride) 0.5f else cfg.posX
        val effectivePosY = if (activeCenterOverride) 0.5f else cfg.posY

        return WindowManager.LayoutParams(
            width,
            height,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (maxX * effectivePosX).toInt()
            y = (maxY * effectivePosY).toInt()
            alpha = 1f
        }
    }

    private fun applyLayoutParamsInternal() {
        val view = overlayView ?: return
        val params = buildLayoutParams()
        overlayParams = params
        view.alpha = if (isStealthHidden) 0f else 1f
        textureView?.isOpaque = !isStealthHidden
        try {
            windowManager.updateViewLayout(view, params)
            mediaPlayer?.getVLCVout()?.setWindowSize(params.width, params.height)
        } catch (_: Exception) {
        }
    }

    private fun applyOverlayUiInternal() {
        overlayView?.alpha = if (isStealthHidden) 0f else 1f
        tvTitle?.text = currentCamera?.name ?: "摄像头"
        bottomBar?.visibility = if (currentOverlayConfig.showBottomBar && !isStealthHidden) View.VISIBLE else View.GONE
        if (playerStateText == "播放中" || playerStateText == "静默守望中") {
            tvStatus?.text = buildPlayingBadge()
        }
    }

    private fun updateStatusUiInternal(status: String, showLoading: Boolean) {
        tvStatus?.text = status
        tvLoading?.visibility = if (showLoading && !isStealthHidden) View.VISIBLE else View.GONE
        if (showLoading) {
            tvLoading?.text = "${currentCamera?.name ?: "摄像头"} · $status"
        }
    }

    private fun buildPlayingBadge(): String {
        val vol = effectiveVolume()
        val muteTag = if (vol == 0) "静音" else "音量${vol}%"
        val decTag = if (currentOverlayConfig.hardwareDecode && !forceSoftwareFallback) "硬解" else "软解"
        val roiTag = when {
            stealthMonitorMode -> " · 守望"
            currentRoiConfig.enabled -> " · 监测"
            else -> ""
        }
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
        private const val SUSTAINED_GAP_TOLERANCE_MS = 1800L
        private const val AUTO_PAUSE_COOLDOWN_MS = 20000L
    }
}
