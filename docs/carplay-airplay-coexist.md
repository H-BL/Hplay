# CarPlay + AirPlay 镜像同屏方案（cjtp 与 Hplay 共存）

> 文档日期：2026-10-20
> 目标：在**同一台安卓车机**上，让「Hplay 的 CarPlay」和「cjtp 的 AirPlay 屏幕镜像」**同时运行、同屏显示**——CarPlay 正常操作，iPhone 屏幕镜像以悬浮窗形式叠在车机上。

---

## 1. 背景与结论先行

### 这是三条完全不同的通道，别混为一谈

| 通道 | 用户操作 | 底层协议 | 说明 |
|---|---|---|---|
| **AirPlay 屏幕镜像** | iPhone 控制中心「屏幕镜像」 | AirPlay 镜像（整屏编码推给接收端） | 本项目用 **cjtp** 实现 |
| **App 自带投屏** | B 站/红果「投屏」按钮 | AirPlay/DLNA 推流到接收器 | 需要投屏接收端（未做） |
| **VideoInCar** | CarPlay 内 App 触发 | iOS 26/27 `videoPlayback`（App 交 URL 给车机自播） | Hplay 已实现（见 VideoInCar.kt） |

本方案解决的是**第一条**：让 iPhone 的「屏幕镜像」能投到车机，同时 CarPlay 保持连接。

### 关键结论

- ✅ **方案已实测通过（2026-10-20）**：无线 CarPlay + AirPlay 屏幕镜像**同时连接、同屏正常显示**，镜像**播放正常**，**CarPlay 触摸正常**。→ 结论 **A：成立**。
- ✅ **iOS 允许 CarPlay 会话进行中，再开一路 AirPlay 屏幕镜像到第二个接收端**（本方案最大不确定项已通过）。
- ✅ **显示层天然可行**：cjtp 用 `TYPE_APPLICATION_OVERLAY + FLAG_NOT_FOCUSABLE` 悬浮窗，可以浮在 Hplay CarPlay 之上。
- ⚠️ **端口/服务名冲突是硬伤**，必须改（见第 3 节，已改 7000→7100）。
- ⚠️ **有线（USB）CarPlay 场景**：手机不在车机 WiFi 上，镜像这路网络不通，**「有线 + 镜像同屏」大概率不可行**；已验证的是**无线 CarPlay（手机连车机热点）+ 镜像**。
- ℹ️ 初测曾出现**悬浮窗黑屏**，后复测正常（原因待确认，保留第 6 节排查手册备查）。

---

## 2. 架构与前提

```
┌──────────────────────────── 车机 (Android 9, arm64) ────────────────────────────┐
│                                                                                  │
│   Hplay (com.hpplay)                          cjtp (com.hbl.carairplay)          │
│   ├─ CarPlay 会话：AirPlay 接收端              ├─ AirPlay 镜像接收端 (UxPlay)      │
│   │   绑定 7000，注册 _airplay._tcp           │   绑定 7100，注册 _airplay._tcp     │
│   ├─ CarPlay UI 前台                           │   （避开 7000 端口与服务名冲突）     │
│   └─ 显示在 App 内                              └─ 镜像画面显示在悬浮窗              │
│                                                       (TYPE_APPLICATION_OVERLAY) │
│                          └────────── 悬浮窗叠在 CarPlay 之上 ──────────┘          │
└──────────────────────────────────────────────────────────────────────────────────┘
        ▲ AirPlay(CarPlay)                    ▲ AirPlay(镜像)
        │                                     │
   ┌────┴─────┐                          ┌────┴─────┐
   │  iPhone  │── 无线 CarPlay ──────────│ 同一 iPhone │  屏幕镜像到 cjtp
   └──────────┘   (手机连车机热点)         └──────────┘
```

### 前提条件

1. **网络**：iPhone 与车机在同一局域网。无线 CarPlay 时手机连的就是车机热点 → 同子网，发现/连接可行。
2. **iOS 版本**：实测可让 CarPlay 与镜像并存（本方案最大不确定项已通过）。
3. **悬浮窗权限**：cjtp 需要 `SYSTEM_ALERT_WINDOW`（已声明），车机需允许悬浮窗。

---

## 3. 关键改动：端口与服务名冲突

**问题**：Hplay 的 CarPlay 本身就是一个 AirPlay 接收端，**绑定 7000 端口并注册 `_airplay._tcp`**（见 `CarPlayVpnService` 绑定 `config.port=7000`、`CarPlayBonjour` 广告 `_airplay._tcp`）。而 cjtp 默认也是 **7000 + `_airplay._tcp` + `_raop._tcp`** → 同端口抢不到、mDNS 服务名重复。

**解决**：给 cjtp 换端口、换设备名（本仓库已改好，见 cjtp 仓库）：

| 项 | 原值 | 现值 | 位置 |
|---|---|---|---|
| 默认端口 | 7000 | **7100** | `app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt` `DEF_SERVER_PORT` |
| 默认设备名 | CarAirPlay | **CarAirPlay-Mirror** | 同上 `DEF_SERVER_NAME` |
| 版本 | 0.1.3 / code4 | **0.1.4-coexist / code5** | `app/build.gradle.kts` |

> 注：cjtp 是独立仓库 `https://github.com/H-BL/cjtp.git`，上述改动在 cjtp 侧。

---

## 4. 部署与使用步骤

1. 在车机安装 **cjtp 共存版**（`com.hbl.carairplay`，0.1.4-coexist）。
2. 打开 cjtp，确认：
   - 服务开关 = 开；
   - 悬浮窗开关 = 开；
   - 端口 = **7100**（新装默认即 7100；若显示 7000 改成 7100 再重启服务）。
3. 让 **Hplay 的 CarPlay 先正常连上**（CarPlay 画面出来）。
4. 保持 CarPlay 连接，iPhone 下拉控制中心 →「屏幕镜像」→ 选择 **CarAirPlay-Mirror**。
5. 镜像画面应出现在可拖拽悬浮窗中，与 CarPlay 同屏。

---

## 5. 验证方法（如何判断成功/失败）

实测会落到三种结果，直接决定下一步。**本方案实测结果为 A（成立）**：

| 结果 | 现象 | 含义 / 下一步 |
|---|---|---|
| **A 成立 ✅（已达成）** | 能发现 + 能投 + 能和 CarPlay 同屏、播放正常、CarPlay 触摸正常 | 方案成立，进入工程化（集成进 Hplay、有线适配） |
| **B 被拒** | 一开 CarPlay 就搜不到镜像设备 / 提示不能镜像 | iOS 不允许，需换方案（如镜像时主动断开 CarPlay） |
| **C 连通但黑屏** | 能连上、悬浮窗出现但黑屏 | 端口/编解码问题，按第 6 节排查 |

---

## 6. 黑屏排查（参考手册，本次复测已正常）

> 初测曾出现悬浮窗黑屏，后复测连接/显示/播放均正常。以下保留为日后遇到黑屏时的排查手册。

### 现象
无线 CarPlay 正常操作；AirPlay 镜像能连上，但**悬浮窗黑屏**。

### 抓日志（车机 adb）
```bash
adb logcat -c
# 在 iPhone 上发起屏幕镜像，等约 10 秒（黑屏状态）
adb logcat -d -v time -s AirPlayNative AirPlayService VideoRenderer VideoPipeline > cjtp_log.txt
```

### 日志关键点 → 黑屏类型

| 日志表现 | 判断 | 方向 |
|---|---|---|
| 有 `Video codec started: ... WxH`，无报错，但无画面 | 解码成功、显示层问题 | SurfaceView / 悬浮窗 Surface 生命周期 |
| `Hardware decoder failed, trying software fallback` 或 codec error | 解码器初始化失败 | 车机 H.264/H.265 硬解兼容，改软解/换 codec |
| 完全无 `Video codec started`、无帧日志 | 根本没收到视频帧 | 镜像协商/网络/加密问题 |
| `HLS video cast not supported in this build (mirroring only)` | 走错通道 | 这不是屏幕镜像，是 HLS 投送 |

### 常用排查手段
- **adb 通道**：车机 adb 通过 Windows 暴露到 tailscale（`adb -a` 监听 0.0.0.0:5037，或 `netsh portproxy` 转发；防火墙放行）。
- **分辨率/编码**：cjtp 设置里 `H265_ENABLED` 默认关（H.264 兼容性优先）；可试降低分辨率。
- **悬浮窗**：确认悬浮窗 Surface 有实际尺寸（`surfaceChanged` 是否回调）。

---

## 7. 相关仓库与文件

| 内容 | 位置 |
|---|---|
| Hplay 源码（本项目） | `https://github.com/H-BL/hplayd`（私有，本次新建，含完整历史） |
| cjtp 镜像接收源码 | `https://github.com/H-BL/cjtp` |
| cjtp 共存版构建配方 | 见项目记忆 `MEMORY.md`「cjtp 本地构建配方」 |
| 本方案文档 | `docs/carplay-airplay-coexist.md`（本文件） |

### cjtp 本地构建要点（复现用）
- 子模块必须钉到 gitlink 记录的 commit 并 `git reset --hard`（UxPlay 21eef8d / libplist f41b1ea / openssl-cmake 4edd36a / ffmpeg 38b8833）。
- OpenSSL 3.4.4 从 `mirror.viaduck.org` 拉取失败 → 预下官方 tarball 并改 `BuildOpenSSL.cmake` 的 URL 为本地路径。
- 需要 `platforms;android-36` + `ndk 27.0.12077973` + `cmake 3.22.1` + `build-tools 36`。
- gradle-8.11.1 发行包易损坏，校验 sha256 后手动解压并 `touch .ok`。
- 产物：`app/build/outputs/apk/debug/app-debug.apk`（~15.8MB，arm64）。

---

## 8. 后续路线（工程化：已内嵌实现，见 `carplay-airplay-builtin-mirror.md`）

- **若 A（成立）✅ 已落地**：
  1. cjtp 能力已**内嵌进 Hplay**（`:airplaymirror` 模块，单 App），详见 `carplay-airplay-builtin-mirror.md`。
  2. 统一端口/服务名管理，避免与 CarPlay 冲突。
  3. 有线 CarPlay 场景适配（当前网络不通，需另想办法）。
- **若 B（iOS 拒绝）**：改用「镜像时主动断开 CarPlay 会话」或其它方案。
- **若 C（黑屏）**：先按第 6 节定位解码/显示问题，修 cjtp 渲染链路。
