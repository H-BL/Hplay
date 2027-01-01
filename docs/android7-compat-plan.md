# Hplay 兼容 Android 7+ 普通第三方车机 —— 方案

> 目标：让 Hplay 在 **Android 7.0 (API 24) 及以上** 的普通第三方安卓车机上可安装、可运行 CarPlay（有线/无线接收）与 CarLife。
> 这类车机 = 权限宽松的第三方 ROM（热点可手动开、可装未知来源、可给 root/adb），**不是**五菱 LingOS 那种权限收紧的定制系统。
> 本方案为"方案/规划"，不含代码实现。落地按文末 Phase 分批。

---

## 0. 已确认的产品决策（来自本轮沟通）

1. **CarLink（安卓投屏）保持 8.1 下限**：`libovmsink.so` 编译在 API 27，Android 7.x 无法用。低版本**提示"系统版本过低，不支持本功能"**即可，不做降级。
2. **强开 5GHz / 无线 ADB / 热点深度修复 = 五菱专用**：这些只在**用户选择五菱车型**时才出现；普通安卓车机走"普通开热点"逻辑（LocalOnlyHotspot / 手动热点 / 已连 Wi-Fi），**完全不显示**这些选项。
3. 设置页**按车型分流**：先选车型，再决定显示哪一套连接/热点选项。

---

## 1. 现状基线（代码实测，非记忆）

| 项 | 现状 | 位置 |
|---|---|---|
| minSdk | **28（Android 9）**，全部模块 | 各 `build.gradle(.kts)` |
| compileSdk / targetSdk | 37 / 37 | mobile |
| Core library desugaring | **未启用** | — |
| AndroidX 依赖最低 API | app-projected 21、lifecycle 21、core-ktx 21、media3 23、appcompat 23、emoji2 14、activity 14 → **均 ≤24，无阻塞** | 实测 AAR |
| `java.time` 使用 | 主代码仅 1 处（`Iap2LocationClient.kt:118`，`Instant/ZoneOffset`）→ API 26，需处理 | shared |
| 原生库最低 API | `shared` NDK `APP_PLATFORM=android-28`；`airplaymirror` 取 gradle minSdk | shared/airplaymirror |
| `libovmsink.so` 最低 API | **API 27（r21d，实测 .note.android.ident=0x1b）** | carlink |
| 已有 API 分层 | 代码里 60+ 处 `SDK_INT` 守卫，含 `SDK_INT<O`、`<Q`、`<R`、`<T` 等 | shared/common/carlife/airplaymirror |
| 车型枚举 | `CarModel { F510C, STARLIGHT_S, MODEL_25, OTHER }`，选车型会"播种"无线 ADB / 强开 5G / 优先 5G | shared/CarModel.kt、CarPlayHostActivity |
| 热点模式枚举 | `WirelessHotspotMode { WIFI_P2P, LOCAL_ONLY_HOTSPOT, MANUAL, EXISTING_WIFI }` | shared/CarPlayRuntimeConfig.kt |
| 强开 5G 实现 | `ForceFiveGhzHotspotManager` + `RootShell`/`WirelessAdbEnabler`/`TetheringController`/`HostapdConfig` 等 | shared/network |

**结论**：降到 minSdk 24 在**依赖层无硬阻塞**；真正的硬下限只有 `libovmsink.so`（API 27）。工作重心 = ①构建基线降到 24；②把 API 26+ 的少数硬编码点补守卫/脱糖；③功能按系统版本 + 车型做**运行时分层**。

---

## 2. 功能 × 最低系统 分层矩阵

| 功能 | 依赖 | 最低系统 | 低版本处理 |
|---|---|---|---|
| **CarPlay 有线/无线接收（核心）** | 纯 Kotlin + AndroidX(≤23) | **7.0 (24)** | 正常 |
| **CarLife** | 纯 Kotlin + 外部引擎 APK(min21) | **7.0 (24)** | 正常 |
| 设置 / 主题 / 启动保活 / 音频 | 纯 Kotlin | **7.0 (24)** | 正常 |
| **AirPlay 屏幕镜像** | `libairplay_native`(UxPlay/OpenSSL/ffmpeg) | **建议 8.0 (26)+** | 隐藏开关 + 提示"系统版本过低" |
| **CarLink 安卓投屏** | `libovmsink.so`(API27) | **8.1 (27)** | 隐藏卡片 + 提示"系统版本过低，不支持本功能" |
| **强开 5G / 无线 ADB / 热点修复** | root/adb/SoftAp 反射 | **仅五菱车型** | 车型≠五菱 → 不显示（与系统版本无关，按车型） |

> 说明：AirPlay 镜像建议同样 8.1+ 门槛（与 CarLink 一致），因为它同样是重原生栈、老车机上收益低、且能**避免为 API24 重编 ffmpeg/OpenSSL** 的风险。若明确要求 7.x 也能镜像，则纳入 P3 原生重编验证。

---

## 3. 架构：两层分流

### 3.1 系统版本分层（能力门控）
统一一个门面 `PlatformCapabilities`（新文件，放 shared）：

```
object PlatformCapabilities {
    fun minApi = 24
    val isAndroid7 get() = Build.VERSION.SDK_INT in 24..25
    val supportsCarLink get() = Build.VERSION.SDK_INT >= 27   // libovmsink.so API27
    val supportsAirPlayMirror get() = Build.VERSION.SDK_INT >= 26 // 建议 26/27
    val supportsWifiP2p get() = Build.VERSION.SDK_INT >= 29     // 既有逻辑已用 Q
    val supportsLocalOnlyHotspot5g get() = Build.VERSION.SDK_INT >= 30 // 既有逻辑
}
```

- 所有新功能入口先查 `PlatformCapabilities`；**低于门槛 → 不注册/不显示入口，或点击给统一 Toast/Dialog**（"系统版本过低，不支持本功能"）。
- 已有的 `SDK_INT` 守卫保留并补齐（见 §4.3）。

### 3.2 车型分层（设置分流）
把"连接/热点"这一块的呈现按 `CarModel` 分两套：

- **五菱分支**（`F510C / STARLIGHT_S / MODEL_25`）：保留现状——无线 ADB、强开 5G 开关/状态/命令、优先 5G、热点手动 band/channel/security 等。
- **普通安卓车机分支**（`OTHER`，即默认）：只显示普通逻辑——
  - 热点模式：`LOCAL_ONLY_HOTSPOT`（首选）/ `MANUAL`（普通手动热点）/ `EXISTING_WIFI`（连已有 Wi-Fi）；
  - **不显示**：强开 5G 开关、无线 ADB 开关、Force5G 状态/命令、"优先 5G"高级项；
  - 手动热点的 band/channel/security 简化（普通 ROM 手动开热点即可，不必逼用户配 band）。
- 车型选择仍是"设置 → 高级 → 车型"；选 `OTHER` 时**不再播种**无线ADB/强开5G（现在 `applyCarModelPreset` 对 OTHER 已经是 no-op，保持）。建议把车型选择从"高级"提到"连接"页顶部（首次进入更直观），或首次启动选择器里加"车机类型"一步。

---

## 4. 具体改动清单（文件级）

### 4.1 构建基线（P0）
| 文件 | 改动 |
|---|---|
| `gradle.properties` | 新增 `hplay.minSdk=24`（单一来源，供各模块引用） |
| `mobile/build.gradle.kts` | `minSdk = 24`；开启 `isCoreLibraryDesugaringEnabled=true` + `coreLibraryDesugaring(libs.desugar.jdk.libs)` |
| `common/build.gradle.kts` | `minSdk = 24` |
| `shared/build.gradle` | `minSdk = 24`（+ 视情况把 `Application.mk` 的 `APP_PLATFORM` 降到 `android-24`，见 §4.5） |
| `carlife/build.gradle.kts` | `minSdk = 24` |
| `carlink/build.gradle.kts` | `minSdk = 24`（原生 .so 下限 27，靠运行时门控，不改 ABI） |
| `airplaymirror/build.gradle.kts` | `minSdk = 24`（若要 7.x 镜像则原生重编；否则保持 28 用 overrideLibrary，见 §5 备选） |
| `gradle/libs.versions.toml` | 新增 `desugar-jdk-libs`（`com.android.tools:desugar_jdk_libs:2.1.x`） |
| `:automotive` | **不动**（AAOS 目标，保持 28；`app-automotive` 需要 29） |

### 4.2 清单/权限（P0）
- 各模块 manifest 的 `foregroundServiceType`、`NEARBY_WIFI_DEVICES`、`BLUETOOTH_SCAN/CONNECT/ADVERTISE` 等 **API 31+/34+ 属性**：确认在低版本被忽略不报错（多数系统属性会自动忽略；`foregroundServiceType` 属性在 <29 忽略，安全）。
- `ACCESS_FINE_LOCATION` 已配 `ACCESS_COARSE_LOCATION`（上一轮已加），7.x 定位为安装时权限，运行时代码需 `SDK_INT>=23` 请求（已具备）。
- 如 airplaymirror 保持 28：`mobile` manifest 加 `tools:overrideLibrary="com.hpplay.mirror"`（+ 运行时门控），见备选 B。

### 4.3 API 26+ 硬编码点补齐（P1，lint 会逐条报 `NewApi`）
| 位置 | 现状 | 处理 |
|---|---|---|
| `Iap2LocationClient.kt:118` `java.time.Instant` | API 26 | **首选**：开启 desugaring 后即兼容；或替换为 `epoch` 手工换算（`Calendar`/整除），去掉 java.time |
| `AndroidMediaSink.kt` `AudioFocusRequest` | API 26 | 加 `SDK_INT>=O` 分支：≥26 用 `AudioFocusRequest`；<26 用旧 `requestAudioFocus(listener, streamType, gain)` |
| `AirPlayService.kt:478` `AudioFocusRequest` | API 26 | 同上（但若镜像门槛 26+ 可不改） |
| `AirPlayService/CarlifeOverlayService` `createNotificationChannel` | API 26 | ≥26 建 channel；<26 用 `Notification.Builder` 无 channel（已有 `SDK_INT<O return` 需核对） |
| `startForegroundService`（`ContextCompat`） | 26 | `ContextCompat` 已自动降级为 `startService`，确认调用点 `<26` 不会被后台限制抛错 |
| 其余 `SDK_INT` 分支 | — | 跑 `:mobile:lintDebug` 全量 `NewApi` 报告逐条清零 |

> 手段：以 **lint `NewApi` 报告为唯一清单**，逐条补 `@RequiresApi`/`SDK_INT` 守卫，直到 0 错误。这比人工猜更可靠。

### 4.4 功能运行时门控 + 设置分流（P1）
| 文件 | 改动 |
|---|---|
| `shared/.../PlatformCapabilities.kt`（新） | 见 §3.1 |
| `common/ProtocolPickerActivity.kt` | SDK<27 时 CarLink 卡片置灰或点击弹"系统版本过低，不支持本功能" |
| `common/ProtocolRouter.kt` | 解析到 CarLink 前校验 `supportsCarLink`，否则回落 CarPlay + 提示 |
| `carlink/CarlinkHostActivity.kt` | `onCreate` 顶部 SDK<27 → 显示"系统版本过低"提示页并 finish |
| `common/CarPlayHostActivity.kt` `buildHotspotModeRows` | 按 `carModel` 分五菱/普通两套（§3.2）；普通分支去掉强开5G/无线ADB/优先5G |
| `common/CarPlayHostActivity.kt` `buildForce5GhzRow` / `buildForce5GhzStatusPill` / `buildForce5GhzButtons` / `buildAutoWirelessAdbPill` | 仅在五菱车型分支挂载 |
| `common/AirPlayPersistence.kt` | 读取时若 `carModel=OTHER` 而历史残留 `force5Ghz/autoWirelessAdb=true` → 忽略（防升级用户误触） |
| `common/CarPlayHostActivity.kt` AirPlay 镜像开关 | `SDK<26/27` 隐藏 + 提示 |
| `res/values/strings.xml` + `values-zh-rCN` | 新增 `settings_unsupported_android`（"系统版本过低，不支持本功能" / EN）、`carlink_unsupported_android`（含"需 Android 8.1+"） |

### 4.5 原生库（P2/P3）
- **shared**：`Application.mk` `APP_PLATFORM := android-28` → 建议降到 `android-24`（hotspot radio / i2c 原生）；这些 .so 只在五菱 5G 流程用（已门控），降不降都安全，建议降以免加载期符号缺失。
- **airplaymirror**：`CMakeLists` 的 `AIRPLAY_ANDROID_API` 取自 `ANDROID_PLATFORM`，minSdk 降 24 后自动按 24 编 OpenSSL/ffmpeg。**必须实测能在 api24 编过**（OpenSSL 3.4.4 支持 21+，ffmpeg/oboe 支持更低，风险中等）。
- **carlink**：`libovmsink.so` 不重编（API27 硬编码在 .so 里），靠运行时门控。

---

## 5. 备选方案（若原生重编不顺）

- **备选 A（推荐主线）**：全部模块 minSdk=24，airplaymirror 原生按 24 重编，功能运行时门控。
- **备选 B（最稳）**：`common/shared/carlife/mobile` 降 24；**`airplaymirror`、`carlink` 保持 28**，`mobile` manifest 加 `tools:overrideLibrary`，运行时严格门控（<27 绝不加载其类/原生库）。**零原生重编风险**，代价是清单 override + 需保证门控不漏。适合"先保证 7.x 核心可用、镜像/安卓投屏仍只在 8.1+ 开"的稳妥路线。
- **备选 C（双产物）**：出两个 APK——`Hplay-<ver>-legacy.apk`(minSdk24，不含 carlink/airplaymirror) 与 `Hplay-<ver>.apk`(minSdk28 全功能)。最保险但构建/发版复杂度高，不推荐除非客户强需求。

---

## 6. 验证计划（真机矩阵，L0）

| 设备 | 系统 | 验证点 |
|---|---|---|
| Android 7.0 车机/模拟器(API24) | 7.0 | 安装、启动、CarPlay 有线+无线、CarLife、设置各页、音频焦点、通知；CarLink/AirPlay镜像入口提示"系统版本过低"；无强开5G/无线ADB 选项 |
| Android 7.1(API25) | 7.1 | 同上 |
| Android 8.1(API27) | 8.1 | CarLink 出现且可用；镜像可用（若门槛26/27） |
| Android 9(API28，现有测试车机 127.0.0.1:5557) | 9 | **回归基线**：五菱分支（强开5G等）与普通分支都不回归 |
| Android 13(API33) | 13 | 高版本行为不回归 |

证据要求：每项给出 `mResumedActivity`/logcat/截图；`lint NewApi=0`；`:shared:testDebugUnitTest` + 各 `lintDebug` + `assembleDebug` 全绿。

---

## 7. 工作量与分期

| Phase | 内容 | 预估 |
|---|---|---|
| **P0 构建基线** | minSdk→24、desugaring、manifest、跑通 assembleDebug（可能暴露一批 NewApi） | 1–1.5 人日 |
| **P1 运行时门控 + 设置分流** | PlatformCapabilities、CarLink/镜像门控与提示、车型两套设置、持久化兼容 | 1.5–2 人日 |
| **P2 API 守卫清零** | 以 lint NewApi 为清单逐条修（音频焦点/通知通道/前台服务/java.time 等） | 1.5–2 人日 |
| **P3 原生重编验证** | shared/airplaymirror 在 api24 重编并跑通 | 0.5–1 人日（或走备选B 免） |
| **P4 真机矩阵** | 7.0/7.1/8.1/9/13 回归 | 1–2 人日 |
| **合计** | | **约 5–8 人日** |

---

## 8. 风险与对策

| 风险 | 等级 | 对策 |
|---|---|---|
| airplaymirror 原生在 API24 编不过 | 中 | 走备选 B（保持 28 + overrideLibrary + 门控），或备选 C |
| 老 ROM 音频焦点/前台服务行为差异导致 CarPlay 无声音/被系统杀 | 中 | 按 lint 清单补旧 API 分支；真机重点验音频与保活 |
| 升级老用户残留 force5G/autoAdb=true 导致普通车机误执行 | 中 | 读配置时按 `carModel=OTHER` 忽略这两项（§4.4） |
| targetSdk 37 在 Android 7 上的兼容行为 | 低 | 目标机是宽松 ROM，行为按 targetSdk 生效；如有异常再评估 per-SDK targetSdk |
| 老车机性能弱（CPU/内存）跑 CarPlay 卡顿 | 中 | 加低端机降载（分辨率/帧率），另行评估 |

---

## 9. 待你确认的少量口径

> **已决策（按"最优方案"执行，2026-10-20）**：①下限 **7.0 (API24)**；②AirPlay 镜像与 CarLink 均 **8.1+**，低版本提示；③车型入口保持"高级→车型"（本次未移动，见下）；④普通车机默认热点仍走 `LOCAL_ONLY_HOTSPOT`（现有默认，失败可切手动）；⑤采用**稳妥主线 B**（airplaymirror 保持 28 + overrideLibrary + 门控，零原生重编）。
>
> 关于③：经核对，设置面板顶层分类固定为 连接/显示/音频/启动/通用/高级，"车型"在高级页；把它整体提到连接页需较大结构调整，本次**先不改**，仅用"按车型分流热点选项"实现你要的效果（选五菱才出强开5G/无线ADB，普通车机不出）。如需把车型选择移到连接页顶部，可后续单独做。

---

## 10. 实现完成情况（2026-10-20）

已落地（稳妥主线 B）：

| 项 | 文件 | 状态 |
|---|---|---|
| minSdk→24 | mobile/common/shared/carlife/carlink 各 build 文件；shared `APP_PLATFORM=android-24` | ✅ |
| overrideLibrary + 门控 | `common/src/main/AndroidManifest.xml` `tools:overrideLibrary="com.hpplay.mirror"`；airplaymirror 保持 28 | ✅ |
| 能力门面 | 新增 `shared/.../PlatformCapabilities.kt`（supportsCarLink≥27、supportsAirPlayMirror≥27） | ✅ |
| CarLink 低版本提示 | ProtocolPicker（副标题+点击 Toast）、ProtocolRouter（回落 CarPlay）、CarlinkHostActivity（finish+Toast） | ✅ |
| AirPlay 镜像低版本 | 设置显示页：<27 显示"系统版本过低"说明，不建控件；onCreate 清 `airPlayMirrorEnabled` | ✅ |
| 车型分流（设置） | buildHotspotModeRows：`wuling = carModel != OTHER`，非五菱隐藏 强开5G/无线ADB/band/channel/security | ✅ |
| 普通车机不误触 | loadPersistedSettings + applyCarModelPreset：`OTHER` 时 force5Ghz/autoAdb 置 false | ✅ |
| 去 java.time | `Iap2LocationClient.Timestamp` 改 `Calendar(UTC)`（免开 desugaring） | ✅ |

验证证据：
- `:shared:testDebugUnitTest` 273 通过（含 Iap2 定位 NMEA 时间断言 123519 复现）、`:carlink:testDebugUnitTest` 18 通过。
- `lint NewApi`：shared/common/carlink/carlife/mobile **全部 0**。
- `:mobile:assembleRelease` 成功；APK `minSdkVersion=24`、v2 签名证书 `309e9a15…`（同历史，可直升）；组件 AirPlayService/CarlinkHost/CarPlayHost/Router/CarlifeHost 与原生库 libovmsink/libairplay_native 等均在。
- API28 模拟器(emulator-5554) 冒烟：冷装启动→选协议页正常（CarLink 显示为可用）；CarPlay 宿主稳定运行、无崩溃。

**未验证（需真机）**：本机无 API24/25 系统镜像，**7.x 真机未做运行期验证**——包括 CarLink/AirPlay 提示、设置无强开5G、老 ROM 音频焦点/前台服务/保活行为。上线前需一台 Android 7.0/7.1 车机回归（或装 API24 镜像）。

---

## 11. 原始待确认问题（保留备查）

1. **Android 7 下限**：按 **7.0 (API 24)** 即可，还是必须 **7.1 (API 25)**？（建议 24）
2. **AirPlay 屏幕镜像**：7.x 是否必须能用？（建议只在 **8.1+** 开，与 CarLink 一致；否则要重编原生、加风险）
3. **车型选择入口**：保持"高级→车型"，还是提到"连接"页顶部/首次启动选一步？（建议提到连接页顶部，普通车机默认 `OTHER`）
4. **普通分支热点默认**：默认 `LOCAL_ONLY_HOTSPOT`（最省事）还是 `MANUAL`（兼容个别不认 LOHS 的老 ROM）？（建议默认 LOHS，失败可切手动）
5. 采用**主线 A** 还是**稳妥 B**？（建议先按 A 试编，编不过自动退 B）
