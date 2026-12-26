package com.tvcam.overlay.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tvcam.overlay.R
import com.tvcam.overlay.model.AlertPayload
import com.tvcam.overlay.model.CameraItem
import com.tvcam.overlay.model.SourceMode
import com.tvcam.overlay.overlay.OverlayService
import com.tvcam.overlay.util.NetworkUtils

class MainActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastQrUrl: String? = null
    private var lastNonZeroVolume: Int = 80

    private lateinit var tvModePill: TextView
    private lateinit var tvMonitorSummaryPill: TextView
    private lateinit var tvStatusSummary: TextView
    private lateinit var ivQrCode: ImageView
    private lateinit var tvWebUrl: TextView
    private lateinit var tvPermissionStatus: TextView
    private lateinit var tvAdbHint: TextView
    private lateinit var tvOverlayQuickInfo: TextView
    private lateinit var tvCameraCount: TextView
    private lateinit var btnGrantPermission: Button

    // 第 1 排：浮窗模式
    private lateinit var btnModeShow: Button
    private lateinit var btnModeStealth: Button
    private lateinit var btnModeClose: Button
    private lateinit var btnReconnect: Button

    // 第 2 排：监控开关与高频调节
    private lateinit var btnQuickMotion: Button
    private lateinit var btnQuickAudio: Button
    private lateinit var btnToggleVolume: Button
    private lateinit var btnCycleCorner: Button
    private lateinit var btnCycleSize: Button

    // 第 3 排：系统与维护
    private lateinit var btnRefreshStreams: Button
    private lateinit var btnSwitchMode: Button
    private lateinit var btnToggleBoot: Button
    private lateinit var btnTestAlert: Button

    private lateinit var layoutCameraList: LinearLayout

    private val serviceListener: () -> Unit = {
        mainHandler.post { renderUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvModePill = findViewById(R.id.tvModePill)
        tvMonitorSummaryPill = findViewById(R.id.tvMonitorSummaryPill)
        tvStatusSummary = findViewById(R.id.tvStatusSummary)
        ivQrCode = findViewById(R.id.ivQrCode)
        tvWebUrl = findViewById(R.id.tvWebUrl)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvAdbHint = findViewById(R.id.tvAdbHint)
        tvOverlayQuickInfo = findViewById(R.id.tvOverlayQuickInfo)
        tvCameraCount = findViewById(R.id.tvCameraCount)
        btnGrantPermission = findViewById(R.id.btnGrantPermission)

        btnModeShow = findViewById(R.id.btnModeShow)
        btnModeStealth = findViewById(R.id.btnModeStealth)
        btnModeClose = findViewById(R.id.btnModeClose)
        btnReconnect = findViewById(R.id.btnReconnect)

        btnQuickMotion = findViewById(R.id.btnQuickMotion)
        btnQuickAudio = findViewById(R.id.btnQuickAudio)
        btnToggleVolume = findViewById(R.id.btnToggleVolume)
        btnCycleCorner = findViewById(R.id.btnCycleCorner)
        btnCycleSize = findViewById(R.id.btnCycleSize)

        btnRefreshStreams = findViewById(R.id.btnRefreshStreams)
        btnSwitchMode = findViewById(R.id.btnSwitchMode)
        btnToggleBoot = findViewById(R.id.btnToggleBoot)
        btnTestAlert = findViewById(R.id.btnTestAlert)
        layoutCameraList = findViewById(R.id.layoutCameraList)

        OverlayService.start(this)
        bindActions()
        btnModeShow.requestFocus()
        waitAndAttachService()
    }

    override fun onResume() {
        super.onResume()
        OverlayService.instance?.addStateListener(serviceListener)
        renderUi()
    }

    override fun onPause() {
        super.onPause()
        OverlayService.instance?.removeStateListener(serviceListener)
    }

    private fun waitAndAttachService(attempts: Int = 0) {
        val svc = OverlayService.instance
        if (svc != null) {
            svc.addStateListener(serviceListener)
            renderUi()
            return
        }
        if (attempts < 20) {
            mainHandler.postDelayed({ waitAndAttachService(attempts + 1) }, 150)
        }
    }

    private fun bindActions() {
        btnGrantPermission.setOnClickListener {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "电视隐藏了系统权限页，请使用下方 ADB 命令授权",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // 第 1 排：浮窗模式
        btnModeShow.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val res = svc.openCameraById()
            if (res.isFailure) {
                Toast.makeText(this, res.exceptionOrNull()?.message ?: "开启失败", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "已切至：正常显示窗口", Toast.LENGTH_SHORT).show()
            }
        }

        btnModeStealth.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val res = svc.startStealthMonitor()
            if (res.isFailure) {
                Toast.makeText(this, res.exceptionOrNull()?.message ?: "启动隐身守护失败", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "已切至：隐身守护（有变动/声音自动弹出）", Toast.LENGTH_SHORT).show()
            }
        }

        btnModeClose.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            svc.closeOverlay()
            Toast.makeText(this, "已关闭悬浮窗", Toast.LENGTH_SHORT).show()
        }

        btnReconnect.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            if (!svc.overlayController.isShowing) {
                Toast.makeText(this, "当前未开启悬浮窗", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            svc.overlayController.reconnect()
            Toast.makeText(this, "已发起画面重连", Toast.LENGTH_SHORT).show()
        }

        // 第 2 排：监控开关与高频调节
        btnQuickMotion.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val next = !svc.configStore.get().roi.enabled
            svc.updateRoiConfig { it.copy(enabled = next) }
            Toast.makeText(
                this,
                if (next) "已开启动作监控" else "已关闭动作监控",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnQuickAudio.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val next = !svc.configStore.get().audioMonitor.enabled
            svc.updateAudioMonitorConfig { it.copy(enabled = next) }
            Toast.makeText(
                this,
                if (next) "已开启声音监控与 HA 推送提醒" else "已关闭声音监控与 HA 推送提醒（HA 推送将拦截）",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnToggleVolume.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val curVol = svc.configStore.get().overlay.volume
            val nextVol = if (curVol > 0) {
                lastNonZeroVolume = curVol
                0
            } else {
                lastNonZeroVolume.coerceIn(20, 150)
            }
            svc.updateOverlayConfig { it.copy(volume = nextVol) }
            Toast.makeText(
                this,
                if (nextVol > 0) "摄像头拾音已开启（${nextVol}%）" else "摄像头拾音已静音",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnCycleCorner.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val ov = svc.configStore.get().overlay
            val (nx, ny, label) = nextCorner(ov.posX, ov.posY)
            svc.updateOverlayConfig { it.copy(posX = nx, posY = ny) }
            Toast.makeText(this, "悬浮窗位置：$label", Toast.LENGTH_SHORT).show()
        }

        btnCycleSize.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val curSize = svc.configStore.get().overlay.sizePercent
            val nextSize = SIZE_PRESETS.firstOrNull { it > curSize } ?: SIZE_PRESETS.first()
            svc.updateOverlayConfig { it.copy(sizePercent = nextSize) }
            val label = if (nextSize >= 100) "全屏" else "${nextSize}%"
            Toast.makeText(this, "悬浮窗尺寸：$label", Toast.LENGTH_SHORT).show()
        }

        // 第 3 排：系统与维护
        btnRefreshStreams.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            Toast.makeText(this, "正在刷新摄像头列表...", Toast.LENGTH_SHORT).show()
            svc.refreshCamerasAsync {
                mainHandler.post {
                    renderUi()
                    val err = svc.lastSyncError
                    if (!err.isNullOrBlank() && svc.getAllCameras().isNotEmpty()) {
                        Toast.makeText(this, "go2rtc 同步提示：$err", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        btnSwitchMode.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val cur = svc.configStore.get()
            val nextMode = if (cur.sourceMode == SourceMode.EXTERNAL_GO2RTC) {
                SourceMode.BUILTIN_GO2RTC
            } else {
                SourceMode.EXTERNAL_GO2RTC
            }
            svc.updateSourceSettings(nextMode, null, null, null, null)
            Toast.makeText(
                this,
                if (nextMode == SourceMode.EXTERNAL_GO2RTC) "已切至：NAS 外部 go2rtc 模式" else "已切至：电视内置 go2rtc 模式",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnToggleBoot.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            val cur = svc.configStore.get()
            svc.updateSourceSettings(cur.sourceMode, null, null, null, !cur.autoStartOnBoot)
        }

        btnTestAlert.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            svc.triggerWebhookAlert(
                AlertPayload(
                    title = "电视小窗测试报警",
                    message = "文字横幅与提示音正常，可随时联动小米看家助手与画面区域变动检测",
                    autoOpenOverlay = false,
                    bannerSec = 5,
                    sound = true,
                    force = true
                )
            )
        }
    }

    private fun renderUi() {
        val hasPerm = Settings.canDrawOverlays(this)
        if (hasPerm) {
            tvPermissionStatus.text = "● 悬浮窗权限：已授权"
            tvPermissionStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            tvAdbHint.visibility = View.GONE
            btnGrantPermission.visibility = View.GONE
        } else {
            tvPermissionStatus.text = "● 悬浮窗权限：未授权（开启小窗前必须授权）"
            tvPermissionStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            tvAdbHint.visibility = View.VISIBLE
            btnGrantPermission.visibility = View.VISIBLE
        }

        val svc = OverlayService.instance ?: return
        val cfg = svc.configStore.get()
        val ov = cfg.overlay
        if (ov.volume > 0) {
            lastNonZeroVolume = ov.volume
        }

        val url = svc.getWebControlUrl()
        tvWebUrl.text = url
        if (url != lastQrUrl) {
            lastQrUrl = url
            NetworkUtils.generateQrBitmap(url, 360)?.let { ivQrCode.setImageBitmap(it) }
        }

        val modeLabel = if (cfg.sourceMode == SourceMode.EXTERNAL_GO2RTC) "NAS外部" else "电视内置"
        val builtinTag = if (cfg.sourceMode == SourceMode.BUILTIN_GO2RTC) {
            if (svc.builtinGo2Rtc.isRunning()) " · 运行中" else " · 未运行"
        } else {
            ""
        }
        tvModePill.text = "$modeLabel$builtinTag"

        val isStealth = svc.overlayController.isShowing && svc.overlayController.isStealthHidden
        val isVisible = svc.overlayController.isShowing && !svc.overlayController.isStealthHidden
        val audioRunningOnly = !svc.overlayController.isShowing && svc.audioMonitor.isRunning()

        when {
            isVisible -> {
                tvStatusSummary.text = "● ${svc.overlayController.playerStateText}"
                tvStatusSummary.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            }
            isStealth -> {
                tvStatusSummary.text = "● 隐身守护中"
                tvStatusSummary.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            audioRunningOnly -> {
                tvStatusSummary.text = "● 仅声音守护中"
                tvStatusSummary.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            else -> {
                tvStatusSummary.text = "○ 悬浮窗未开启"
                tvStatusSummary.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        val roiOn = cfg.roi.enabled
        val audioOn = cfg.audioMonitor.enabled
        tvMonitorSummaryPill.text = "动作:${if (roiOn) "开" else "关"} · 声音/HA:${if (audioOn) "开" else "关"}"
        tvMonitorSummaryPill.setTextColor(
            ContextCompat.getColor(
                this,
                if (roiOn || audioOn) R.color.accent_green else R.color.text_secondary
            )
        )

        val cornerName = cornerLabel(ov.posX, ov.posY)
        val sizeText = if (ov.sizePercent >= 100) "全屏" else "${ov.sizePercent}%"
        val volText = if (ov.volume > 0) "拾音 ${ov.volume}%" else "静音"
        tvOverlayQuickInfo.text = "位置：$cornerName · 尺寸：$sizeText · $volText"

        // 第 1 排高亮状态
        btnModeShow.setBackgroundResource(if (isVisible) R.drawable.tv_btn_active_blue else R.drawable.tv_btn_bg)
        btnModeStealth.setBackgroundResource(if (isStealth) R.drawable.tv_btn_active_amber else R.drawable.tv_btn_bg)
        btnModeClose.setBackgroundResource(if (!svc.overlayController.isShowing) R.drawable.tv_btn_danger else R.drawable.tv_btn_bg)

        // 第 2 排开关与快捷值
        btnQuickMotion.text = if (roiOn) "动作：开" else "动作：关"
        btnQuickMotion.setBackgroundResource(if (roiOn) R.drawable.tv_btn_active_green else R.drawable.tv_btn_bg)

        btnQuickAudio.text = if (audioOn) "声音/HA：开" else "声音/HA：关"
        btnQuickAudio.setBackgroundResource(if (audioOn) R.drawable.tv_btn_active_green else R.drawable.tv_btn_bg)

        btnToggleVolume.text = if (ov.volume > 0) "拾音：${ov.volume}%" else "拾音：静音"
        btnToggleVolume.setBackgroundResource(if (ov.volume > 0) R.drawable.tv_btn_active_blue else R.drawable.tv_btn_bg)

        btnCycleCorner.text = "位置：$cornerName"
        btnCycleSize.text = "尺寸：$sizeText"

        // 第 3 排系统按钮
        btnSwitchMode.text = "数据源：$modeLabel"
        btnToggleBoot.text = if (cfg.autoStartOnBoot) "开机自启：开" else "开机自启：关"

        val cameras = svc.getAllCameras()
        tvCameraCount.text = "${cameras.size} 个"
        renderCameraCards(cameras, svc.overlayController.currentCamera?.id, svc.lastSyncError)
    }

    private fun renderCameraCards(cameras: List<CameraItem>, activeId: String?, syncError: String?) {
        val focusedCamId = (currentFocus?.tag as? String)
        layoutCameraList.removeAllViews()

        // 当已有可用摄像头（例如已配置自定义 RTSP）时，不在电视主界面弹出干扰性的 go2rtc 同步错误提示；
        // 详细同步状态可在手机网页「设置 → 数据源」或点击「刷新摄像头」时查看。
        if (cameras.isEmpty() && !syncError.isNullOrBlank()) {
            val errView = TextView(this).apply {
                text = "go2rtc 连接提示：$syncError"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                textSize = 13f
                setPadding(12, 8, 12, 10)
            }
            layoutCameraList.addView(errView)
        }

        if (cameras.isEmpty()) {
            val emptyView = TextView(this).apply {
                text = "暂无摄像头。\n请用手机扫描左侧二维码，在「设置 → 数据源」填写 NAS go2rtc 地址，或添加自定义 RTSP。"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 14f
                setPadding(16, 24, 16, 24)
                gravity = Gravity.CENTER
            }
            layoutCameraList.addView(emptyView)
            return
        }

        val svc = OverlayService.instance ?: return
        val density = resources.displayMetrics.density
        var viewToRefocus: View? = null
        cameras.forEach { cam ->
            val isActive = cam.id == activeId && svc.overlayController.isShowing
            val card = LinearLayout(this).apply {
                tag = cam.id
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(
                    this@MainActivity,
                    if (isActive) R.drawable.tv_btn_active_green else R.drawable.tv_card_bg
                )
                isFocusable = true
                isClickable = true
                setPadding(
                    (16 * density).toInt(),
                    (11 * density).toInt(),
                    (16 * density).toInt(),
                    (11 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
            }
            if (focusedCamId != null && cam.id == focusedCamId) {
                viewToRefocus = card
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }

            val title = TextView(this).apply {
                text = if (isActive) "● ${cam.name}" else cam.name
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isActive) R.color.text_primary else R.color.text_primary
                    )
                )
                textSize = 15f
                paint.isFakeBoldText = isActive
            }

            val sub = TextView(this).apply {
                val tag = if (cam.sourceType == "go2rtc") "go2rtc" else "自定义RTSP"
                text = "[$tag] ${cam.rtspUrl}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 11f
                setPadding(0, (2 * density).toInt(), 0, 0)
            }

            val badge = TextView(this).apply {
                text = when {
                    isActive && svc.overlayController.isStealthHidden -> "隐身中"
                    isActive -> "播放中"
                    else -> "切换"
                }
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isActive) R.color.accent_green else R.color.accent
                    )
                )
                textSize = 12f
                paint.isFakeBoldText = true
                setPadding((12 * density).toInt(), 0, 0, 0)
            }

            infoCol.addView(title)
            infoCol.addView(sub)
            card.addView(infoCol)
            card.addView(badge)
            card.setOnClickListener {
                val res = svc.openCameraById(cam.id)
                if (res.isFailure) {
                    Toast.makeText(
                        this,
                        res.exceptionOrNull()?.message ?: "开启失败",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            layoutCameraList.addView(card)
        }
        viewToRefocus?.requestFocus()
    }

    companion object {
        private val SIZE_PRESETS = listOf(22, 32, 48, 100)

        internal fun cornerLabel(posX: Float, posY: Float): String {
            val h = when {
                posX <= 0.25f -> "左"
                posX >= 0.75f -> "右"
                else -> "中"
            }
            val v = when {
                posY <= 0.25f -> "上"
                posY >= 0.75f -> "下"
                else -> "中"
            }
            return if (h == "中" && v == "中") "居中" else "$h$v"
        }

        internal fun nextCorner(posX: Float, posY: Float): Triple<Float, Float, String> {
            return when {
                posX < 0.5f && posY < 0.5f -> Triple(1f, 0f, "右上")
                posX >= 0.5f && posY < 0.5f -> Triple(1f, 1f, "右下")
                posX >= 0.5f && posY >= 0.5f -> Triple(0f, 1f, "左下")
                else -> Triple(0f, 0f, "左上")
            }
        }
    }
}
