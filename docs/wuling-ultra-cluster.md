# 五菱仪表 CarPlay Ultra 副屏链路

## 当前默认行为

选择「Ultra 主题」后，默认请求普通 CarPlay 主屏（110）和独立 Ultra 仪表（111）。「跟随 Ultra 主题适配车况」默认开启：Hplay 按 985 的六个布局和实时配色绘制车端读数，不改变手机视频尺寸。关闭后仅保留安全读数。「固定当前仪表布局」默认关闭。动态内容区由 Apple 控制，不再读取旧的本地分页、排序或调试卡片配置。基座 10021 提供实时车况和翻页方向，Hplay 只转发原生旋钮操作、提供车辆服务及必要的告警请求。手机没有提供的页面不模拟。主屏未能全幅启动时，兼容重试不切换仪表模式。

下文保留各阶段实车与开发记录；当前设置、分页和图层行为以 [主题与渲染逻辑](wuling-cluster-theme-logic.md) 为准。

## 初期实现记录

在现有 xcertplay / Hplay 代码上增加了一条**真实的第二显示流通道**，不生成地图、不读取手机主屏截图：

```text
iPhone (CarPlay Ultra / 支持 altScreen 的会话)
        │  type 111 视频流（独立于主屏 type 110）
        ▼
AndroidMediaSink ── MediaCodec 解码到 Surface
        ▼
ClusterHudCapture（OES 纹理 → RGBA 离屏帧，1280×480）
        ▲  GL 离屏按投影模式混合真实遥测条/告警（仅收到解码帧且读到新鲜车辆数据时）
LingFans 车辆 Provider → 只读遥测映射（车辆信号 / 告警）
        ▼  WLK-FMAP v2：top-down RGBA，每帧 2,457,600 B，32 B 头 + 32 KiB 分片
ClusterFrameSender（TCP 服务端 0.0.0.0:10004，只保留最新整帧，异常断连后新帧从 offset=0 重启）
        ▼  仪表主动拨入 192.168.2.99:10004
WLK-FMAP v2 五菱仪表固件（解析/校验分片 → 写三份 LCD 帧缓冲 + D-cache clean → OSD 全屏显示）
```

主机只转发解码器实际输出的帧。没有解码帧、没有客户端或画面被丢弃时，不会补造图片或旧帧；连接建立后若尚无帧，仪表不会收到字节。

## 代码入口

- `shared/src/main/java/com/hpplay/cluster/ClusterHudSpec.kt`：1280×480@30、RGBA8888、type 111、端口 10004。
- `shared/src/main/java/com/hpplay/cluster/ClusterFrameSender.kt`：真实 TCP 服务端、整帧队列（容量 1）、连接策略、WLK-FMAP v2 分片输出、计数与写失败清理。32 字节小端头为 `WUL2MAP!`、version=2、type=1、seq、frame_offset、chunk_length、frame_length、reserved=0；默认 32 KiB/片，一帧 75 包。TCP 已保证有序可靠字节流，本版无额外 payload CRC。Kotlin/JVM 产出的 2,460,000 B 测试帧已交真实 ARM 固件机器码离线接收，3 份缓冲与原始 RGBA 逐字节一致。
- `shared/src/main/java/com/hpplay/cluster/ClusterHudCapture.kt`：EGL/OpenGL ES 离屏接收 `SurfaceTexture`，`glReadPixels` 后换成正向扫描行交给发送器。无任何地图、文字、道路或伪造画面绘制。
- `shared/src/main/java/com/hpplay/cluster/ClusterTelemetry.kt`：纯 Kotlin 遥测快照、阈值告警规则、只读来源接口。
- `shared/src/main/java/com/hpplay/cluster/ClusterHudOverlayRenderer.kt`：把真实车辆读数绘制成半透明遥测条/告警条，作为预乘 ARGB 纹理在 GL 中叠加到已解码帧；数据为空时不产生任何绘制内容。
- `common/src/main/java/com/hpplay/cluster/LingFansClusterTelemetrySource.kt`：复用 Hplay 已有的 LingFans `readData` 与 `StatusRailView` 语义，只读，不调用任何车辆控制接口。
- `common/src/main/java/com/hpplay/AirPlayPersistence.kt`：持久化 `cluster_ultra_enabled`，默认关闭。
- `common/src/main/java/com/hpplay/CarPlayHostActivity.kt`：
  - 开关打开时构造 `AirPlayConfig.cluster = AirPlayDisplayConfig(1280,480,fps=30)`；
  - 原生 `AirPlayInfoPlist` 将会话声明为主屏 type 110 + 仪表屏 type 111（独立 UUID、全屏 view area）；
  - `attachSurface` 将 type 110 继续接主 TextureView，type 111 接到 `ClusterHudCapture`；
  - 新会话、媒体 sink 重建、设置关闭、Activity 销毁和 shutdown 时均重新接线或释放端口。
- `common/src/main/res/values*/strings.xml`：设置页中英文开关“五菱仪表 CarPlay Ultra 投屏 / Wuling CarPlay Ultra cluster”。

设置界面：Hplay → 设置 → **五菱仪表 CarPlay Ultra 投屏**。开关改动和项目中其它设置一样，关闭设置界面后重新握手生效。默认关闭，避免改变普通 CarPlay 行为。

## 构建

环境：macOS、JDK 21、Android SDK（本机 compileSdk 37）、仓库离线 Gradle 缓存。

```bash
cd ~/xcertplay
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :automotive:assembleDebug --offline --console=plain
```

产物：`automotive/build/outputs/apk/debug/Hplay-1.9.181-debug.apk`。

最新 v2 构建回归：`:shared:testDebugUnitTest :common:testDebugUnitTest :automotive:assembleDebug --offline` 通过。`ClusterFrameSenderTest` 覆盖 TCP 分片头/完整重组、替换旧连接/端口复用、半帧断连后新连接 offset=0 新序号恢复、JVM→ARM 字节兼容向量；`ClusterTelemetryTest` 与 `LingFansClusterTelemetryTest` 覆盖读数新鲜度/档位/低电量/低续航/车门/充电映射和告警排序；`AirPlayInfoPlistTest` 仍验证 type111 的 1280×480@30 声明与独立 UUID。整车/真 iPhone/仪表硬件不在自动测试范围。

## 车辆信号与告警叠加

主机每秒在独立工作线程只读一次 LingFans Provider。`status == "ok"` 的读数才会进入 HUD；`stale`、`simulated`、缺失或超出合理范围的值按未知处理，绝不显示成实时零值。复用现有 `StatusRailView` 的单位和判定：

- 遥测条：档位、`vehicle.speed`（0–300 km/h）、`battery.soc`（0–100%）、`vehicle.remainingRange`（原始值大于 0 才显示）。
- 告警：电量 <20% 为紧急、20–39% 为注意；续航 <30km 为紧急、30–79km 为注意；任一可用的车门/尾门标志为 1 或总车门标志为打开时显示“车门未关”；驻车且电池功率为负时显示“充电中”。
- 告警按严重程度排序，最多绘制三条。没有可用车辆读数时遥测条和告警都不绘制；解码器没有输出时仍然没有整帧可发。
- 叠加发生在主机编码出帧后的 RGBA 像素上，仪表固件无需改变协议：仍接收并显示同一个 1280×480 RGBA 帧流。

该部分已通过模型/阈值/映射单元测试，并在模拟器上验证 GL 叠加着色器随采集器编译初始化、首次遥测探测日志和 TCP 连接正常。模拟器没有 LingFans 车辆 Provider，日志实际为 `telemetry waiting for fresh vehicle readings`；因此没有把任何合成车辆值画进视频，也尚未在真车上验证实际读数、中文 Canvas 字形、像素叠加观感与 GPU 帧率。

## 显示模式与 HUD 内容分离

主机侧新增纯 Kotlin 策略 `ClusterProjectionMode` / `ClusterHudOverlayPolicy`，让同一真实视频采集器按当前来源决定能叠什么，不再把所有模式的遥测条都画进去：

| 模式 | 遥测条 | 告警 | 设计约束 |
|---|---|---|---|
| `ULTRA` | 无 | 仅 `CAUTION` / `CRITICAL` 的前三条 | iPhone 原生仪表负责速度、挡位、电量等；主机只补充安全告警，避免重复显示 |
| `NAVCAST` | 有新鲜可显示字段时显示 | 含 `INFO` 的前三条 | 普通导航投屏没有原生仪表 HUD，可叠完整遥测和告警 |
| `NATIVE` / `FALLBACK` | 无 | 无 | 原生仪表或回退界面时不重复绘制 |

渲染缓存现在以“实际要画的内容”作为键：数据刷新但策略结果为同一个内容对象时，不重画 Canvas / 不上传纹理；空叠加直接返回无纹理。`ClusterHudCapture` 每解码帧只调用一次 `upload`，删除旧的两处重复调用；当前 Hplay 的 Ultra 会话入口显式传入 `ULTRA`。该工作只改变主机侧 HUD 内容策略，没有合成地图/车辆数据，也没有把 HUD 挪入仪表固件。

### 主机侧租约仲裁与运行时 HUD 切换

新增纯 Kotlin `ClusterSourceLeaseArbiter`：时钟可注入，支持 `acquire(mode, sourceId, leaseMs)`、续租、`release(sourceId)` 与 `poll()`。`ULTRA > NAVCAST > NATIVE`，无活跃租约回到 `NATIVE`；同一 mode 只保留一个来源，新租约替换旧来源，同一来源的续租保持代数稳定。租约到边界立即失效；`generation` 只在选中的 mode/source 改变时递增，用于驱动后续控制帧去重。`NATIVE`/`FALLBACK` 是输出态，不允许申请；空 source、超过 64 字符的 source、小于 1000ms 的租约明确抛参数错误且不改变状态。新增 `ClusterLeasedFramePublisher` 作为仲裁与帧入口之间的租约门控适配器：只有当前选中的来源调用 `submit(source, frame)` 才会转交注入的 `ClusterFrameConsumer`（`ClusterFrameSender.offer` 正好符合该签名），低优先级、过期、已被替换或未知来源的帧被丢弃，并分别统计放行、非当前来源丢弃、底层拒收。已用 7 项单测验证 NAVCAST→ULTRA 抢占时旧源停发、释放后恢复、边界过期、同模式替换、无租约和无帧长错误。当前它提供可接入的门控层，**尚未接入现有 Hplay/发送端生产路径，未替换各自独立的 10004 端口所有者，也未定义 NATIVE 时清屏的控制帧**。

`ClusterHudCapture` 可通过线程安全的 `setProjectionMode` 在已解码帧之间切换叠加策略，不需要重建 Surface；`ClusterHudOverlayRenderer` 的缓存键升级为 `(mode, 实际叠加内容)`，因此即使遥测快照数值不变，模式从 ULTRA 切到 NAVCAST 也会立即重绘，内容与模式都相同时才复用纹理。这个入口只改变 HUD 叠加策略，上游会话所有者和视频发送仍由现有调用方管理。

验证：`ClusterHudOverlayPolicyTest` 8 项、`ClusterSourceLeaseArbiterTest` 10 项、`ClusterLeasedFramePublisherTest` 7 项全部通过；全量离线 Gradle 为 shared **354 tests**、common **18 tests**，0 fail/error/skip，APK 重新编译成功（38,928,716 字节，SHA-256 `51e97423d98147aca1c15f23554e5af8a0997559a71f687e1099fb667e957965`）。

## 在 Android 模拟器上实际跑到的位置

- API 33 arm64 `wuling_capture_api33` 上安装并启动了新构建的 debug APK。
- 打开持久化的 `cluster_ultra_enabled=true` 后重启应用，日志出现：
  `ClusterHud: ClusterHudCapture ready 1280x480 stride=5120 port=10004`
  及 `ClusterLink listening on 0.0.0.0:10004`。
- 从主机经 `adb forward tcp:10004 tcp:10004` 连上 10004，应用日志出现 `ClusterLink instrument connected`；未收到解码帧时连接保持且无伪造数据。
- 最终构建同样实跑通过：`ClusterHudCapture ready 1280x480 stride=5120 port=10004`、`ClusterLink listening on 0.0.0.0:10004`、`telemetry waiting for fresh vehicle readings`；主机经 adb forward 连入出现 `instrument connected`，在无解码帧时等待 1.6 秒未收到任何字节。
- 首次测试使用占用 10004 的旧应用时新桥明确报绑定失败；停掉占用端口的旧应用后正常启动。因此实机上请先停用同时监听 10004 的应用（旧小菱助手的 Instrument 服务或全屏地图发送端不能并行占用该端口）。

### 尚需实机完成的验证

本机没有连接真实 iPhone、MFi 配件或五菱仪表，**没有在本机端到端验收 CarPlay Ultra 实车画面**。已确认的是代码接线、APK 构建、单测、模拟器里的 GL 离屏采集器初始化与实际端口接受连接。还需在车上确认：

1. 所用 iPhone、系统及现有 MFi/xcertplay 会话确实协商并发出 type111 的 Ultra 仪表内容；普通 CarPlay 会话可能不使用该流，不能拿主屏画面当 Ultra 已跑通。
2. 真实硬件 MediaCodec 对 type111 的输出能触发采集回调；观察日志 `ClusterHudCapture frame=...`。没有这条日志就是未收到解码帧，而不是本机在显示地图。
3. 真实 GPU 的 RGBA 通道顺序/色彩范围/扫描方向和每帧读回性能；若颜色异常需要按设备实测调整 shader，当前不能凭实车颜色宣称已验证。
4. 长时间运行、手机断线重连、Activity 退后台/被杀与仪表重拨。手机端目前依赖前台 Activity 保活，尚未改为独立前台服务。
5. 认证配件、车辆数据向 iPhone 的 Ultra 原生交互不属于已完成范围。车辆遥测/告警已实现为接收端主机侧 HUD（叠加在发给仪表的帧上），不是写回 iPhone 的 Ultra 原生车辆数据协议，也没有读取或更改整车控制器设置。

## 固件配合与当前链路约束

配套仪表固件修改位于 `五菱仪表/tools/仪表全屏地图固件`、`outputs/仪表全屏地图固件` 与 `五菱仪表/可刷固件`：复用旧 TCP 连接，新增 ARM 接收器解析同一 WLK-FMAP v2 协议，把完整帧写入三份 1280×480×4 帧缓冲并清 cache。旧 v1 裸帧固件/发送端彼此不兼容。

v2 已处理 TCP 任意分片、半帧断线、重连新序号 offset=0 无条件下开始新帧、重复 offset=0 覆盖、越序分片跳过并恢复；不会把半帧计为完成或清 cache。逐 payload CRC、前向纠错和车规可靠性、实际刷新带宽未实现/验证；TCP 校验和保护传输但无应用层端到端像素摘要。当前为台架候选，不能描述为已通过车规/整车验收。

## 仍在目标中、尚未实现的部分

- 自动模式仲裁/切换（例如导航高德默认屏、普通 CarPlay 主屏和 CarPlay Ultra type111 之间按来源与租约切换）还没有完整的统一控制器；当前各自发送端互斥占用 10004，Ultra 开关在会话建立时决定是否接收 type111。
- 主机到仪表协议目前只承载整屏 RGBA 视频，没有音频包、音量/路由控制或仪表端音频解码。CarPlay Ultra 的认证会话/车辆信号回写由现有 xcertplay 基座能力决定；本增量没有实现把 iPhone 原生数据写回，也没有把 LingFans HUD 移到仪表固件绘制。
- 车辆读数/HUD 是主机侧基于新鲜只读遥测叠加到视频帧，缺 LingFans provider/实车读数时保持空白，未在实车验证。以上缺口意味着只要还以完整 Ultra 车规功能为目标，本轮增量就不能标成全部完成。

## 与普通 CarPlay 地图投屏的区别

原 `五菱仪表/tools/全屏地图配套手机端` 是把手机主屏录屏发送到 10004，用于普通 CarPlay 高德全屏地图；这次 Hplay 的 `cluster_ultra_enabled` 是 CarPlay 协议的第二显示流，由 iPhone 按仪表屏尺寸交给接收端，二者数据来源和功能层级不同。两条链路当前互斥使用 10004。


## 与 WulingClusterHub 多固件车机端联动（2026-12-26 适配，基座不改、按接口约定）

- **视频链路（WCV1，TCP 10020）**：Hplay `ClusterHudCapture` 新增可注入 `ClusterVideoPublisher`；
  `CarPlayHostActivity.ensureClusterHudCapture` 默认传入 `HubVideoWcv1Sender`，把解码+叠加后的
  1280×480 RGBA 帧编码为 Baseline YUV420 JPEG，以 WulingClusterHub 开放接口约定发送到本机 `127.0.0.1:10020`：
  `[u32 BE 0x57435631 "WCV1"][u32 BE metaLen][u32 BE jpegLen][meta JSON][JPEG]`，meta 为全屏
  `layerId=hplay_ultra, x=0, y=0, w=1280, h=480, zIndex=90, alpha=1, cornerRadius=0, visible=true`。
  基座 App 收到后作为全屏外部视频层合成并走统一 XG10 通道（10010/10011）发往仪表；3 秒无新帧自动过期，
  Hplay 结束采集关闭连接时基座立即撤层。旧 `ClusterFrameSender`（WLK-FMAP v2 10014）保留为默认构造兼容路径。
- **车辆数据链路（HTTP 10021）**：`common/.../cluster/WulingHubClusterTelemetrySource.kt` 读取
  `GET http://127.0.0.1:10021/state`（speedKmh/gear/soc/evRangeKm/lampWord1/uptimeMs/swVersion），
  `uptimeMs` 不前进/未初始化/坏 JSON 视为未知；`FallbackClusterTelemetrySource` 不可用时回退 `LingFansClusterTelemetrySource`。
- **明文 HTTP**：`automotive/src/main/res/xml/network_security_config.xml` 仅对 `127.0.0.1`/`localhost` 放开明文，manifest 引用。
- **构建/测试**：`./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :automotive:assembleDebug --offline` 通过：
  新增 `HubVideoWcv1ProtocolTest`（WCV1 meta/大端头/close 包 3 项）与 `WulingHubClusterTelemetryTest`（6 项）。
- **模拟器实测**：Hplay 日志 `Hplay cluster output: WCV1 client -> 127.0.0.1:10020 layer=hplay_ultra (1280x480 fullscreen)`、
  `ClusterHudCapture ready 1280x480 stride=5120 port=10020`、
  `WCV1 connected to WulingClusterHub 127.0.0.1:10020 (layer=hplay_ultra fullscreen)`、
  `ClusterHud telemetry speed=11 gear=D soc=78 range=126 alerts=[]`（来自基座 10021）；
  `netstat` 确认 127.0.0.1:10020 ESTABLISHED。真 iPhone/type111 实际解码帧仍需实车验证。

## CarPlay Ultra 原生表盘协议（Hplay 侧，基座不改）

在保留上面 WCV1 仪表输出与旧 showUI 场景回退的前提下，Hplay 侧又实现了 CarPlay Ultra 原生表盘所需的四层协议（参考 f-io/LIVI 公开实现，仅协议对照）：

1. **iAP2 主题资产识别**：`Iap2IdentificationConfig.themeAssetIdentifier = "44C9FA31EC:985:19.0"` 写入无线（group 2 → 字段 6）/ USB（group 1 → 字段 6）的 transport component，让 iPhone 识别车厂主题包。
2. **/info 主题声明**（`AirPlayThemeConfig` + `AirPlayInfoPlist`）：`displays` / `displayPanels` 中主屏 uuid=`Center_Display`、仪表屏 uuid=`Cluster_Display`；仪表 `properties=["showsInstruments"]`，`displayPlugins=[{uid:"Cluster_Display", videoStreams:["Cluster_Display"]}]`，并增加仪表旋钮 HID（`0x2a2a2a2e`）；`extendedFeatures` 增 `uiSync`、`vehicleStateProtocol`。SETUP 协商后第二次 /info 再带 `uiSyncInfo:{}` 与 `vehicleStateProtocolInfo`。
3. **SETUP 协商**（`AirPlaySession.handleSetup`）：只在 iPhone `features` 主动提出时 `enabledFeatures` 才回 `uiSync`（需已声明 theme+cluster）与 `vehicleStateProtocol`，并在会话上记录 `themeUiSyncOn` / `themeVehicleStateOn`。
4. **数据通道**（`CarPlayMediaEngine.onDataStream` → `UltraDuplexTunnel`）：
   - uiSync：`clientTypeUUID=07D9F906-8D64-4B54-A808-A20BCA2C51C2`；复位握手（RESET/RESET_COMPLETE）后由主机发 `ALLOW_LAYOUT_CHANGE`、`REQUEST_LAYOUT`（DigiRing `8BC9ABB1-CB20-595E-92BF-D8F099BF3515`/palette `green`，zone `BC653D68-76F1-5FC2-B2D5-2F1B78E72C90`→`DCA_Map` `5B5182A0-F0F6-5A8E-B108-D625D0FDC01B`）、`GIVE_FOCUS(tokenID=4711)`；跟随手机切换的布局/调色板/外观偏好（明暗切换时重发 REQUEST_LAYOUT）与焦点请求。帧为 OPACK `{<panel keys>, data: bplist(header)}`，命令 data 为内嵌 bplist。
   - vehicleState：`clientTypeUUID=3E2F3C61-AAD0-42CB-A8AA-BF22186DA62E`（高优先级 `FF4A6720-F2BE-4F56-A3E1-DB3B4E37D634`），插件名 `Hplay`、`pluginID=0`；外层 `{pluginID, pluginData: Data(opack(inner))}`，inner `{command, transactionID, values}`。支持 config/register/read/write/control 请求；`registerRequest` 后由 `UltraTelemetryBus` 推送 10021 遥测（车速 km/h + mph、P/R/N/D 挡位字母、电池 SOC/低电状态、续航 km/mile）为 `updateNotify`，高优先级通道存在时优先走高优先级通道。
   - 隧道加密：HKDF-SHA512 `DataStream-Salt<seed>` + `DataStream-Output/Input-Encryption-Key`，读=Output、写=Input；APTransportPackage 32 字节头 `asyN`/`cmnd`，`syNc` 包回同 token 的 `rply`；所有发送与加密在单线程队列上按序执行（非阻塞遥测线程）。
   - streamID 从 100 起（1=iAP 隧道、2=video settings、3+=remote control）。
5. **回退保留**：当 `uiSync` 未协商（旧 iOS/普通 CarPlay）仍按原 altScreen `showUI {uuid, maps:/car/instrumentcluster}` 选择地图场景；`uiSync` 已协商时不再发 showUI，避免把 iPhone 的原生表盘切回地图。

代码：`shared/.../ultra/{Opack,UltraUiSync,UltraVehicleState,UltraTelemetryBus,UltraThemeRuntime}.kt`、`shared/.../airplay/UltraDuplexTunnel.kt`、`AirPlayConfig/InfoPlist/Session/CarPlayMediaEngine/AirPlayHid/Iap2IdentificationClient`、`CarPlayHostActivity`（开关 `cluster_ultra_enabled` 统一控制主题声明、运行时、遥测发布与 WCV1 输出）。

状态：`:shared:testDebugUnitTest`（含 `UltraProtocolTest` 6 项、`AirPlayInfoPlistTest` 主题断言）与 `:common:testDebugUnitTest`、`:automotive:assembleDebug` 通过；真机启动无崩溃且 vehicleState 已吃到真实 10021 遥测（soc/挡位/续航）。**尚未在真 iPhone 上观察 SETUP proposed 是否含 uiSync/vehicleStateProtocol 与原生表盘出图**，手机连上后查 `logcat -s hplay-usb | grep -E "airplay ultra|cpUiSync|cpVehicle|cpTunnel|showUI|theme"`。

## 基座配合：L31 程序化主题在全屏层上的让位

基座不参与 CarPlay 协议（/info、SETUP、uiSync、vehicleState 全在 Hplay），它只按 WCV1 合成 111 画面；但当前激活的 `preset_f510s_amap_nav_vector`（L31 双翼程序化主题，`usesL31SafetyTopBar=true`）的合成路径此前会在普通视频层之后无条件再画左翼车速（`drawWidgets`）和完整安全顶栏（`renderSafetyOverlay → L31AuroraWingRenderer.drawTopBar`：底图、时钟、挡位、驾驶模式、日期、分隔线、45 灯），与 V2 主题的 `lampOnlySafety` 不一致，会把原生表盘上方盖住。

基座侧最小改动（`/tmp/wuling_pr`，3 个文件，不新增开关/协议）：
- `ClusterCompositorEngine`：L31 路径读取 `videoManager.hasFullscreenLayer()`；全屏不透明外部视频层存在时跳过 `drawWidgets`（车速/驾驶辅助叠层），`renderSafetyOverlay(..., lampsOnly = true)`；无全屏层时行为完全不变。
- `ThemeCanvasRenderer.renderSafetyOverlay`：新增 `lampsOnly` 参数，仅对 L31 生效，LEGACY/V2 路径原有 `lampOnlySafety` 不变。
- `L31AuroraWingRenderer.drawTopBar`：新增 `lampsOnly`，为 true 时不画底图/时钟/挡位/模式/日期/分隔线，只画 `drawSafetySlotsLocked` 的活跃法规安全灯，完整性检查（缺图告警）保留。

复用已有 `hasFullscreenLayer()` 判定，因此不区分来源：CarPlay Ultra 原生表盘与旧 111 全屏地图投屏同样只保留安全灯；无外部视频层时主题原样渲染。已验证：`:core-theme:testDebugUnitTest`、`:core-renderer:testDebugUnitTest` 通过，`:app:assembleDebug`（NDK 参数 `-Pcluster.ndkVersion=27.0.12077973`）构建成功并装车（包名 `org.wulingcluster.hub`，安装后需 `am start-foreground-service -n org.wulingcluster.hub/.ClusterHubService` 拉起服务，10020/10021 端口恢复监听）。


## 真 iPhone 实测结论：仪表画面由谁渲染（2026-12-28）

真机连接后的日志与抓帧确定了 CarPlay Ultra 仪表流的分工：

- `requestLayout` 无论带哪些 `activeComponents`（6 个 zone 全量完整 UUID、短 ID、仅 `Zone1→DCA_Map` 都试过），iPhone 的 type 111 视频里**只有实时内容卡片（高德/苹果地图卡片，落在 DigiRing `Zone1` 的 `[660,120][600,480]` 位置）**，`Speedometer`/`Tachometer`/`OutsideTemperature` 等表盘组件从未出现在 iPhone 发来的视频中。
- 手机收到 `configRequest` 后回了 `configResponse` 就结束，没有发 `registerRequest`/`readRequest`，即 iPhone 不通过 vehicleStateProtocol 驱动车机侧或自己绘制表盘。
- 公开真车验证的两个实现结论一致：gautch29/linux-headunit 文档写明 “signed cluster scene with live Apple Maps video between local gauges”（表盘由车机按主题包场景本地渲染，iPhone 只提供中间地图视频）；LIVI README 写明 “The Dashboard is LIVI's own instrument cluster”（仪表是主机自己的渲染，`projection/theme_catalog.rs` 也只把含 `DCA_Map` 的 zone 放进 `requestLayout`）。
- 也就是说：CarPlay Ultra 的设计是**仪表表盘由车辆/主机按其主题包（Cluster_Display 布局 + 调色板 + 车辆信号）绘制**，iPhone 负责原生主屏与仪表里的苹果内容卡片；第三方车机没有 OE 仪表图形栈时，表盘只能由主机侧实现，或在仪表上只显示 iPhone 原生内容。

按此结论与最新要求（不要主机自绘表盘），Hplay 当前行为：

- `ClusterProjectionMode.ULTRA` 下 `ClusterHudOverlayRenderer` **不再绘制任何车速表/功率表/卡片**，只叠加少量告警图标（来自 `ClusterHudOverlayPolicy` 的 CAUTION/CRITICAL，圆形 `!` 徽章，最多 3 个），其余像素完全保留 iPhone type 111 原画面（地图/内容卡片）。
- 保留了为原生渲染做准备的协议能力：`uiSync` 复位/布局/调色板同步（手机切主题时 `UltraThemeRuntime.sceneLayoutId/scenePalette` 会记录手机上报的 layoutID/paletteID）、`vehicleStateProtocol` 目录与真实 10021 遥测推送（车速、档位、SOC、续航、功率、驾驶模式、总里程；见 `UltraVehicleState`），以及 `AirPlayThemeConfig.activeComponents`（当前为 `Zone1→DCA_Map`）。
- 娱乐主屏：Ultra 固定声明/协商 1920×720（`createAirPlayConfig`），`applyUltraVideoFit()` 在 `videoPane` 内按 1920:720 等比居中放置视频与触摸层（`CarPlayTouchMapper` 用触摸层自身尺寸归一化），窗口尺寸变化（含菱粉桌面画中画/分屏）时通过 layout 监听与 `applyDisplaySize` 重新适配，不拉伸、不超出容器、触摸与画面一致；非 Ultra 模式保持 `MATCH_PARENT` 原行为。
- 真机日志确认：`cpUiSync reset/complete`、`phone layout 8BC9ABB1-... palette orange`、`vehicleState(vehicleHigh/vehicle) stream listening`、`configResponse 7090B`、`ClusterHud telemetry speed=0 gear=P soc=72 range=103 power=0kW/0% alerts=[charging]`、`WCV1 frame=...` 正常；`cluster_1280x480.png` 与 iPhone 原画面一致（地图卡片居中，无主机绘制的表盘）。

## 主机自适应与多主题仪表场景（2026-12-28 晚）

在真机上确认「仪表表盘属于主机侧主题场景」之后，按最新要求补齐两块：

### 1. 娱乐主屏与普通模式一致自适应
- `createAirPlayConfig`：Ultra 不再把主屏固定成 1920×720。主屏走与普通 CarPlay 完全相同的路径（`size.width/height` → `CarPlayDisplayScale.apply` → 物理尺寸 / `viewAreas` / `safeArea`），仅仪表盘（`cluster`）保持主题包的 1920×720 画布。
- `applyDisplaySize` / `displaySizeForWindow`：去掉 Ultra 特判，窗口尺寸变化（全屏、分屏、菱粉桌面画中画）重新协商 CarPlay 分辨率，或按已学习窗口尺寸复用，和普通模式一样。
- `applyUltraVideoFit`：不再做 1920:720 居中留黑边，视频与触摸层始终 `MATCH_PARENT` 填满 `videoPane`，与普通模式一致；触摸坐标按触摸层矩形归一化，因此画面与触摸天然对齐。

### 2. 仪表按 Ultra 主题包的 6 个布局渲染并随主题切换
- 新增 `UltraThemeCatalog`：主题包 `Cluster_Display` 的 6 个布局 UUID → DCA_Map zone/component 映射（Cobranded、DigiRing、Modular、DigiBandWithTicks、DigiBand、MapsMedia）。
- `UltraUiSync` 收到手机主题选择器的 `START_LAYOUT_TRANSITION` / `PALETTE_CHANGE` 时，同步更新当前 `wanted` 布局（含该布局的 DCA_Map zone），后续 appearance 变化重发 `requestLayout` 不会退回旧主题；`UltraThemeRuntime.sceneLayoutId/scenePalette` 记录实时选择。
- `ClusterHudOverlayRenderer` 按 `layoutID` + `paletteID` 绘制对应本地场景（1280×480，几何取自主题包 1920×720 的 2/3）：
  - DigiRing：双圆环（刻度 + 弧进度）+ 地图卡片留空（440..840 × 80..400）+ 底部里程条。
  - DigiBand / DigiBandWithTicks：圆环改为粗光带（后者带刻度），同几何。
  - Cobranded：单粗强调色外环、无刻度极简表盘。
  - Modular：左右圆角矩形卡片（x 20..420 / 860..1260, y 31..400），左速度+档位，右功率条+电量续航。
  - MapsMedia：全屏地图场景，左右改为半透明窄胶囊卡（x 24..262 / 1018..1256），中间完全留空给 iPhone 全屏地图，底部紧凑里程条。
  - 配色随 `paletteID`：orange/green/blue/midnight/red/rose/yellow/starlight/multicolor/vibrant/white 等映射到强调色；回收功率统一绿色。
- `ClusterHudCapture`：新增 `layoutProvider` / `paletteProvider` 并在每次合帧时读取（手机切主题后下一帧即切换），场景样式变化会打日志 `scene style=... palette=... layout=...`。

## 修正：仪表物理分辨率 1280×480（读基座数据）与 MapsMedia 底部栏

- 基座 WulingClusterHub 的 `StandardVehicleState`（10021 `/state`）明确给出 `screenWidth=1280`、`screenHeight=480`（XG10 / F510S / F510C 全部为 1280×480，WCV1 图层与主题画布也都是 1280×480）。Hplay 之前把发给 iPhone 的仪表面板声明成主题包参考画布 1920×720 是错的。
- 现在 `WulingHubClusterTelemetry` 解析 `/state` 的 `screenWidth`/`screenHeight`，经 `ClusterHudSpec.updateClusterSize()` 更新；`createAirPlayConfig` 的 `cluster` 面板直接使用该值（默认 1280×480）。主题包 `Cluster_Display` 布局里的 1920×720 坐标只是参考画布，iPhone 会按面板 1280×480 缩放渲染（2/3），与本地表盘绘制坐标一致；`glReadPixels` 与 WCV1 发送仍为 1280×480 原始帧。
- MapsMedia（全屏地图）布局：按主题包定义，地图 `DCA_Map` 铺满 1920×720，`BottomBar` 位于 `[0,514]→[1920,720]`（1280×480 上 y=343..480），底部 206px（≈137px）是留给本地信息栏的。删除了之前错误放在左右的半透明卡片，改为底部全宽信息栏：左「时速+档位」、中「功率 kW+功率条」、右「电量%/续航+电量条」、最右「总里程+动力/模式」，地图上方区域完全保留给 iPhone。

## 方向盘切页（Ultra 集群旋钮）+ 六主题 Apple 风格收尾（2026-12-29）

### 1. 方向盘切页：基座零改动，Hplay 侧桥接
- 基座 WulingClusterHub（`82be949`）已经具备分页能力：`F510sAdapter` 从整车包 `curPage` 循环步进推导 `pageDirection(prev,cur)`（+1 下翻 / -1 上翻），`ClusterHubRuntime.dispatchPageKeyToOpenBus` 通过 `TelemetryWsServer.broadcastPageKey` 在 `127.0.0.1:10021` 的 `/telemetry` WebSocket 广播文本帧 `{"type":"page_key","prevPage":..,"newPage":..,"direction":±1}`，同时发 AIDL 回调与 `org.wulingcluster.broadcast.PAGE_KEY` 应用内广播。**不需要改基座**。
- CarPlay Ultra 侧的逻辑（对照 LIVI `livi-cp`）：仪表中央内容（地图 / 音乐 / 行程 / 胎压等 `cluster_content`）由**集群旋钮 HID 设备 `0x2a2a2a2e`（CLUSTER_KNOB）**翻转——`StackCmd::NextClusterContent` 发 `hidSendReport`（uuid `2a2a2a2e`, `hidReport [0,0,0,1]` 即 wheel=+1），随后 `[0,0,0,0]` 复位。Hplay 的 `AirPlayInfoPlist` 已在 `theme != null && cluster != null` 时声明该 HID 设备，`AirPlaySession.sendHidReport` 也有同款 event 命令。
- 新增 `common/.../cluster/WulingHubPageKeyClient.kt`：独立线程手写 RFC6455 客户端连接 `ws://127.0.0.1:10021/telemetry`，只解析 `type=page_key` 帧的 `prevPage/newPage/direction`，回调 `onPageKey`；断线 1.5s 重连。
- 链路：基座 page_key(direction) → `WulingHubPageKeyClient` → `CarPlayHostActivity`（`ensureClusterHudCapture` 启动、`releaseClusterHudCapture` 停止，日志 `[cpHid] steering page_key prev=… next=… direction=… sent=…`）→ `CarPlayController.sendClusterKnobTurn(direction)`（走触摸下发队列保序）→ `AirPlaySession.sendClusterKnobTurn`（wheel=±1 报告 + 释放报告，日志 `airplay cluster knob turn=…`）。

### 2. 七个 Cluster_Display 场景的 Apple 风格重绘（1280×480）
- `ClusterHudOverlayRenderer` 按主题包 6 布局重写：
  - Cobranded：左右粗环带（外 196 / 内 120，270° 弧），环带内刻度与数字，已填充部分为强调色带、刻度/数字反白深色，红线区红色。
  - DigiRing：外圈细刻度环 r197 + 标签 r170，内盘 r126，强调色**扇面（wedge）半透明填充**（内盘→刻度环）+ r148 细弧进度，multicolor 用 SweepGradient。
  - DigiBand / DigiBandWithTicks：r170 粗圆头弧带（轨道为 ui 色 0x30 透明度），可选 0..48 外圈刻度，底部开口处细弧显示电量；无刻度也可用。
  - Modular：两张圆角卡（LEFT_CARD 20,31,420,400 / RIGHT_CARD 860,31,1260,400，圆角 37），左卡时速大数字 + 速度条 + 电池续航 + SOC 条 + P/R/N/D 档位 + 驾驶模式；右卡功率大数字 + 中位零刻度对称功率条 + 电量/续航 + SOC 条 + 总里程/动力类型。
  - MapsMedia：y≥343 深色渐变底栏（顶部 1.2px 高光），左电池+续航+电量条+本地 tell-tales 图标，中左 P/R/N/D 档位高亮，中时速大数字+单位与总里程，右模式/动力类型/充电 + 对称功率条 + 功率值，右上时钟；上方完全留给 iPhone 全屏地图。混动（PHEV）底栏左侧改为两行：纯电续航+SOC 条、燃油续航+油量条与 n/8 格数；纯电（EV）只显示纯电续航与电量并标注「纯电」。
- 头部右上显示 `/state` 的 `clockText`（除 MapsMedia），底部居中 `总里程 · 动力类型`（除 MapsMedia），顶部居中告警胶囊仍保留（CAUTION/CRITICAL，最多 3 条）。
- 配色：orange `#FF6B2C`、yellow `#F7D24B`、green `#6FCF8B`、blue `#5EA9E6`、midnight `#7E93DD`、red `#FF5A4F`、rose `#E89CB4`、starlight `#E6DFD3`、vibrant/white `#F2F5F7`、multicolor 7 色渐变（条用 LinearGradient、弧用 SweepGradient）；动能回收统一青色 `#4FD8C8`。
- 遥测采样 1000ms → 500ms，`ClusterTelemetrySnapshot` 新增 `clockText`（`^\d{1,2}:\d{2}$` 校验）。
- 右表盘使用「功率 %」（-100..250，红线 120，上限 150）而非转速：基座 `/state` 暂无 RPM 字段，待基座提供后再替换。

## 仪表投屏方式改为用户三选一（2026-12-28 夜）

设置里原来的单个开关「五菱仪表 CarPlay Ultra 投屏」改为「五菱仪表投屏方式」三选一（`ClusterCastMode`，持久化键 `cluster_cast_mode`，旧键 `cluster_ultra_enabled=true` 自动迁移为 Ultra）：

| 模式 | 声明内容 | iPhone 行为 | Hplay 本地 |
|---|---|---|---|
| 关闭 `OFF` | 不声明仪表副屏（`cluster=null, theme=null`） | 普通单屏 CarPlay | 不启动采集 |
| 导航视频直投 `MAPCAST` | 声明 1280×480 副屏 + 主题面板树（`theme=AirPlayThemeConfig()`，`ultraThemeProtocol=false`），SETUP 不启用 uiSync / vehicleStateProtocol，不声明 cluster knob HID | 经典回退路径：type 111 流 + `showUI` 地图（高德/苹果地图全屏），任意 iPhone 可用（不要求 Ultra 能力） | `NAVCAST`：只叠 chips/告警，不画主题场景，不启动方向盘切页客户端；基座原生 HUD 可叠在视频上 |
| Ultra 主题 `ULTRA` | 同前：面板树 + uiSync / vehicleStateProtocol + cluster knob HID | 手机选主题（uiSync layout/palette），111 只给地图层/中央卡片 | `ULTRA`：按主题 6 布局自绘 + 方向盘 page_key → cluster knob 旋钮 |

- `AirPlayConfig.ultraThemeProtocol`（默认 true）：仅控制 SETUP 是否协商 Ultra 主题协议、`/info` 是否声明 cluster knob HID；`theme` 仍用于面板树/`displayPlugins`，从而 MAPCAST 下 iPhone 依旧往 111 推流。
- `AirPlayPersistence.loadClusterCastMode/saveClusterCastMode`（旧 `load/saveClusterUltraEnabled` 保留为迁移包装）。
- `CarPlayHostActivity.clusterCastMode` + 派生 `clusterUltraEnabled`（是否声明仪表）/`clusterUltraThemeEnabled`（是否 Ultra 主题）：`ultraThemeRuntimeOrCreate`、`theme`、`AirPlaySession` 初始 `projectionMode`、方向盘 page_key 客户端都只在 `ULTRA` 生效。
- 说明：照片里「READY P R N D 经济+ / 0 km/h 速度翼」那套 HUD 是基座原生主题画的；一旦 Hplay 以全屏不透明 WCV1 图层送帧，基座会按 `hasFullscreenLayer()` 自动隐掉它的自绘 HUD 只留法规安全灯——所以 MAPCAST 下若想保留基座那套 HUD，需要基座侧不把它当全屏不透明层（本轮未改基座）。

## 修正：Ultra 逻辑画布固定 1920×720（2026-12-29 晚，推翻“1280 声明会被缩放”假设）

### 现象与根因
- 仪表：真机调试帧（`/data/data/com.hpplay/files/debug_frames/cluster_1280x480.png`，1280×480）显示 DigiRing 的 `Zone1` 导航卡片出现在 x≈660..1280、y≈120..480，与主题包 `Cluster_Display` 的 `Zone1 [[660,120],[600,480]]` 原始 1920×720 坐标**1:1 对应**，右侧/底部各被裁掉 1/3。表现为：MapsMedia 全屏地图偏右、只看到“全览”缩略图；Modular 中间 Zone1（地图/音乐）完全不见；DigiRing 圆环位置错乱。
- 主屏：用户在 1920×1080 的 16:9 窗口中看到主题场景只画在左上角 1920×720 区域，下方大片黑；即 Ultra 场景（`Center_Display` 在主题包中同样硬编码 `size [1920,720]`、density 157、`primaryContentArea [[0,0],[1920,720]]`）按 1:1 绘制，不随声明的像素尺寸缩放或重排。
- 结论：**CarPlay Ultra 主题画布（Center_Display / Cluster_Display）是主题包内置的固定 1920×720 逻辑空间，iPhone 不会按我们声明的不同分辨率重排或缩放**（与 addioCable / linux-headunit 等第三方实测一致：「两个 Ultra 逻辑流都是 1920×720，1280 宽的流右侧已被手机裁掉」）。因此之前「声明 1280×480 让手机自己缩放 2/3」的假设不成立，必须由 Hplay 本地做缩放/适配。

### 修复
1. **仪表（`ULTRA` 模式）**：`createAirPlayConfig` 的 `cluster` 改回声明主题参考画布 `THEME_REFERENCE_WIDTH/HEIGHT = 1920×720`（物理宽按 density 157 计算 ≈ 311mm × 117mm）。手机端给出完整 1920×720 主题场景（含完整 Zone1、全屏地图居中）；`ClusterHudCapture` 的 GL 离线管线以 `glViewport(0,0,1280,480)` + 0..1 纹理坐标把 1920×720 自动缩到面板 1280×480，叠加层 `ClusterHudOverlayRenderer` 按 `width/1280`、`height/480` 绘制，坐标与手机场景 2/3 缩放后对齐（此前六主题绘制几何本就取自主题包 1920×720 的 2/3）。`MAPCAST` 导航直投仍声明基座真实 `screenWidth/Height`（1280×480），1:1 全屏地图。
2. **娱乐主屏（`ULTRA` 模式）**：主屏同样声明 1920×720（`Center_Display` 主题画布，density 157），由 Hplay 本地适配到实际窗口；普通模式与 `MAPCAST` 仍按窗口真实尺寸自适应（`CarPlayDisplayScale`/安全区照旧生效，Ultra 模式下安全区按 1920×720 全屏）。
3. **新增「Ultra 中控屏适配」设置**（`UltraMainFitMode`，键 `ultra_main_fit_mode`，默认 `FILL`）：
   - 铺满屏幕 `FILL`：1920×720 拉伸到整个 `videoPane`（触摸层同矩形，`AirPlaySession` 按 1920×720 归一化，画面与触摸一致）。
   - 等比居中 `FIT`：保持 8:3 比例居中，左右或上下留边（16:9 屏为上下留边），触摸层与视频同矩形。
   - 窗口尺寸变化（全屏/分屏/菱粉桌面画中画）与切换设置后均通过 layout 监听与 `videoView?.post { applyUltraVideoFit() }` 立即重新适配。
4. **调试帧（历史行为，现已移除）**：旧版在第 60 帧、每 300 帧和布局变化时落盘；当前仅在显式调试抓图时输出 `debug_frames/cluster_1280x480.png`，避免正常渲染线程被 PNG 编码阻塞。

### 待真机验证
- 装最新包连接后确认 `/info` 两路均为 `widthPixels=1920, heightPixels=720`、`video SPS type=111 width=1920, height=720`；仪表六主题（MapsMedia 地图居中 + 底栏、Modular 中央地图/音乐卡片、DigiRing 环与扇面）；主屏 FILL/FIT 观感与触摸；方向盘切页 `[cpHid] steering page_key`。

## 真机复测（2026-12-29 07:37 包）与两处跟进

- 复测通过：主屏/仪表两路 `/info` 均 1920×720，111/110 流 SPS 均 `1920×720`；DigiRing 仪表帧完整（左右圆环 + 中央高德地图卡片居中，不再偏右/被裁）；主屏 16:9 窗口内 Ultra 场景完整（左地图 + 右转向卡/音乐卡）。`[cpHid] steering page_key` → `airplay cluster knob turn=-1` 链路正常，方向盘切页可用。
- **主屏适配默认改为「等比居中」**：Ultra `Center_Display` 是主题包固定 8:3 画布，iPhone 不会按 16:9 重排（声明 1920×1080 时场景 1:1 画在左上、下方全黑），所以拉伸(铺满)会纵向变形。`UltraMainFitMode` 枚举改为 FIT 在前、`fromStorage` 缺省/未知值回退 FIT；设置项「Ultra 中控屏适配」可在「等比居中 / 铺满屏幕」间切换并立即生效。
- **方向盘切页后“只有地图、其他页空白”的原因**：主题包 `Cluster_Display` 的 `Zone1`（dca 轮播区）有两个 primary 组件——`DCA_Map`（iPhone 自身渲染，即地图卡片）与 `DCA_ADAS`（槽位 `inputStream: adasView`，需要车端提供 ADAS 视频流/图形）；另有 `RequestContent_Zone1` overlay（由车端通过 vehicleState `cluster content` accessory 推送内容，如 `widget://?identifier=com.apple.tires` 等 Apple 原生小组件）。旋钮 HID 让 iPhone 在 `DCA_Map` 与 `DCA_ADAS` 两页间轮播，五菱基座没有 ADAS 数据/视频流，Hplay 也未实现 `cluster content` accessory，所以切到 ADAS 页时 111 流只剩主题背景（等高线纹理），表现为空白页。要继续补内容需在 Hplay 侧实现车端 ADAS 视图流或 vehicleState cluster content 小组件（尚未实现）。

## 基座车况数据接入 vehicleStateProtocol（2026-12-29 08:02 包）

基座 WulingClusterHub `/state` 除车速/档位/电量等之外还有 TPMS、车身字 `carBodyWord`（门/尾门/灯光位）、`driverAssist`（ACC 设定车速、限速、车道偏离、后碰撞等）。Hplay 把这些字段解析进 `ClusterTelemetrySnapshot`（`tireKpa`/`tireAlert`/`carBodyWord`/`cruiseSetKmh`/`speedLimitKmh`/`laneDeparture`/`rearCollision`），并在 `UltraVehicleState` 补齐 LIVI 同款 accessory（iid 对应 Apple vehicleStateProtocol 目录）：

- **tires**（iid 2048, kind 0x0A000001）：四轮 `tirePressureKpa`(kPa, units 932) + `vehicleLayoutKey` + `tirePressureState` + `tireSensorState`（收到胎压即置 1=active）。
- **closures**（iid 4864, kind 0x0D000001）：`latchState` ×6（左前/右前/左后/右后门 + hood + trunk）；门位取 `carBodyWord` bit0..3，尾门取 bit4，hood 无数据保持 latched。
- **indicators**（iid 4608, kind 0x01900001）：左右转向灯（`carBodyWord` bit7/8）、后碰撞 proximity（`driverAssist.rearCollision` → 左右均置 warning=1）。车道偏离 `laneDeparture` 基座只有「红/黄」等级无左右侧，未映射到 laneKeepAlert，留 0。
- **driver assistance**（iid 5120, kind 0x0E000001）：`speedKMH`/`speedMPH`/`targetSpeedState`（有 `setSpeedKmh` 时置 3=active）/`speedLimited`。
- **cluster content**（iid 3072, kind 0x01200001）+ **cluster notifications**（iid 3328, kind 0x06000001）：含 zone1/zone2 的 request-content / temporary-content / dynamic-content-element 与 notice 服务；按 LIVI 的 popover 逻辑在仪表 Zone1 推送 Apple 原生小组件 URL——任一门/尾门开 → `widget://?identifier=com.apple.carBodyStatus`；胎压告警（`tireAlert>0` 或胎压不在 200..295）→ `widget://?identifier=com.apple.tires`；充电中 → `widget://?identifier=com.apple.charging`；否则清空（contentURL=""，on=false）。日志 `[cpVehicle] car opens/releases the popover …`。
- 真机确认：`configResponse 15705B` 被手机接受，随后 `registerRequest`（18 个 + 13 个 iid，8 个未设值）正常；日志收到 `tirePressureKpa = 251/251/259/256`、`tireSensorState = 1`。

附：高德地图在 CarPlay 仪表里默认显示「路线全览」而不是跟随导航，是高德自己的双屏设计（主屏/仪表一块显示全览、一块显示导航），在中控屏高德导航界面点「全览/导航」切换按钮（蚯蚓状图标）即可把导航视角切到仪表；苹果地图走 CarPlay Ultra 原生集群地图，所以直接 3D 跟随。

## 仪表 Zone1 第二页：车端 ADAS 视图（2026-12-29 08:15 包）

- 根因：主题包 `Cluster_Display` 每个布局的 Zone1 是 2 页轮播（`DCA_Map` + `DCA_ADAS`），`DCA_ADAS` 槽位类型为 `inputStream: adasView` —— 按 CarPlay Ultra 架构这页由车端提供 ADAS 画面，iPhone 只负责主题框架，所以之前旋钮切过去只有空白页/主题底纹。
- 基座 `/state` 的 `driverAssist` 块除已用字段外，还有完整真实辅助驾驶信号：`targetType/targetColor`（前车/货车/骑行者/行人/锥桶/客车及灰蓝黄橙红）、`leftLineType/leftLineColor`、`rightLineType/rightLineColor`（实线/虚线 × 灰蓝黄红）、`followingGap`（跟车 1–4 档）、`laneChange`（左/右变道）、`workingIndicator`（巡航/领航状态）、`takeover`、`memoryDriving`、`accState`、`frontCollision`、`speedLimitCode/Flash`、`laneDeparture`、`rearCollision`、`trafficLight`。
- Hplay 现在完整解析这些字段进 `ClusterTelemetrySnapshot`（`adas*`），方向盘切页时在本地维护 Zone1 页码（0 = 手机地图页，1 = 车端辅助驾驶页）并继续发送集群旋钮 HID（保持 Ultra 原生链路）。叠加层 `ClusterHudOverlayRenderer.drawAdasPage()` 在 Zone1 矩形（1280×480 下的 440,80–840,400，圆角 37）自绘 Apple 风格辅助驾驶卡片：
  - 顶部状态点 + 文案（领航辅助/巡航辅助/记忆领航/自适应巡航/辅助驾驶待机，取真实 `workingIndicator`/`memoryDriving`/`accState`/设定车速）；
  - 右上真实限速牌（`speedLimitKmh`，code≥2）；
  - 道路区：左右车道线按真实 type（实/虚）与颜色（灰/蓝/黄/红）绘制、前车按真实目标类型与颜色画图标、跟车档位决定前车距离、自车顶视图、变道箭头；无车道/目标时画雷达弧待机态；
  - 告警胶囊：接管提醒、前碰撞、后方碰撞、车道偏离；
  - 底部：真实四轮胎压（bar），右侧 ACC 设定车速 / 跟车档位；
  - MapsMedia（全屏地图主题）没有 Zone1 轮播页，保持手机全屏地图，不叠加该页。
- 调试：debug 包新增广播 `com.hpplay.DEBUG_CLUSTER_PAGE`：`--ei direction 1` 模拟一次切页，`--ei page N` 直接设定页码，`--es demo active|warn|standby|clear` 载入演示遥测并强制重绘落帧；`ClusterHudCapture.refreshFrameForDebug()` 可在没有手机帧时立即重绘并写 `debug_frames/cluster_1280x480.png`（真机已预览验证三种状态的卡片渲染）。
- 局限：基座 `driverAssist` 只在车端上报该块时非空（熄火/休眠时为 null），此时第二页显示“辅助驾驶待机/等待车辆辅助驾驶信号”，只展示真实胎压，不虚构车道或目标。

## 重连与车况有效性（2026-12-29）

- 主屏和仪表按流类型分别交接解码器；旧会话延迟关闭时不得注销新会话的画面、关键帧回调、布局同步或车辆数据通道。
- 车机在线或基座时间戳递增不代表车辆已启动。未启动时的读数不用于校准油量、验证灯光或判断真实续航。燃油刻度仍遵循基座 FuelGauge，不用燃油里程反推油量。有效零值显示空槽，缺失或超范围时不画进度条，不用固定比例填充图标。
- 上述保护与实车验收分开。待车辆启动并安全驻车后，对照原生仪表核验油量、油电续航、READY、灯光；再验证手机双流及窗口切换。

## 主屏自适应：面板与流分离试验（2026-12-29，实车部分验证）

`f3251ea2`，F510C / V4.1.39 / Android 9，21:09:55 开启自适应，21:10:02 至 21:11:42 约 100 秒两路仍有解码输出。主屏 110 编码与解码可见尺寸 1920×1080，但手机报告 `viewArea=1920x720@0,0`，截图中央采样底部 360 行非黑占比为零。仪表 111 完整 1920×720，uiSync、vehicleState 均已协商，MapsMedia reset 完成。**主屏原生全幅未通过。** 期间未观察到预期的主题回退，偏好读取失败，不能确认开关、调度或链路计时究竟是哪项导致。21:12:23 系统记录原进程退出，之后的解码记录属于另一进程，不能合并计算持续时长。

21:41 驻车安装上游正式签名基座 v1.0.2（10002），随后覆盖升级 Hplay 1.9.181（APK SHA-256 前缀 `445a48f6`）。21:42:06 手机仍返回 110 顶部 720 行、111 完整 720 行。`fallback=true transition=false`。21:42:22 控制消息距今 1753ms，UDP 心跳距今 16118ms，两路仍有近期解码，旧逻辑会因 UDP 超时跳过回退；新逻辑触发一次重连。21:42:31 两路恢复 1920×720，MapsMedia 同步完成。回退期间约 9 秒重建，不能视作无中断。此轮没有试验二次布局。

2026-12-29，F510C、官方基座 v1.0.2、Hplay `445a48f6`（shared 415 + common 30 项测试通过）：21:43:51 打开二次布局，预设 0 为 1920×1080、1 为 1920×720，先启动 1。21:44:01 两路均出图，MapsMedia reset 完成，110 编码 1080 行但有效区只有顶部 720 行，111 全幅 720 行。21:44:02 `updateViewArea index=0 written=true cseq=12`，未观察到对应响应，也未出现全幅新配置。21:44:18 仍 `fixed=true waiting=true attempted=true qualified=false`（controlMs=1444、udpMs=18023），回退；21:44:28 双路恢复，21:44:44 截图上下各 180 行为均匀背景。本次手机重排未通过；仅写入命令不代表执行。

后续本地候选（未装车）：保留两个签名面板 UID，110 视频及其独立插件 UID 使用 MAIN_UUID，111 插件和视频仍为 Cluster_Display。与早期把主面板 UID 一并改掉的方案不同，但仍有双插件停流风险。默认关闭，优先于二次布局；仅在驻车时验收两路有效区、近期解码、双协议和仪表采集，必须另查基座发送、实屏及触摸。

- 在五菱仪表投屏方式选择 `ULTRA`，打开「Ultra 主屏自适应（实验）」后保存重连。默认关闭。仅 Hplay 端变动，不改基座。关闭实验项使用已观察到双流的主题声明，主屏 1920×720 在 1920×1080 上等比居中，上下各留 180 行。
- 主面板 `uid=Center_Display` 不带插件，`initialVideoStreams[0].uuid`、主屏 display 和主屏 HID 都指向 `MAIN_UUID`；主面板与流像素尺寸一致，按当前容器、分辨率倍率、安全区和 Dock 配置请求。仪表保持 `Cluster_Display`、1920×720、唯一插件、旋钮、uiSync 与车辆状态协商，物理输出 1280×480。
- 主屏按解码输出可见尺寸等比适配，触摸层同矩形。若手机把黑带编码进画面，不把它当作适配成功。验收需看真实 UI 边缘、圆形图标、四角触摸、分屏重连及两路持续出图，不能只看 SPS 和 SETUP。
- 会话日志中查 `screen geometry type=110` 和 `type=111`。`coded=1920x1080 viewArea=1920x720@0,0` 表示仍按固定主题区出图；`viewArea=unknown` 表示没有可用的手机几何证据。即使报告全幅，也不能代替画面及触摸验收。
- 自适应启动失败时只重试主题几何，不持久化切换到地图直投。请求 Ultra 时不再向 111 补发经典地图 showUI。详细保护条件见 `wuling-cluster-theme-logic.md` §6.1。

- 固定 MapsMedia 布局不再强制丢弃本地切页选择。方向盘切换歌曲、胎压、行程等卡片时，手机保持地图页，底部车速与车况区域不被卡片覆盖。收到真实 111 画面后才允许在近期纹理上按键重绘；重绘不会刷新解码计时。是否改善实际帧率仍需实测。

### 本地验证范围（2026-12-29）

- shared 409 项、common 30 项单测通过；车机 debug APK 构建和签名、对齐检查通过。测试涵盖 1920×1080、1280×720、960×720、854×480 和恢复全屏的声明、按流选择解码尺寸、等比悬浮窗复用条件、旧会话退出与 Ultra 通道交接。
- 这些是本地测试，不是 iPhone 出图证明。异比例分屏仍需重建会话，期间不能保证仪表无中断。待测：110 实际内容区、Dock 和四角触摸、111 持续输出及 uiSync、分屏恢复和真实帧率。

### 历史 A/B：面板名与视频 UUID 同时改动（19:32，以下为旧版记录）

- 调研结论（LIVI discussion #413 / issue #62、addioCable v1.2.48、linux-headunit）：CarPlay Ultra 签名主题硬编码 `Center_Display` 为 1920×720（8:3）、`Cluster_Display` 为 1920×720，iPhone 不会按声明分辨率重排成 16:9；开源项目里没人做出 16:9 的 Ultra 主题主屏，addioCable 的做法是屏幕不匹配时主屏降级到普通 CarPlay（Apps）自适应模式。
- 2026-12-29 08:28 曾把主屏改成普通 CarPlay `MAIN_UUID`、只让仪表保留 Ultra 主题，**真 iPhone A/B 证实该混合声明不可用**：
  - `MAIN_UUID` 主面板不带 `displayPlugins`：主屏 110 首帧后约 5 秒停发（黑屏），111 正常。
  - `MAIN_UUID` 主面板带 `displayPlugins`（`uid=uuid, videoStreams=[uuid]`）：主屏 110 变成完整 16:9 普通 CarPlay 自适应画面，但无论仪表带不带 plugin，111 约 5 秒后停发（只出一帧后不再解码）。
  - 去掉整个 `displayPanels`：主屏 110 正常，111 同样约 6 秒后停发。
  - 只声明仪表面板（不声明主面板）：主屏仍黑。
  - 这些是当时特定面板和插件组合的观察，不证明协议只允许一个插件，也不能仅凭解码停止判断手机停发。以下拉伸实现是已弃用的历史记录，当前兼容路径等比居中。
- 正式实现（已恢复并全屏适配）：主屏 `Center_Display` + 仪表面板 `Cluster_Display`（仅仪表面板带 `displayPlugins`），110/111 双流均连续约 20fps；主屏和仪表都声明主题包 1920×720 画布（density 157 物理尺寸）。物理主屏是 1920×1080：主屏视频与触摸层在 `videoPane` 内 `MATCH_PARENT` 铺满（把 1920×720 主题场景纵向拉伸 1.5 倍铺满 16:9，不再留底部黑带），触摸按触摸层矩形归一化后由 `sendTouch` 乘回 1920×720 显示坐标，线性映射保持对齐；仪表 1920×720 → `ClusterHudCapture` 缩放 1280×480 输出。
- 相关代码：`CarPlayHostActivity.createAirPlayConfig()` 的 `theme = AirPlayThemeConfig()`（默认 `mainDisplayUuid = "Center_Display"`），Ultra 主题下主屏声明 `THEME_REFERENCE_WIDTH×HEIGHT`（1920×720）；`applyUltraVideoFit()` 将主屏视频/触摸层铺满 `videoPane`；`AirPlayInfoPlist.panelEntry()` 只给 cluster 面板写 `displayPlugins`。**不要再把 `mainDisplayUuid` 改为 `MAIN_UUID`、给主面板加 plugin，或把主屏改回声明 1920×1080（后者会让主题只画在顶部 720 行、下方黑带）**。
- 移除已失效的「Ultra 中控屏适配」设置项（`UltraMainFitMode` 保留枚举与单测，设置界面不再显示）。

## 仪表 DCA 五页：地图 / 正在播放 / 驾驶辅助 / 行程电脑 / 胎压（2026-12-29 08:50）

- 背景：Apple CarPlay Ultra 的仪表 Zone1 DCA（动态内容区）完整页面包括地图、正在播放、驾驶辅助、行程电脑、胎压；但本主题包 `package.json` 的 `Zone1` 只声明了 `DCA_Map` 与 `DCA_ADAS(inputStream: adasView)` 两个 primary 组件，iPhone 原生轮播只有 2 页，音乐/行程/胎压不会由手机生成。现由 Hplay 在 Zone1 卡片框内本地补齐这三页，iPhone 端仍只在其两页之间由方向盘旋钮同步。
- 页码（`com.hpplay.cluster.ClusterDcaPages`）：`0 MAP`（手机渲染地图）、`1 NOW_PLAYING`、`2 ADAS`、`3 TRIP`、`4 TYRES`；方向盘 `page_key` 按 `±1` 五页循环。手机只有 0/1 两页：`phonePage(page) = if (page==MAP) 0 else 1`；仅当本地页对应的手机页变化时才发 `sendClusterKnobTurn`，本地页（1/3/4）期间手机停在 ADAS 页（空白主题框），卡片叠在其上。MapsMedia 全屏地图布局没有 Zone1，仍强制 `page=0`。
- 正在播放 `drawNowPlayingPage`：数据来自 `ClusterMediaFeed`（由 `CarPlayMediaSessionBridge` 每次 iAP2 `0x5001 NowPlayingUpdate`/artwork 同步）；显示 appName、圆形播放/暂停按钮、圆角封面（无封面画音符占位）、两行歌名 + 歌手 + 专辑、进度条（播放中按 `positionUpdateRealtimeMillis` 实时外推）+ 已播/总时长；无歌曲时显示「未在播放」。
- 行程电脑 `drawTripPage`：`本次里程` 大字取基座 `/state` 的 `tripKm`（新增解析 `tripKm`/`tireTempC`）；`总里程` 取 `odoKm`，`剩余续航` 取 `rangeKm`；`本次时长`/`平均车速` 由 `ClusterTripTracker` 在 Hplay 侧按真实 `speedKmh>0` 与 `tripKm` 增量累计（基座不上报行程时间/均速；`tripKm` 掉头回零视为行程复位重新累计），不足 5 秒显示 `--`，不编造数值。
- 胎压 `drawTyresPage`：顶视车模（车身 + 前后风挡 + 四轮按 `tireAlert` 变色）+ 四角真实 `tireKpa`（kPa 大字）与 `tireTempC`，顶部状态胶囊（正常/胎压过低/胎压异常/等待信号）。
- 叠加层 `ClusterHudOverlayRenderer`：`RenderKey` 增加 `page` 与 `pageSignal`（正在播放的歌名/歌手/封面 id/进度秒；行程的里程/时长秒），保证媒体或行程变化时刷新纹理；卡片统一 `drawDcaCardFrame()`（`DCA_CARD` 440,80–840,400，圆角 37），不依赖手机 ADAS 流。
- 单测：`ClusterDcaPagesTest`（五页正反循环、手机页映射、行程跟踪均速/不足采样返回 null/行程复位、Now Playing 仅播放时外推进度）；`WulingHubClusterTelemetryTest` 补 `tripKm`/`tireTempC` 断言。真机已用 `DEBUG_CLUSTER_PAGE` 预览：`--es media playing` 生成演示曲目（歌名/歌手/专辑/进度），`--es demo active` 带 `tripKm=38.6`、胎压/胎温，抓帧 `debug_frames/cluster_1280x480.png` 三张卡片排版正常、ADAS 页无回归。

## Ultra 主题显示面板规范字段（2026-12-29 09:14）

- 依据 addioCable v1.2.49 与 LIVI `livi-cp/src/info.rs`：主题会话下 `Center_Display` / `Cluster_Display` 必须在 `/info` 中报 `cornerMasks: false`，并带完整 `safeArea` 矩形，否则 iOS 的 Ultra UI agent 可能直接崩溃并导致之后每次重连超时。
- `AirPlayInfoPlist`：所有 display 条目补 `cornerMasks: false`、`adjacentViewAreas: []`；每个 `viewAreas[]` 补 `viewAreaTransitionControl: false`、`viewAreaSupportsFocusTransfer: false`。主题会话（`theme != null`）下 UUID 为 `Center_Display` 的 viewArea 的 `safeArea` 固定为整屏 `{width,height,0,0}` 且 `drawUIOutsideSafeArea: false`；`Cluster_Display` 固定为整屏 `{width,height,0,0}` 且不带 `drawUIOutsideSafeArea`。`MAIN_UUID` 主屏自定义 safeArea 逻辑仅保留给非主题/测试场景，正式 Ultra 主题会话不用。
- 单测 `AirPlayInfoPlistTest.ultraThemeDisplaysFollowCanonicalCornerMasksAndSafeArea` 与 `hybridMainKeepsUserSafeAreaWhileThemeClusterStaysCanonical` 覆盖。

## 小尾巴清理：外观字段与死代码（2026-12-29 09:31）

- `/info` 每个 display 条目补 LIVI `info.rs` 同款外观字段：`uiAppearanceMode`/`mapAppearanceMode`（0 白天，1 夜间，取 `AirPlayConfig.nightMode`，构建时来自主机当前 `darkMode`）、`uiAppearanceSetting`/`mapAppearanceSetting`（1 = 用户/车机决定，后续变化仍走 AirPlay night-mode 事件）。`AirPlayInfoPlistTest.nightModeDrivesAppearanceFieldsOnEveryDisplay` 覆盖昼夜两种取值。
- 删除已无调用的 `UltraMainFitMode`（枚举 + 单测）及 `AirPlayPersistence.loadUltraMainFitMode/saveUltraMainFitMode/KEY_ULTRA_MAIN_FIT_MODE`（主屏改回普通 CarPlay 自适应后不再使用）。
- 评估后**不补** `UltraVehicleState` 的 media / climate accessory：五菱基座 `/state` 没有任何空调状态字段，硬发 climate 只会给 iPhone 假数据；media accessory 是给车端自带收音机/本地媒体用的，我们的音乐页走 iAP2 Now Playing 本地渲染，不需要。

## 原生车况、空调与六页 DCA 扩展（2026-12-29）

### 原生 vehicleState 与本地 tell-tales 分工

- `WulingHubClusterTelemetry` 新增解析 `lampWord1/2`、`autoHighBeamMode`、`hdcState`、`brakeRed/YellowActive`、`faultPopupId/Text`、`adasPopupId/Text`、`hevOdoKm`、`hybridMode`、`fuelIndicator`；JSON 字符串支持转义字符。
- `UltraVehicleState` 原生推送左右转向灯、EV 续航、燃油续航、四轮胎压、车门、驾驶辅助和空调。转向灯优先使用 `lampWord1` bit6/7，`carBodyWord` 仅作回退。
- 新增 fuel accessory（iid 1536）与 climate accessory（iid 512）。空调只声明菱粉桌面真实支持的 HVAC 开关、A/C、目标温度、风量、自动风量、内循环和自动空调；手机写控制转发到 `LingFansClient.execute`，不编造副驾/除霜数据。
- 故障/ADAS 使用原生 temporary-content notice：ADAS 优先，设置 label/description/identifier/symbol 后打开 `minimalRemoteNotification://`；源文本消失时关闭。与原有着色器 popover 规则分开。
- LIVI indicators characteristic 不包含大灯、雾灯、刹车、HDC，tires 也不包含胎温。因此 READY/HV/充电/示宽/近远光/前后雾灯/双闪/刹车/HDC/自动远光由 Hplay 在主题顶部绘制为紧凑图标，不画背景条；胎温仍在胎压页显示。OEM 图标不做。

### 菱粉桌面空调

- `LingFansClusterTelemetrySource` 读取 `hvac.power/ac/temperature/fanSpeed/auto/recirculation`，只接受新鲜且非 simulated 的读数；独立 `readClimate()` 1 秒节流。
- 即使 ClusterHub 主数据源可用，Hplay 也会单独合并菱粉桌面的真实空调状态，再通过 `UltraTelemetryBus` 推给 iPhone。
- 设置页与状态栏原有空调控制能力保持不变；新增的是 Ultra vehicleState 读写桥接。

### DCA 六页与设置

- `ClusterDcaPages` 从五页扩为六页：地图、正在播放、驾驶辅助、行程电脑、胎压、能量/充电。方向盘切页支持用户启用/禁用和排序，至少保留一页；手机仍只有 Map/ADAS 两个原生停靠点。
- 能量页显示 SOC、驱动/回收功率、纯电续航、燃油续航、EV/HEV 模式和 HEV 里程；行程页增加按真实 `powerKw` 积分得到的电驱能量估算，明确不是整车电池能耗。
- 胎压页显示四轮实时胎压/胎温和本次运行 min–max；`RenderKey` 的页面签名覆盖胎压、能量和 ADAS 变化，避免静态画面时纹理不刷新。
- 设置页新增 DCA 分页编辑、Ultra 自动回退开关和诊断入口。

### 稳定性与诊断

- `ClusterHudCapture` 增加真实解码帧计数/最近帧时间，`UltraUiSync`/`UltraVehicleState` 增加诊断快照。
- 旧版 `UltraClusterWatchdog` 曾在启动异常时持久化切回 MAPCAST。该行为已移除；自适应试验只回退主屏几何，不改仪表选择。无线链路死亡仍由原会话看门狗处理。
- AirPlay low-power UDP keep-alive 收到数据时更新入站活跃时间，纳入手机 5 秒心跳保活，避免静态屏幕被误判为断链。
- 诊断面板显示主屏/仪表声明、解码/发布帧、uiSync、vehicleState、DCA 顺序、入站空闲时间和最近回退原因。

### 验证

- `:shared:testDebugUnitTest`：393 项通过；`:common:testDebugUnitTest`：28 项通过；`:automotive:assembleDebug` 成功。
- 新增/更新测试覆盖六页顺序与禁用页、能量积分、胎压 min/max、原生燃油/空调/notice、空调写控制、基座新字段、菱粉真实/过期空调数据、Ultra 回退看门狗。
- APK：`automotive/build/outputs/apk/debug/Hplay-1.9.181-debug.apk`，SHA-256 `1953ae38f5f7315a40f9bc104e0a23a65567f0f8b49cbdb9f95a0c98038a943a`。
- 尚需真 iPhone 验证：iPhone 是否接受并展示 fuel/climate/notice、空调写控制是否到达菱粉桌面、六页实际观感、自动回退与诊断面板。当前不宣称这些原生交互已在实车验收。
