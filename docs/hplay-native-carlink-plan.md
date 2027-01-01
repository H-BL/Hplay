# 在 Hplay 内部原生实现 CarLink（不打包蒲公英）

> 目标：不改用/不打包蒲公英 APK，而是在 Hplay 里**自研实现 CarLink 车机端（Sink）**，作为与 CarPlay、CarLife 并列的第三协议。
> 依据：对蒲公英 `com.ucarhu.carlinkhome` 0.3.0 的逆向分析（见 `docs/pgy-carlink-wireless-analysis.md`）。
> 已确认：具备授权，可自行实现协议。

---

## 一、总体判断（先说结论）

CarLink 的无线通道拆成 4 段，Hplay 里**已有 3 段可直接复用**，唯一需要真正新写的只有「协议编排层」和「视频接收」：

| 段 | 蒲公英怎么实现 | Hplay 是否已有可复用 | 结论 |
|---|---|---|---|
| ① BLE 配网（GATT 交换 WiFi 凭据） | `ble/BluetoothLeService` + `G0/f,l,k` | 部分（`CarPlayController` 有蓝牙栈但无 GATT Server） | **新写 BLE GATT Server**（中等量） |
| ② WiFi 承载（AP / P2P 建组） | `wifiap/WifiApService`、`wifip2p/WifiP2pService` | **完全复用** `shared/network`（LocalOnlyHotspotManager / WifiP2pGroupManager / ForceFiveGhz / TetheringController） | 复用 |
| ③ 认证（ECDH + HKDF → session_key） | `I0/{a,e,g,i}` | 复用 `shared/airplay/AirPlayCrypto`（BouncyCastle ECDH/HKDF）思路 | 小改 |
| ④ 多路 Socket + 视频 | `O0/b` 端口 + `N0` 帧协议 + 原生 `libovmsink.so`（WFD/Miracast + mpeg2ts） | 复用 `shared/airplay/ScreenStream`（ServerSocket+RTP/H264 拆包）+ `shared/media`（MediaCodec 解码到 Surface） | **新写 socket 帧协议 + WFD/TS 解析**（最重） |

**一句话**：Hplay 的 CarPlay 已经是「ServerSocket + RTP 收流 + MediaCodec 解码到 Surface + 触控回传」的完整投屏接收栈，CarLink 数据面几乎是同一套模型的换皮（端口、帧头、认证不同，视频封装从裸 H264/RTP 换成 WFD 的 MPEG2-TS）。**不需要原生库也能做**，用 Java/Kotlin + MediaCodec 自己解 TS。

---

## 二、蒲公英类 → Hplay 组件映射（照这个表逐项落地）

| 蒲公英类（职责） | 作用 | Hplay 落地位置 | 说明 |
|---|---|---|---|
| `com.share.connect.ShareLinkService`（门面） | 对外统一入口、状态机 | `carlink/CarlinkController.kt` | 仿 `CarPlayController` 的编排器 |
| `ble/BluetoothLeService` | BLE 广播 + GATT Server，收 ClientInfo/回 ServerInfo | `carlink/ble/CarlinkBleServer.kt` | **新写**（BluetoothGattServer + Advertiser） |
| `G0/f` `G0/l` `G0/k`（BLE JSON） | ClientInfo/ServerInfo JSON 编解码 | `carlink/ble/CarlinkBleMessages.kt` | 简单 JSON（kotlinx/org.json） |
| `wifiap/WifiApService`、`wifip2p/WifiP2pService` | 起 AP / P2P 组，产出 ssid/psk/ip | **复用** `shared/network/*` | 直接调 `WirelessHotspotManager` |
| `I0/a,e,g,i`（auth/crypto） | EC P-256 ECDH + HKDF → session_key/uibc_key；AES-GCM 加解密 | `carlink/secure/CarlinkCrypto.kt`（复用 `AirPlayCrypto`） | 换曲线/参数即可 |
| `O0/b`（端口枚举） | AUTH 57209 / CONTROL 57219 / MEDIA 57229 / SENSOR 57239 / CERT 57249 / VIDEO 57259 | `carlink/proto/CarlinkPorts.kt` | 常量 |
| `N0/{a,b,g,f}`（帧 + protobuf） | 20B 帧头 + protobuf body；分通道 dispatch | `carlink/proto/CarlinkChannel.kt` | **新写**（见下） |
| `R0/a`（AES-GCM） | 加密通道用 session_key 解密 | `carlink/secure/CarlinkAesGcm.kt` | 复用 BC |
| `Y0/{b,c}`（UCarConnectProxy） | 连接代理、心跳（2s） | `carlink/CarlinkSession.kt` | 编排 |
| `Z0/g`（ControlManager） | 控制通道消息分发 | `carlink/control/CarlinkControl.kt` | 新写 |
| `U0/a`（MEDIA 通道） | 音频数据（PCM/压缩）分发 | `carlink/media/CarlinkAudioSink.kt` | 复用 `AndroidMediaSink` 音频侧 |
| `a1/{a,b,c}`（CERT/sensor） | 证书通道、传感器（车况/触摸） | `carlink/sensor/CarlinkSensor.kt` | 新写 |
| `com.ucarsink.sink.natives.SinkNative` | 原生 WFD sink：`start(sessionId,ip,w,h,fps,latency,uibcEnc,lowLatency,hevc)` | `carlink/video/CarlinkVideoSink.kt` | **用 MediaCodec 自研替代**（见 §四） |
| `T0/C0036v`（UCarAdapter）`T0/X`（车机配置） | 屏幕/DPI/帧率/工作模式/vin | `carlink/CarlinkConfig.kt` | 用 Hplay 现有屏幕参数 |
| `CarlinkCastActivity`（全屏 surface_view） | 显示镜像 + 触摸 | `carlink/CarlinkHostActivity.kt` + `SurfaceView` | 复用 `CarPlayVideoView` |
| `HomeActivity`（引擎首页/设置） | 设置、状态、连接引导 | 并入 Hplay 设置 + `CarlinkHostActivity` | 不需要独立 App |

---

## 三、模块与工程结构

新增 `:carlink` 模块（`com.android.library`，`namespace com.hpplay.carlink`，依赖 `:common` 和 `:shared`），**结构与 `:carlife` 对齐**，但不含任何第三方 APK asset：

```
carlink/
  build.gradle.kts
  src/main/AndroidManifest.xml        // 权限：BLUETOOTH_ADVERTISE/CONNECT/SCAN、NEARBY_WIFI_DEVICES、CHANGE_WIFI_STATE、ACCESS_FINE_LOCATION、FOREGROUND_SERVICE*
  src/main/java/com/hpplay/carlink/
    CarlinkHostActivity.kt            // 全屏 SurfaceView + 启动/停止会话 + 设置齿轮
    CarlinkController.kt              // 编排：BLE→WiFi→Auth→Channels→Video 状态机（核心）
    CarlinkConfig.kt                  // 屏幕/DPI/fps/workmode/vin
    ble/
      CarlinkBleServer.kt             // GATT Server + Advertiser
      CarlinkBleMessages.kt           // ClientInfo/ServerInfo JSON
    secure/
      CarlinkCrypto.kt                // ECDH P-256 + HKDF + AES-GCM（复用 AirPlayCrypto）
    proto/
      CarlinkPorts.kt
      CarlinkChannel.kt               // 20B 帧头 + protobuf 编解码 + 分通道 dispatch
      CarlinkProto.kt                 // 生成的 protobuf 类（见 §五）
    control/CarlinkControl.kt         // 控制通道（心跳、分辨率、剪贴板等）
    media/CarlinkAudioSink.kt         // 音频（复用 AndroidMediaSink）
    video/CarlinkVideoSink.kt         // WFD/MPEG2-TS 解析 + MediaCodec 解码到 Surface
    sensor/CarlinkSensor.kt           // 传感器/UIBC 触摸回传
```

接线（复用现有协议骨架，改动很小）：
1. `Protocol.kt` 加 `CARLINK("carlink")`。
2. `ProtocolRouter.kt` 加 `CARLINK_ACTIVITY = com.hpplay.carlink.CarlinkHostActivity` 与 `resolveProtocolComponent` 分支。
3. `ProtocolPickerActivity`：2 卡 → 3 卡。
4. `CarPlayHostActivity.buildProtocolRow()`：分段 2 项 → 3 项（`index→Protocol` 用列表映射，别硬编码）。
5. `settings.gradle.kts` include `:carlink`；`mobile` 依赖 `:carlink`。
6. `BootReceiver`/`StartupKeeperService` 已走 router，无需改。

---

## 四、视频接收怎么做（最硬的一块，重点）

蒲公英用原生 `libovmsink.so` 做 WFD/Miracast Sink：解析 **MPEG2-TS** 复用流 → 抽 H264/H265 → MediaCodec 解码 → 渲染到 Surface。**Hplay 不用原生库，用 Kotlin 自研等价链路**：

```
VIDEO 端口(57259) TCP 收流
   → RTP 解包（去掉 RTP 头，payload=MPEG2-TS 包，188 字节对齐）
   → TS 解复用（PAT/PMT → 找到 video PID）
   → PES 解析（抽出 H264/H265 ES）
   → Annex-B 组装 → MediaCodec 解码 → SurfaceView
```

复用点：
- `shared/airplay/ScreenStream.kt`：ServerSocket 收流、RTP 头处理、`MediaCodecSupport.toAnnexB / annexBNalUnits`、H264/H265 配置集解析——**直接借用**。
- `shared/media/VideoDecodeFlow.kt` + `AndroidMediaSink.kt`：串行 MediaCodec 解码泵、`setSurface`、PTS 同步——**直接借用**。
- 新增仅：`TsDemuxer`（PAT/PMT/PES，约 300~400 行）与 WFD RTSP 参数协商（见 §五）。

> 说明：WFD 的 RTSP（端口 7236）只做参数协商（分辨率/fps/编码），真正的媒体走 RTP/TS。若实测蒲公英车机端对 RTSP 协商要求严格，就按标准 WFD `M1..M7` 消息实现；否则可先按固定参数直连 VIDEO 通道快速打通，再补齐 RTSP。

---

## 五、协议编解码：protobuf 从哪来

- 蒲公英 APK 内含 `ucar.proto`（已解出）。**Hplay 侧用 protobuf-gradle-plugin 从这份 .proto 生成 Java/Kotlin 类**，放进 `carlink/proto`。
- 需要在 `gradle/libs.versions.toml` 增加：`protobuf-javalite` + `protobuf-gradle-plugin`（当前项目没有，需引入；也可用 Square **Wire** 更轻）。
- 帧格式固定：`20 字节头 + protobuf body`；加密通道（AUTH 之后）body 用 `session_key` 做 AES-GCM（`CarlinkAesGcm`）。
- 端口与通道枚举照 `O0/b` 抄常量；心跳 2s。

---

## 六、BLE 配网（①段，需新写）

Hplay 现有蓝牙栈只做 RFCOMM（CarPlay），**没有 GATT Server**。新增 `CarlinkBleServer`：
- `BluetoothLeAdvertiser` 广播 Service UUID `0000FCFB-0000-1000-8000-00805F9B34FB`，adv data `00000001-...`、scanResponse `00000002-...`。
- `BluetoothGattServer` 注册服务 `2abcc850-9935-4f8a-ba84-123456789100`：
  - `...9101`（phone→car 写）：收 ClientInfo JSON `{id,name,model,band,mac,type,channel}`；
  - `...9102`（car→phone notify）：回 ServerInfo JSON `{ssid,psk,mac,freq,type,ipAddress}`。
- 收到 ClientInfo → 触发 WiFi 建组（复用 hotspot manager）→ 回填 ServerInfo。
- 权限：Android12+ `BLUETOOTH_ADVERTISE/CONNECT/SCAN`、`NEARBY_WIFI_DEVICES`；≤11 旧蓝牙权限 + `ACCESS_FINE_LOCATION`（配网扫描）。

---

## 七、认证（③段）

- EC P-256（secp256r1）密钥对；`AuthRequest/AuthResponse/AuthConfirm` 走 AUTH 端口(57209)。
- ECDH 共享密钥 → HKDF-SHA256 → `session_key` / `uibc_session_key`（AES-128-GCM）。
- 快速重连：`AndroidKeyStore` 存 `server_auth_key_for_client_<id>` + Room 记录 Peer，省去每次重新配对。
- `AirPlayCrypto` 已有 ECDH/HKDF/AES-GCM，抽成公共工具即可，避免重复造轮子。

---

## 八、UI / 交互

- `CarlinkHostActivity`：`SurfaceView`（仿 `CarPlayVideoView`）全屏显示镜像；触摸 → UIBC 回传（JSON，必要时 AES-GCM）。
- 设置入口沿用 Hplay 现有设置（协议切换分段加第三项 CarLink）。
- 浮动齿轮 overlay：可把 `CarlifeOverlayService` 泛化成通用 `ProjectionOverlayService`，CarLife/CarLink 共用。

---

## 九、分期落地计划（建议按此推进）

| 阶段 | 内容 | 产出/验收 | 估时 |
|---|---|---|---|
| **P0 协议对齐** | 用蒲公英做真机抓包（BLE 广播/GATT、AUTH 握手、各端口帧），核对 `ucar.proto` 字段与端口 | 抓包文档 + proto 校验 | 3~5 天 |
| **P1 骨架 + 连接** | `:carlink` 模块、Protocol 接线、BLE 配网、WiFi 建组、AUTH 握手打通，能进到"已认证" | 手机能连上、认证通过 | 1~2 周 |
| **P2 视频** | WFD/RTSP 协商 + RTP/TS 解复用 + MediaCodec 解码上屏 | 能看到镜像画面 | 2~3 周 |
| **P3 音频/触控** | 音频通道（复用 AndroidMediaSink）+ UIBC 触摸回传 | 音画同步、可操作 | 1~2 周 |
| **P4 打磨** | 心跳/断线重连/快速重连、5G 热点、多分辨率、稳定性 | 接近可用 | 1~2 周 |

> 总体：**单人约 6~9 周**到"基本可用"。P0 的抓包质量决定后面返工量，务必先做。

---

## 十、复用清单（能省一半工作量的地方）

| 已有资产 | 复用方式 |
|---|---|
| `shared/network/*`（LocalOnlyHotspot/WifiP2p/Force5G/Tethering） | 直接当 CarLink 的 WiFi 承载层 |
| `shared/airplay/ScreenStream`（ServerSocket+RTP+H264/H265 拆包） | 视频收流/拆包基座 |
| `shared/media/*`（MediaCodec 解码泵、AndroidMediaSink、VideoDecodeFlow） | 视频解码 + 音频渲染 |
| `shared/airplay/AirPlayCrypto`（ECDH/HKDF/AES-GCM） | 认证/加密 |
| `common/Protocol`+`ProtocolRouter`+`ProtocolPicker`+`CarlifeOverlayService` | 协议切换/路由/悬浮齿轮骨架 |
| `CarPlayVideoView`/`CarPlayHostActivity` 的 SurfaceView 与生命周期 | 显示与宿主 |

---

## 十一、主要风险

1. **WFD/TS 兼容性**：不同安卓手机端的 WFD 参数（分辨率/fps/HEVC）差异大，需按蒲公英的 `GetUCarConfigResponse` 对齐能力集；TS 解析边界多（PES 跨包、PTS/DTS），是 P2 的主要工作量与 bug 源。
2. **Android9 5G 热点**：目标车机 MTK8666 Android9，5G AP 是已知难点（Hplay 都要靠 `ForceFiveGhzHotspotManager` 走 ADB 改 hostapd）。CarLink 若强制 5G 需沿用该方案；否则退回 2.4G。
3. **BLE GATT 首次实现**：Hplay 无现成 GATT Server，广播/连接/MTU/notify 时序要按蒲公英实测调。
4. **protobuf 引入**：当前工程无 protobuf 依赖，需加插件并确认 R8 保留规则（生成类反射字段）。
5. **单活冲突**：CarPlay/CarLife/CarLink 互斥，切协议要显式停 BLE 广播 + 关热点 + 断 socket（在 `ProtocolRouter`/picker/设置提交处统一收尾）。
6. **无原生库替代的精度**：自研 TS+MediaCodec 相比 `libovmsink.so` 可能在高帧率/低延迟上略逊，需实测调优（可参考 `SinkNative.start` 的 latency 参数）。

---

## 十二、和"打包蒲公英"方案的取舍

- 优点：**自主可控、无第三方 App 依赖、体积小（只加自研代码，几 MB）、可深度集成 Hplay 设置与品牌**、无再分发顾虑。
- 代价：**协议要自己啃**（尤其 WFD/TS），周期 6~9 周，需真机抓包校准。
- 建议：**先做 P0 抓包**验证协议细节，再决定 P2 用"标准 WFD"还是"按蒲公英实测的简化直连"。这是整个项目的关键分水岭。
