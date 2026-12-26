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

    private lateinit var tvStatusSummary: TextView
    private lateinit var ivQrCode: ImageView
    private lateinit var tvWebUrl: TextView
    private lateinit var tvPermissionStatus: TextView
    private lateinit var tvAdbHint: TextView
    private lateinit var btnGrantPermission: Button
    private lateinit var btnToggleOverlay: Button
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

        tvStatusSummary = findViewById(R.id.tvStatusSummary)
        ivQrCode = findViewById(R.id.ivQrCode)
        tvWebUrl = findViewById(R.id.tvWebUrl)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvAdbHint = findViewById(R.id.tvAdbHint)
        btnGrantPermission = findViewById(R.id.btnGrantPermission)
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)
        btnRefreshStreams = findViewById(R.id.btnRefreshStreams)
        btnSwitchMode = findViewById(R.id.btnSwitchMode)
        btnToggleBoot = findViewById(R.id.btnToggleBoot)
        btnTestAlert = findViewById(R.id.btnTestAlert)
        layoutCameraList = findViewById(R.id.layoutCameraList)

        OverlayService.start(this)
        bindActions()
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

        btnToggleOverlay.setOnClickListener {
            val svc = OverlayService.instance ?: return@setOnClickListener
            if (svc.overlayController.isShowing) {
                svc.closeOverlay()
            } else {
                val res = svc.openCameraById()
                if (res.isFailure) {
                    Toast.makeText(this, res.exceptionOrNull()?.message ?: "开启失败", Toast.LENGTH_LONG).show()
                }
            }
        }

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
            tvPermissionStatus.text = "悬浮窗权限：已授权"
            tvPermissionStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            tvAdbHint.visibility = View.GONE
            btnGrantPermission.visibility = View.GONE
        } else {
            tvPermissionStatus.text = "悬浮窗权限：未授权（开启小窗前必须授权）"
            tvPermissionStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            tvAdbHint.visibility = View.VISIBLE
            btnGrantPermission.visibility = View.VISIBLE
        }

        val svc = OverlayService.instance ?: return
        val cfg = svc.configStore.get()
        val url = svc.getWebControlUrl()
        tvWebUrl.text = url
        if (url != lastQrUrl) {
            lastQrUrl = url
            NetworkUtils.generateQrBitmap(url, 360)?.let { ivQrCode.setImageBitmap(it) }
        }

        val modeLabel = if (cfg.sourceMode == SourceMode.EXTERNAL_GO2RTC) "NAS外部" else "电视内置"
        val overlayLabel = if (svc.overlayController.isShowing) {
            "悬浮窗：${svc.overlayController.playerStateText}"
        } else {
            "悬浮窗：未开启"
        }
        val builtinTag = if (cfg.sourceMode == SourceMode.BUILTIN_GO2RTC) {
            if (svc.builtinGo2Rtc.isRunning()) " · 内置服务运行中" else " · 内置服务未运行"
        } else {
            ""
        }
        tvStatusSummary.text = "模式：$modeLabel$builtinTag  |  $overlayLabel"

        btnToggleOverlay.text = if (svc.overlayController.isShowing) "关闭悬浮窗" else "开启悬浮窗"
        btnSwitchMode.text = "模式：$modeLabel"
        btnToggleBoot.text = if (cfg.autoStartOnBoot) "开机自启：开" else "开机自启：关"

        renderCameraCards(svc.getAllCameras(), svc.overlayController.currentCamera?.id, svc.lastSyncError)
    }

    private fun renderCameraCards(cameras: List<CameraItem>, activeId: String?, syncError: String?) {
        layoutCameraList.removeAllViews()

        // 当已有可用摄像头（例如已配置自定义 RTSP）时，不在电视主界面弹出干扰性的 go2rtc 同步错误提示；
        // 详细同步状态可在手机网页「设置 → 数据源」或点击「刷新列表」时查看。
        if (cameras.isEmpty() && !syncError.isNullOrBlank()) {
            val errView = TextView(this).apply {
                text = "go2rtc 连接提示：$syncError"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                textSize = 13f
                setPadding(16, 12, 16, 12)
            }
            layoutCameraList.addView(errView)
        }

        if (cameras.isEmpty()) {
            val emptyView = TextView(this).apply {
                text = "暂无摄像头。\n请用手机扫描左侧二维码，在「数据源」中填写 NAS go2rtc 地址，或切换内置模式登录米家账号。"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 15f
                setPadding(20, 28, 20, 28)
                gravity = Gravity.CENTER
            }
            layoutCameraList.addView(emptyView)
            return
        }

        val svc = OverlayService.instance ?: return
        cameras.forEach { cam ->
            val isActive = cam.id == activeId && svc.overlayController.isShowing
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.tv_card_bg)
                isFocusable = true
                isClickable = true
                setPadding(20, 16, 20, 16)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 12
                }
            }

            val title = TextView(this).apply {
                text = if (isActive) "● ${cam.name}（播放中）" else cam.name
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isActive) R.color.accent_green else R.color.text_primary
                    )
                )
                textSize = 17f
            }

            val sub = TextView(this).apply {
                val tag = if (cam.sourceType == "go2rtc") "go2rtc" else "自定义RTSP"
                text = "[$tag] ${cam.rtspUrl}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 12f
                setPadding(0, 4, 0, 0)
            }

            card.addView(title)
            card.addView(sub)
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
    }
}
