# Hplay 内嵌 AirPlay 屏幕镜像（内置 cjtp）— 实现说明

> 文档日期：2026-10-20
> 目标：把 cjtp 的 AirPlay 屏幕镜像接收能力**完整内嵌进 Hplay**，单 App 运行，作为**可开关的功能**；开启后支持**系统级悬浮窗**或**左右分屏（比例可调、左右可换）**两种显示方式，与 CarPlay 同屏共存。

---

## 1. 交付形态

- **单一 App**：不再需要第二个 cjtp App。镜像能力以 `:airplaymirror` 库模块内嵌进 Hplay。
- **功能开关**：设置 →「显示」分类 →「AirPlay 屏幕镜像」开关，**默认关闭**，持久化。
- **显示方式**（开关打开后）：
  - **悬浮窗**：系统级悬浮窗（`TYPE_APPLICATION_OVERLAY`，需 `SYSTEM_ALERT_WINDOW` 权限），可浮在其它 App 之上。
  - **左右分屏**：CarPlay 与镜像并排；**镜像占比 20%–50% 可调**（默认 30%），**左右排布可切换**（默认 CarPlay 左 / 镜像右）。
- **声音**：镜像声音播放；镜像出声时请求「闪避型」音频焦点，**自动压低 CarPlay 媒体声**（导航等由 CarPlay 侧闪避策略处理）。

---

## 2. 模块结构

```
airplaymirror/                       新增 Android Library 模块
├── build.gradle.kts                 CMake externalNativeBuild + prefab(oboe)
└── src/main/
    ├── AndroidManifest.xml          权限 + AirPlayService 声明
    ├── res/values/strings.xml       通知/悬浮窗文案
    ├── cpp/                         ← 来自 cjtp，原样内嵌
    │   ├── CMakeLists.txt
    │   ├── native_bridge.cpp        JNI 桥（符号改 com_hpplay_mirror）
    │   ├── android_raop_callbacks.c 回调（动态 GetMethodID，包名无关）
    │   ├── audio_engine.cpp / audio_decoder.h ...
    │   └── third_party/
    │       ├── UxPlay/              AirPlay 核心（raop/airplay/pairing/crypto...）
    │       ├── openssl-cmake/       OpenSSL 3.4.4（构建时编译）
    │       ├── ffmpeg/              软件 ALAC 解码（ExternalProject 交叉编译）
    │       └── libplist/            plist 解析
    └── java/com/hpplay/mirror/      ← 来自 cjtp Kotlin，包名改 com.hpplay.mirror
        ├── MirrorClient.kt          ★ 对外门面（宿主用）
        ├── Prefs.kt                 偏好键（含 DISPLAY_MODE）
        ├── service/AirPlayService.kt  接收前台服务（含音频焦点/显示模式门控）
        ├── bridge/                  NativeBridge / RaopCallbackHandler
        ├── renderer/                VideoRenderer / VideoPipeline / AudioRenderer
        ├── discovery/NsdServiceManager.kt  mDNS(_raop/_airplay)
        ├── overlay/OverlayWindowController.kt  系统悬浮窗
        └── audio/                   DacpController / DmapParser ...
```

### 集成点（common）
- `common/build.gradle.kts`：`implementation(project(":airplaymirror"))`。
- `AirPlayPersistence.kt`：新增 `load/saveAirPlayMirror{Enabled,Mode,Percent,Left}`。
- `CarPlayHostActivity.kt`：
  - 字段：`airPlayMirror*`、`mirrorClient`、`videoPane`/`mirrorPane`/`mirrorSurfaceView`。
  - `buildContentView()`：把 CarPlay 的 `TextureView`+触摸层包进 `videoPane`（默认铺满，行为不变）；新增隐藏的 `mirrorPane`。
  - `applyAirPlayMirror()` / `startMirrorWithMode()` / `layoutSplitPanes()` / `ensureMirrorSurface()` 等。
  - `buildDisplayCategory()`：新增「AirPlay 屏幕镜像」分区（开关/显示方式/排布/占比）。
  - 生命周期：`onCreate` 读取并应用；设置保存 `saveSettingsAndReconnect` 后应用；`onDestroy` 停止。

---

## 3. 关键设计

### 3.1 端口/服务名共存
Hplay 的 CarPlay 已占用 **7000 + `_airplay._tcp`**；镜像用 **7100 + 设备名 `CarAirPlay-Mirror`**（cjtp 共存版既有改动），同进程内两个 .so 互不冲突。

### 3.2 显示目标切换
`AirPlayService` 增加 `DISPLAY_MODE`：
- `overlay`：`_showOverlay()` 用 `OverlayWindowController` 弹系统悬浮窗（cjtp 原逻辑）。
- `external`：不弹悬浮窗，由宿主 `CarPlayHostActivity` 通过 `MirrorClient.attachSurface(surface)` 把分屏 `SurfaceView` 的 `Surface` 交给 `VideoRenderer`。

> 注意时序：`SurfaceView` 可能早于服务绑定创建 → `startMirrorWithMode()` 在连接就绪后补挂一次 Surface，避免丢帧。

### 3.3 分屏布局
`FrameLayout` 无 weight，按父容器像素宽度切分：镜像 `total*percent/100`，CarPlay 取余；`Gravity` 控制左右。

### 3.4 音频闪避
镜像 `onAudioFormat` 时请求 `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`；Hplay 的 `AndroidMediaSink` 焦点策略对 `CAN_DUCK` → 媒体声降为 `DUCK_VOLUME`、导航/语音通道暂停。`stopServer` 时 `abandonAudioFocus`。

### 3.5 JNI 重命名
cjtp JNI 符号 `Java_io_github_jqssun_airplay_bridge_NativeBridge_*` → `Java_com_hpplay_mirror_bridge_NativeBridge_*`（20 个函数 sed 统一替换）；回调方法用运行时 `GetMethodID`（名称不变，包名无关）。Kotlin 包 `io.github.jqssun.airplay` → `com.hpplay.mirror`。

---

## 4. 构建

```bash
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/28.2.13676358
./gradlew :airplaymirror:externalNativeBuildDebug   # 首次编译 OpenSSL/ffmpeg（较久）
./gradlew :mobile:assembleDebug                     # 产物 mobile/build/outputs/apk/debug/Hplay-<ver>-debug.apk
```
- NDK：**28.2.13676358**；CMake：3.22.1；ABI：**arm64-v8a**（目标车机均为 arm64）。
- 依赖：`platforms;android-36`、`cmake;3.22.1`、`ndk;28.2.13676358`。
- 关键坑：**不要**在 gradle `cppFlags` 加 `-std=c++17`（会泄漏到 OpenSSL 的 C 编译报错），C++ 标准已在 CMakeLists 设定；oboe 需 `buildFeatures.prefab=true`。

## 5. 验证清单（真机）
1. 设置开启「AirPlay 屏幕镜像」，选「悬浮窗」→ 车机授予悬浮窗权限 → iPhone 控制中心「屏幕镜像」→ 选 `CarAirPlay-Mirror` → 悬浮窗显示镜像，CarPlay 可操作。
2. 切换「左右分屏」→ 镜像占比滑块、左右排布切换生效 → 镜像在分屏区域显示、CarPlay 在其区域可触摸。
3. 镜像播放声音 → CarPlay 媒体声被压低。
4. 关闭开关 → 镜像服务停止、CarPlay 恢复全屏。

日志：`adb logcat -s AirPlayService AirPlayNative VideoRenderer MirrorClient`

## 6. 首次连接偶发黑屏（已修复）

**现象**：iPhone 首次发起「屏幕镜像」偶发黑屏；断开重连一次即恢复。

**根因（源码 + 真机 logcat 定位）**：
- iOS 镜像握手会开两条连接：一条 RAOP（镜像/音频数据，`Client connected (1)`），一条 AirPlay 控制连接（`Client connected (2)`）。
- UxPlay `lib/raop.c`（原 299–322 行）在"新 AirPlay 连接建立"时，默认把它当作 HLS 视频请求，执行
  `"New AirPlay connection: stopping RAOP mirror"` → `raop_rtp_mirror_stop()`，把 RAOP 连接上已建立的镜像数据通道停掉。
- **这是个时序竞态（所以"偶发"）**：
  - 若伴随连接**先**到、镜像尚未 SETUP → 找不到 mirror 对象 → 不停 → 之后 `SETUP type=110` 正常启动镜像 → **正常**；
  - 若 `SETUP type=110` **先**到、镜像已建立，伴随连接**后**到 → 触发上面的 stop → `raop_rtp_mirror` 被停 → 无帧 → **黑屏**。
  - 重连时通常走前一种时序，所以"重连一次就好"。
- 真机日志印证：黑屏那次只有 `video_flush`、始终没有 `mirror running: 1` / `video_set_codec`；重连那次则有 `mirror running: 1` → `video_set_codec: 1` → `Video codec started`。

**修复（`airplaymirror/src/main/cpp/third_party/UxPlay/lib/raop.c`）**：
- 在新 AirPlay 连接处理里加判别：**若该 RAOP 连接已存在 `raop_rtp_mirror` 对象（即处于镜像会话），则保留镜像与音频/NTP，不再 teardown**；
  仅当不存在 mirror 对象（真正的 HLS 视频请求）时才按原逻辑停音频/NTP。
- 这样两种时序都安全：先 SETUP 后伴随连接也不再杀镜像；`TEARDOWN`（客户端主动结束，`raop_handlers.h:1288`）仍正常停镜像，不受影响。
- 已编译进 debug/release APK，并在 `.so` 中确认新日志字符串存在、旧 "stopping RAOP mirror" 字符串已移除。
- 注：`video_flush` 本身是空实现（仅日志），不是元凶。

## 7. 已知事项 / 待办
- **有线（USB）CarPlay**：手机不在车机 WiFi，镜像网络不通，暂不支持；主战场为无线 CarPlay。
- 悬浮窗模式首次需授予 `SYSTEM_ALERT_WINDOW`（本车机可在设置里授予）。
- 分屏比例/左右排布可在设置中调整（默认 CarPlay 左 70% / 镜像右 30%）。
- 初次全量构建（OpenSSL+ffmpeg）耗时较长；后续增量很快。
