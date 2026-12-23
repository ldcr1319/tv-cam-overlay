# NAS go2rtc 与 Home Assistant（小米看家助手）对接指南

本文档针对 **小米智能摄像机 4 变焦版（`xiaomi.camera.083ac1`）** 与 **TCL Q10G Pro**。

---

## 一、NAS 端 `go2rtc.yaml` 推荐配置

建议同时配置一路**标清子码流**（日常小窗看护用，省电视硬解带宽）和一路**高清主码流**（放大/全屏时手机一键切换）：

```yaml
api:
  listen: ":1984"
  origin: "*"

rtsp:
  listen: ":8554"

# 如果你已经在 go2rtc WebUI (Add -> Xiaomi) 登录过，会自动写入 xiaomi 块
streams:
  # 标清小窗流（推荐用于电视日常悬浮窗 & 报警自动弹窗）
  xiaomi_zoom_sd:
    - "xiaomi://<你的小米账号ID>:cn@<摄像头局域网IP>?did=<设备DID>&model=xiaomi.camera.083ac1&subtype=1"

  # 高清流（需要看细节时在手机控制台一键切换）
  xiaomi_zoom_hd:
    - "xiaomi://<你的小米账号ID>:cn@<摄像头局域网IP>?did=<设备DID>&model=xiaomi.camera.083ac1&subtype=2"
```

> **提示**：
> - 无需配置 `ffmpeg:` 转码。电视端使用 LibVLC 硬解，原生支持 4 变焦版的 `HEVC (H.265) + Opus`。
> - 首次添加建议直接访问 NAS 的 `http://<NAS_IP>:1984/add.html` -> **Xiaomi** 登录并复制生成的 `xiaomi://...` 链接，再按上面的 `subtype=1` / `subtype=2` 配成两路。
> - 配置完成后，在电视的手机控制台「数据源」中填入 `http://<NAS_IP>:1984` 并保存，就会自动列出 `xiaomi_zoom_sd` 和 `xiaomi_zoom_hd`。

---

## 二、Home Assistant 联动「小米看家助手」

前提：你的 Home Assistant 已安装小米官方集成 **`XiaoMi/ha_xiaomi_home`**，且在米家 App 中已为该摄像头开启「看家助手」（人形检测 / 移动侦测 / 宝宝哭声）。

### 1. 在 `configuration.yaml` 添加通知命令

假设你的 TCL Q10G Pro 局域网固定 IP 为 `192.168.31.205`（建议在路由器给电视绑固定 IP）：

```yaml
rest_command:
  tv_cam_alert:
    url: "http://192.168.31.205:8088/api/alert"
    method: post
    content_type: "application/json; charset=utf-8"
    timeout: 5
    payload: >-
      {
        "title": "{{ title | default('小米看家助手') }}",
        "message": "{{ message | default('检测到异常动态') }}",
        "stream": "{{ stream | default('xiaomi_zoom_sd') }}",
        "autoOpenOverlay": {{ auto_open | default(true) | tojson }},
        "durationSec": {{ duration | default(20) }},
        "volume": {{ volume | default(80) }},
        "bannerSec": {{ banner | default(8) }},
        "sound": {{ sound | default(true) | tojson }}
      }
```

保存后重载或重启 Home Assistant。

### 2. 创建自动化（示例：人形移动时电视弹窗 + 提示音 + 15秒自动小窗）

> 注意：具体事件实体 ID 请在 Home Assistant 的「开发者工具 -> 状态」里搜索你的 `083ac1` 摄像头查看（在 `ha_xiaomi_home` 中通常为 `event.xxx_people_motion` / `event.xxx_motion_detected` / `event.xxx_baby_cry` 等）。

```yaml
alias: 小米摄像头4变焦版-人形移动电视弹窗报警
description: 检测到人形时，在 TCL 电视弹出文字报警横幅、播放叮咚提示音，并自动弹出小窗 15 秒后收起
mode: single
trigger:
  - platform: state
    entity_id:
      - event.xiaomi_camera_083ac1_people_motion # 替换为你的实际实体 ID
condition: []
action:
  - service: rest_command.tv_cam_alert
    data:
      title: "小米看家助手 · 人形提醒"
      message: "摄像头检测到有人移动"
      stream: "xiaomi_zoom_sd"
      auto_open: true
      duration: 15
      banner: 8
      sound: true
  - delay:
      seconds: 20 # 冷却防刷屏
```

### 3. Webhook 完整参数说明

接口：`POST http://<电视IP>:8088/api/alert`（`Content-Type: application/json`）

| 字段 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `title` | string | `"监控报警"` | 电视顶部横幅标题 |
| `message` | string | `"收到监控报警事件"` | 电视顶部横幅详细文字 |
| `stream` | string | 可选 | 要打开的摄像头流名（如 `xiaomi_zoom_sd`）或完整 `rtsp://` 地址；留空则使用当前选中摄像头 |
| `autoOpenOverlay` | boolean | 遵循电视端默认设置（默认 `true`） | 若电视当前未开小窗，是否自动弹出小窗（若你本来已手动开着小窗，不会在倒计时结束后误关） |
| `durationSec` | int | 遵循电视端默认设置（默认 `20`） | 自动弹出小窗的持续秒数（3–600），连续收到推送会自动续期 |
| `volume` | int | 遵循电视端默认设置（默认 `80`） | 自动弹出小窗时的摄像头拾音音量（`0` 为静音，`1–150` 为出声，收起后自动静音） |
| `bannerSec` | int | `8` | 顶部文字横幅停留秒数（2–60） |
| `sound` | boolean | `true` | 是否播放柔和双音叮咚提示音 |
| `bgColor` | string | 遵循电视端全局设置 | 单次指定横幅背景色（`#RRGGBB` 或 `#AARRGGBB`，浅色底自动切深色文字） |
| `pauseTv` | boolean | `false` | 收到此推送时自动暂停电视正在播放的视频（若已暂停则跳过，绝不误恢复播放） |
