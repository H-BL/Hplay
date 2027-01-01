# 蒲公英 CarLink 0.3.0 无线通道实现分析

- APK：`参考 App/蒲公英carlink_0.3.0_4.apk.1`
- 包名：`com.ucarhu.carlinkhome`（应用名 "CarLink 投屏"），versionName 0.3.0 / versionCode 4
- 本质：**ICCOA CarLink** 协议的车机端（接收端）实现，基于 **UCAR（车联网）SDK `v2.0.2-202505291017-0a7c725`**（`com.ucar.*` / `com.ucarsink.*` 包，原生 `libovmsink.so` + `libusbio.so`）。
- 不是 CarPlay/AirPlay，是安卓手机 → 车机的投屏协议（手机是 source，车机是 sink）。

---

## 1. 总体架构（进程内）

```
HomeActivity (UI, 首页/状态)
  └─ UCarConnectProxy (Y0.c)  —— 绑定 ShareLinkService，实现 ShareLinkObserver
       └─ ShareLinkService (com.share.connect)  —— 无线连接总调度（BLE + WiFi）
            ├─ BluetoothLeService  (BLE 广播/扫描/GATT)   ← 发现 + 交换 WiFi 凭据
            ├─ WifiApService       (SoftAP / LOHS 热点)   ← AP 模式承载通道
            ├─ WifiP2pService      (WiFi Direct GO)       ← P2P 模式承载通道
            └─ AOAConnectManager   (USB AOA, 有线备用)
       └─ UCarAdapter (T0.C0036v) —— 协议栈/多路 Socket 通道/音视频解码/控制
            ├─ UCarAuthService   (I0.i)   AUTH 通道：ECDH 密钥协商
            ├─ ControlManager    (Z0.g)   CONTROL 通道：心跳/配置/投屏指令
            ├─ UCarAudioManager  (U0.e)   MEDIA 通道：音频
            ├─ SensorManager     (a1.c)   SENSOR 通道：车辆传感器
            ├─ CarCertManager    (a1.b)   CERT 通道：下发车机证书
            └─ SinkNative        (libovmsink.so) —— WiFi Display 接收端（视频+UIBC）
```

---

## 2. 无线通道整体流程（时间线）

1. **启动广播/服务**（`T0/RunnableC0027l` → `IShareLinkManager.open(...)`）
   - `open(reconnect, supportConnectType, 5G频道数组, ..., carId, modelId, protocolVersion, ...)`
   - `supportConnectType`：`1001`=P2P、`1002`=AP、`1003`=AP+P2P 都支持（由车机能力位 `x.f1043w`=支持P2P、`x.f1004A`=支持SoftAP 决定）。
   - 同时 `ShareLinkService` 绑定三个子服务：BLE、WifiP2p、WifiAp，并初始化 AOA（有线）。

2. **BLE 发现与配对（BluetoothLeService）**
   - 车机开 GATT Server + 广播（`startAdvertising`）：
     - 广播 Service UUID：`0000FCFB-0000-1000-8000-00805F9B34FB`
     - 广播数据 `00000001-...`：`[协议版本2B][序列号1B][carId 前6B(sha256 hex)][modelId 前4B][vendorData 前2B][RSSI阈值1B][可选 phoneId-CRC32 2B]`
     - ScanResponse `00000002-...`：车机短名（≤16B UTF-8）
   - GATT 服务 `2abcc850-9935-4f8a-ba84-123456789100`，写特征 `...9101`（手机→车机，收 ClientInfo JSON），通知特征 `...9102`（车机→手机，发 ServerInfo JSON）。
   - **握手 JSON**：
     - 手机写 ClientInfo：`{id, name, model, band, mac, type(1001/1002), manufactures, channel}`
     - 车机回 ServerInfo：`{name, ssid, psk, mac, freq, port:0, type(1001/1002), ipAddress}`
   - 即 **BLE 只用来“发现 + 交换 WiFi SSID/密码/信道/MAC”**，真正的数据面走 WiFi。
   - 也支持反向：车机作为 GATT Client 主动连手机（`connect(addr)` + `generateClientInfo`）。

3. **建 WiFi 承载（二选一，按手机 `type` 与车机能力协商）**
   - **AP 模式（1002，热点）** `WifiApService.createSoftAp(channel, ssid, password, ...)`
     - Android 13+（SDK≥33）：`startLocalOnlyHotspot(SoftApConfiguration, ...)`（LOHS，可指定 5G 频段/信道/SSID/密码），失败自动回退 framework 默认热点。
     - Android 11/12（SDK 30–32）：反射 `setSoftApConfiguration` + `TetheringManager.startTethering(TetheringRequest)`。
     - Android 9/10（SDK<30）：反射 `setWifiApConfiguration` + 隐藏 `IConnectivityManager.startTethering`（需 WRITE_SETTINGS）。
     - 建好后通过 `SoftApCallback` 抓取 `frequency/bssid`，用 `NetworkInterface("wlan0")` 拿 `ipAddress/mac`（`resolveRealMac`，必要时从 link-local IPv6 反推 BSSID）。
   - **P2P 模式（1001，WiFi Direct）** `WifiP2pService.createGroupForClient(...)`
     - `WifiP2pManager.createGroup` 建 GO，SSID `DIRECT-vs-XXXXXX`，密码随机 8 位，信道由 `K0.r.c()` 依 5G 能力/手机信道自动选（36/149/…）。
   - 信道选择统一在 `K0/r.c(band, phoneChannel, wifiManager, configuredChannel)`：优先配置信道 → 当前 STA 频段 → 手机建议信道 → 最小可用信道。

4. **启动 AUTH 通道做密钥协商（`ShareLinkService.startAuthService` → `UCarAuthService`）**
   - 通道类型 `O0.b.AUTH`，端口 **57209**，车机为 **ServerSocket**，等手机连入。
   - 协议：基于 **EC P-256 (secp256r1)**：
     - 手机发 `AuthRequest{version, authPk, authPkHmac, agreementPk, agreementPkSig, random(Na), id(6B), model, userConfirmed, workModes, productName}`
     - 车机 `I0.a`：ECDH 生成共享密钥 → HKDF-SHA256 派生 `session_key` / `uibc_session_key`（AES-128）→ 回 `AuthResponse{version=1793, authPk(S), authPkHmac, agreementPk(S'), agreementPkSig, random(Nb), result, workModes, dayOrNightMode, screenInfo}`
     - 手机回 `AuthConfirm{cipher}`：用会话密钥 **AES-GCM** 加密「手机本地 IP」，车机解密后得到手机 IP → 触发 `receivedClientAddress(ip, workMode)`。
   - `result` 语义：0=成功；1=需普通连接；2=需用户确认（换机）；3=保留；4=不支持。
   - 支持“快速连接”（用 AndroidKeyStore 里保存的上次 `server_auth_key_for_client_<id>` 做 HMAC 校验，免用户确认），`PeerDatabase`(Room) 记录每个手机 id 的 auth_key。

5. **连上后建立多路 Socket 通道（全部车机为 Server，固定端口）** `O0.b`：

   | 通道 | 端口 | 方向 | 用途 |
   |---|---|---|---|
   | AUTH | 57209 | 车机 Server | 密钥协商（上述） |
   | CONTROL | 57219 | 车机 Server | 心跳/配置/投屏/通知/按键（加密 AES-GCM） |
   | MEDIA | 57229 | 车机 Server | 音频流 |
   | SENSOR | 57239 | 车机 Server | 车辆传感器数据 |
   | CERT | 57249 | 车机 Server | 下发车机证书 |
   | VIDEO | 57259 | 车机 Server | 摄像头/视频预览 |
   | UIBC | 4321 | — | 反向控制（触摸） |
   | RTSP | 7236 | — | WiFi Display 会话控制 |
   | RTP | 15550 | — | WiFi Display 媒体流 |

   - 通道帧格式（`N0.g`）：20 字节头 `[总长4][消息序号4][时间戳4][源设备/格式/消息类型/类别 各1字节][方法2][保留/校验2]`，负载为 **protobuf**（`ucar.proto` → `UCarProto`）。
   - CONTROL/MEDIA/CERT/SENSOR 走 AES-GCM 加密（`R0.a`，密钥 `session_key`）。

6. **视频镜像（核心“无线投屏”数据面）**
   - 车机端 **WiFi Display Sink**（Miracast 接收端）由原生库 `libovmsink.so`（`com.ucarsink.sink.natives.SinkNative`）实现，内含完整 `wifi-display`（`ANetworkSession/MediaReceiver/RTPAssembler/RTSP`）与 `mpeg2ts` 解复用、H.264 解析。
   - `SinkNative.start(sessionId, ip, width, height, fps, latency, uibcEnc, lowLatency, hevc)`：手机把编码后的 H.264/HEVC 通过 **RTP/UDP(15550)** 推到车机，车机 `libovmsink` 解码后渲染到 `UCarSurfaceView`（`T0.Z` SurfaceHolder 回调 → `Surface`）。
   - RTSP(7236) 用于会话建立/参数协商；`setParameter("kWhatAudioLatency")` 调低延迟。
   - **触摸回传（UIBC）**：`UCarSurfaceView.onTouchEvent` → `UCarAdapter.u()` → 按显示/源分辨率映射坐标 → JSON（`{type:1,action,width,height,count,x0,y0...}`）→ 若 uibc 加密则 `AES-GCM` → `SinkNative.onUibcEvent(sessionId, bytes)` 经 UIBC(4321) 回传手机。

7. **配置协商（CONTROL 通道）**
   - 手机请求 `GetUCarConfigRequest` → 车机回 `GetUCarConfigResponse`（在 `G0/f.smali` 构建）：
     - `carBrMac, screenWidth/Height, dpi, videoDisplayWidth/Height, fps, isSupportP2P, isSupportSoftAP, isDataTransMode, default5GChannel, isSupportCamera, isSupportMic, isSupportLowLatencyDecodingMode, isSupportVoiceWaken, carCustomField, sdkVersion="v2.0.2-202505291017-0a7c725", workModes, isSupportPOINav/Rotation/HomeKey/BackKey/Hevc, realDpi, vin`
   - `workModes` 位掩码（`T0.V`/`N0.z`）：1=NORMAL_CAST, 2=DATA_TRANSFER, 4=APP_FULLSCREEN_CAST, 8=APP_WINDOW_CAST, 16=CARD_CAST, 32=FILE_TRANSFER, 64=MULTI_SCREEN, 128=MULTI_DEVICE, 256=MIRROR_WINDOW, 512=SIMPLE_LAUNCHER_WINDOW。
   - 心跳每 2s（`ControlManager.k`）。

8. **投屏 UI**
   - `CarlinkCastActivity`：全屏镜像（`surface_view`）。
   - `FusionAppsActivity`：应用融合/小窗（PIP，`pip_surface`），通过 CONTROL 的 `GetAppList/GetAppDetail/InvokeApp` 拉手机 App 列表并按 id 唤起。

---

## 3. 关键点/移植启示

- **无线 = BLE 配网 + WiFi 直连 + 自有 Socket 协议 + WiFi Display 视频流**，四段拼起来；BLE 只传 WiFi 凭据，不传业务数据。
- **WiFi 承载 AP/P2P 都要能建**：手机侧偏好决定，车机侧用 `supportConnectType`（1001/1002/1003）协商；热点在 Android 11+ 必须用 `TetheringManager`/`SoftApConfiguration` 反射，Android 13+ 用 LOHS 最省事（无需系统签名，只需 NEARBY_WIFI_DEVICES）。
- **数据面加密**：AUTH 通道 ECDH(P-256)+HKDF 派生 AES-128-GCM 会话密钥，CONTROL/MEDIA/CERT/SENSOR 全加密；视频流本身是 WiFi Display 标准 RTP（不套这层 AES，靠 WFD 自己的加密/或明文 + UIBC 可选加密）。
- **视频解码是原生的**（`libovmsink.so` 是闭源 UCAR SDK），自研需替换成自己的 WFD Sink（如基于 Android `MediaCodec` + 自写 RTSP/RTP，或复用开源 MiracleCast/UxPlay 思路但那是 AirPlay，不通用）。
- **端口全部硬编码**在 `O0.b` 枚举，若与其它投屏 App（如 CarPlay 7000/AirPlay）共存需评估端口冲突（这里用的是 57xxx/72xx/15550，与 AirPlay 7000 不冲突）。
- **权限**：BLUETOOTH_SCAN/CONNECT/ADVERTISE、NEARBY_WIFI_DEVICES、LOCAL_MAC_ADDRESS、WRITE_SETTINGS（旧版热点）、SYSTEM_ALERT_WINDOW、RECORD_AUDIO、位置（BLE 扫描）。

---

## 4. 与 Hplay(CarPlay) 的差异速览

| 维度 | 蒲公英 CarLink | Hplay (CarPlay) |
|---|---|---|
| 手机 | 安卓 | iPhone |
| 发现 | BLE 广播 + GATT 交换 WiFi 凭据 | Bonjour/mDNS + Bluetooth 配对 + MFi 认证 |
| 认证 | 自研 ECDH + PIN/快速连接 | MFi 芯片（I2C/CH341 或 Remote MFi） |
| 承载 | WiFi AP/P2P + 自有 TCP 多通道 | WiFi(5G) + NCM/VPN + AirPlay 协议 |
| 视频 | WiFi Display(Miracast) RTP/H.264 | AirPlay H.264/HEVC over RTSP/RTP |
| 控制 | UIBC(4321) JSON | AirPlay 触摸事件 |
