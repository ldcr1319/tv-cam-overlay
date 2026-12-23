# 看家小窗 (TV Cam Overlay)

专为 **非小米 Android TV（已针对 TCL Q10G Pro / 雷鸟等 MT9653 电视优化）** 打造的局域网摄像头悬浮窗监控应用，原生适配 **小米智能摄像机 4 变焦版（`xiaomi.camera.083ac1`，H.265 + Opus）** 及所有 `go2rtc` / RTSP 摄像头。

## 核心特性

- **双模式运行（随切随用）**
  - **模式 A（推荐）：外部 NAS / 局域网 `go2rtc`** —— 填 NAS 地址自动发现全部流，电视零拉流服务开销。
  - **模式 B：电视内置 `go2rtc`** —— GitHub Actions 自动编译并内置 `go2rtc`（已修复 Android DNS 与 CA 证书路径问题），脱离 NAS 也能直接登录米家查看摄像头。
  - 支持直接添加任意自定义 `rtsp://` 地址。
- **零转码硬解悬浮窗**：基于 **LibVLC + `TextureView` + 硬件解码**，直接播放小米摄像头原生的 `HEVC (H.265) + Opus`，不触发 FFmpeg 转码，且不影响底层追剧 App 遥控操作。
- **手机扫码局域网遥控**：微信或手机浏览器扫电视二维码打开控制台，支持九宫格 / 自由拖动定位、尺寸百分比滑块、音量/静音、底栏开关、切换清晰度。
- **端侧 ROI 区域画面变动文字报警 + 柔和提示音**：手机直接截帧手绘警戒框，电视端按 1 FPS 做轻量灰度帧差检测（含光照突变防误报与冷却时间），触发时弹出电视顶部文字横幅 + 双音叮咚提示音。
- **Home Assistant / 小米看家助手联动**：内置 `POST /api/alert` Webhook，配合 HA 官方 `ha_xiaomi_home` 集成实现人形/移动/宝宝哭声触发电视弹窗报警并定时自动弹出小窗。

---

## 一、零本地环境编译 APK（GitHub Actions）

无需在电脑安装 Android Studio 或 SDK：

1. 在 GitHub 创建一个新仓库（建议私有仓库）。
2. 将本目录推送到仓库的 `main` 分支：
   ```bash
   cd tv-cam-overlay
   git init
   git branch -M main
   git add .
   git commit -m "init tv-cam-overlay"
   git remote add origin https://github.com/<你的用户名>/<你的仓库名>.git
   git push -u origin main
   ```
3. 打开仓库的 **Actions** 页面，等待 `Build Android TV APK` 工作流跑完（约 3~5 分钟）。
4. 在工作流底部的 **Artifacts** 下载 `tv-cam-overlay-apks.zip`，解压后得到两个 APK：
   - `tv-cam-overlay-armeabi-v7a-TCL-32bit.apk` —— **TCL Q10G Pro 首选安装这个**（MT9653 国产固件用户态通常为 32 位）
   - `tv-cam-overlay-arm64-v8a-64bit.apk` —— 64 位 Android TV / 盒子使用

---

## 二、TCL Q10G Pro 安装与悬浮窗授权

1. **安装 APK**：通过 U 盘、TCL「多屏互动」App 推送，或 ADB 命令安装：
   ```bash
   adb connect <电视IP>:5555
   adb install tv-cam-overlay-armeabi-v7a-TCL-32bit.apk
   ```
2. **开启悬浮窗权限（最关键一步）**：
   - 打开电视上的「看家小窗」，若显示悬浮窗未授权，先按遥控器点击「尝试打开悬浮窗权限设置」。
   - 如果 TCL 系统隐藏了该设置页（无反应或空白），在电脑执行一次 ADB 授权限即可永久生效：
     ```bash
     adb connect <电视IP>:5555
     adb shell appops set com.tvcam.overlay SYSTEM_ALERT_WINDOW allow
     ```
3. **手机扫码配置**：用微信或浏览器扫电视左侧二维码（或访问 `http://<电视IP>:8088`）。

---

## 三、NAS `go2rtc` 与 Home Assistant 看家助手联动

详见完整配置文档：[docs/ha-integration.md](docs/ha-integration.md)，包含：
- 小米智能摄像机 4 变焦版（`xiaomi.camera.083ac1`）标清小窗 + 高清放大双流 `go2rtc.yaml` 模板；
- Home Assistant `rest_command` 与官方 `ha_xiaomi_home` 看家助手人形/移动/哭声自动弹窗自动化 YAML。
