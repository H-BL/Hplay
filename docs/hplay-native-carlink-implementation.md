# Hplay 原生实现 CarLink —— 完整修改方案（含抓包测试）

> 目标：在 Hplay 内自研 CarLink 车机端（Sink），作为 CarPlay / CarLife 之后的第三协议，**不打包蒲公英**。
> 依据：蒲公英 `com.ucarhu.carlinkhome` 0.3.0 逆向结论 + 本仓库现有代码（`common`/`shared`/`carlife`）。
> 已确认授权，可自行实现协议。`ucar.proto` 已落盘到 `carlink/src/main/proto/ucar.proto`。

---

## 第一部分：逐文件修改清单

### A. 工程配置（3 处）

**A1. `settings.gradle.kts`** — 末尾追加
```kotlin
include(":carlink")
```

**A2. `gradle/libs.versions.toml`** — 增加 protobuf 依赖与插件
```toml
[versions]
protobuf = "3.25.3"           # protoc / runtime 版本
protobufPlugin = "0.9.4"      # com.google.protobuf gradle 插件

[libraries]
protobuf-javalite = { group = "com.google.protobuf", name = "protobuf-javalite", version.ref = "protobuf" }

[plugins]
protobuf = { id = "com.google.protobuf", version.ref = "protobufPlugin" }
```
> 备选：若不想引 Gradle 插件，可用 Square **Wire**（`com.squareup.wire:wire-runtime` + wire 插件），生成 Kotlin 更轻；二选一，本方案默认 protobuf-javalite。

**A3. `mobile/build.gradle.kts`** — 依赖块增加
```kotlin
implementation(project(":carlink"))
```

---

### B. 协议接线（5 处，改动都很小）

**B1. `common/src/main/java/com/hpplay/Protocol.kt`**
```kotlin
enum class Protocol(val storageValue: String) {
    CARPLAY("carplay"),
    CARLIFE("carlife"),
    CARLINK("carlink");          // 新增

    companion object {
        fun fromStorage(value: String?): Protocol =
            entries.firstOrNull { it.storageValue == value } ?: CARPLAY
    }
}
```

**B2. `common/src/main/java/com/hpplay/ProtocolRouter.kt`**
```kotlin
/** CarLink host activity (in the :carlink module). */
const val CARLINK_ACTIVITY = "com.hpplay.carlink.CarlinkHostActivity"

fun ownCarlinkComponent(context: Context): ComponentName? =
    if (isActivityAvailable(context, context.packageName, CARLINK_ACTIVITY))
        ComponentName(context.packageName, CARLINK_ACTIVITY) else null

// resolveProtocolComponent 内、CARLIFE 分支之后加：
if (protocol == Protocol.CARLINK) {
    ownCarlinkComponent(context)?.let { return it }
    Log.w(TAG, "No CarLink engine available; falling back to CarPlay")
    return ComponentName(context.packageName, CARPLAY_ACTIVITY)
}
```

**B3. `common/src/main/java/com/hpplay/ProtocolPickerActivity.kt`** — 2 卡改 3 卡
把 `cards` 里两个 `protocolCard(...)` 追加第三个（CarLink），三张卡用 `LinearLayoutParams(0, WRAP, 1f)` 三等分（窄屏可改竖排）；`choose(Protocol.CARLINK)`。

**B4. `common/src/main/java/com/hpplay/CarPlayHostActivity.kt` — `buildProtocolRow()`**
把 options 与 index 映射改为列表驱动（去掉硬编码 `index == 1`）：
```kotlin
val options = listOf(Protocol.CARPLAY, Protocol.CARLIFE, Protocol.CARLINK)
return rows.segment(
    labelText = getString(R.string.settings_protocol_label),
    description = getString(R.string.settings_protocol_description),
    options = options.map {
        SettingsRows.Option(getString(it.titleRes()), current == it)
    },
) { index ->
    val picked = options[index]
    pendingProtocol = if (picked == current) null else picked
    appendLog(if (pendingProtocol == null) "Protocol selection: keeping $current"
              else "Protocol selection changed to $picked; applies when settings close")
    markSettingsDirty()
}
```
（`titleRes()` 是小扩展：CARPLAY→`R.string.protocol_carplay_title` 等。`saveSettingsAndReconnect()` 里切换逻辑已是通用 `resolveProtocolComponent(target)`，**无需改**。）

**B5. 字符串** — `common/src/main/res/values/strings.xml` 与 `values-zh-rCN/strings.xml`
```xml
<string name="protocol_carlink_title">CarLink</string>
<string name="protocol_carlink_subtitle">Android · ICCOA CarLink</string>   <!-- zh: 安卓手机 · ICCOA CarLink 无线投屏 -->
```
并把 `settings_category_protocol_sub` 改为「CarPlay / CarLife / CarLink」。

> `BootReceiver` / `StartupKeeperService` 都走 `resolveProtocolComponent`，**无需改**。

---

### C. 新增模块 `:carlink`（结构对齐 `:carlife`，但无第三方 APK）

```
carlink/
  build.gradle.kts
  src/main/AndroidManifest.xml
  src/main/proto/ucar.proto                      # 已落盘（748 行，含全部消息）
  src/main/java/com/hpplay/carlink/
    CarlinkHostActivity.kt        # 全屏 SurfaceView 宿主 + 会话生命周期 + 设置入口
    CarlinkController.kt          # 编排状态机（核心）：BLE→WiFi→AUTH→Channels→Video
    CarlinkConfig.kt              # 屏幕/DPI/fps/workModes/vin → GetUCarConfigResponse
    CarlinkView.kt                # SurfaceView 封装（触摸→UIBC）
    ble/CarlinkBleServer.kt       # BluetoothLeAdvertiser + BluetoothGattServer
    ble/CarlinkBleMessages.kt     # ClientInfo / ServerInfo JSON
    secure/CarlinkCrypto.kt       # ECDH P-256 + HKDF-SHA256 + AES-GCM（复用 AirPlayCrypto 思路）
    proto/CarlinkPorts.kt         # 端口常量
    proto/CarlinkChannelType.kt   # 通道枚举（NONE/CONTROL/SENSOR/AUTH/AUDIO/VIDEO/CERT/ACK）
    proto/CarlinkFrame.kt         # 20B 帧头编解码 + CRC16-CCITT
    proto/CarlinkCodec.kt         # protobuf 分通道 dispatch（用 UCarProto.*）
    channel/CarlinkControl.kt     # CONTROL 通道（心跳/端口/配置/前后台/…）
    channel/CarlinkAuth.kt        # AUTH 通道（AuthRequest/Response/Confirm）
    channel/CarlinkMedia.kt       # MEDIA/AUDIO 通道
    channel/CarlinkSensor.kt      # SENSOR 通道 + UIBC 触摸回传
    video/WfdRtspClient.kt        # WFD RTSP 协商（M1..M7）
    video/TsDemuxer.kt            # MPEG2-TS 解复用（PAT/PMT/PES → H264/H265 ES）
    video/CarlinkVideoSink.kt     # RTP→TS→AnnexB→复用 AndroidMediaSink 解码上屏
```

**C1. `carlink/build.gradle.kts`**
```kotlin
plugins {
    id("com.android.library")
    alias(libs.plugins.protobuf)
}
android {
    namespace = "com.hpplay.carlink"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    // ucar.proto 用 javalite 生成
    sourceSets["main"].proto.srcDir("src/main/proto")
}
protobuf {
    protoc { artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}" }
    generateProtoTasks { all().forEach { it.builtins { create("java") { option("lite") } } } }
}
dependencies {
    api(project(":common"))
    implementation(project(":shared"))
    implementation(libs.protobuf.javalite)
    // 复用 shared 已带的 bouncycastle（ECDH/HKDF/AES-GCM）
}
```
> R8：`mobile/proguard-rules.pro` 需保留生成类：`-keep class com.ucar.databus.proto.** { *; }`（javalite 用反射访问字段/`getDefaultInstance`）。

**C2. `carlink/src/main/AndroidManifest.xml`**
```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.INTERNET"/>
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/>
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>
    <uses-permission android:name="android.permission.CHANGE_WIFI_STATE"/>
    <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE"/>
    <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"/>
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"/>
    <uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30"/>
    <uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30"/>
    <uses-permission android:name="android.permission.BLUETOOTH_ADVERTISE"/>
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
    <uses-permission android:name="android.permission.BLUETOOTH_SCAN"/>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"/>
    <uses-permission android:name="android.permission.WAKE_LOCK"/>
    <application>
        <activity android:name="com.hpplay.carlink.CarlinkHostActivity"
            android:exported="false"
            android:configChanges="density|keyboardHidden|orientation|screenLayout|screenSize|smallestScreenSize|uiMode"
            android:screenOrientation="fullSensor"
            android:theme="@style/Theme.Hplay"/>
    </application>
</manifest>
```

---

## 第二部分：核心协议规格（照此实现，字节级）

### D. 帧头（20 字节，全大端）— `CarlinkFrame.kt`

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 4 | `messageSize` | 整帧长度（含 20B 头），`uint32` 大端 |
| 4 | 4 | `seqId` | 序列号，自增 |
| 8 | 4 | `timestamp` | 秒级时间戳（`System.currentTimeMillis()/1000`） |
| 12 | 1 | flags | bit0 source(0=CAR,1=PHONE) / bit1-2 dataFormat(0=RAW,1=PB3,2=RAW_NO_ENCRYPTED) / bit3-4 msgType(0=SEND,1=REQ,2=RES,3=SEND_SYNC) |
| 13 | 1 | category | 0 NONE/1 CONTROL/2 SENSOR/3 AUTH/4 AUDIO/5 VIDEO/6 CERT/7 ACK |
| 14 | 2 | method | 通道内消息号（见 N0/b 表，如 CONTROL.heartbeat=1、AUTH.auth_request=1…） |
| 16 | 2 | reserve | 保留 0 |
| 18 | 2 | checksum | **CRC16-CCITT**（多项式 0x1021，初值 0），对前 18 字节计算 |

CRC 表已从 `N0/c` 确认：`for i in 0..17: crc = table[(crc xor b[i]) and 0xFF] xor (crc ushr 8)`，`table` 为标准 CCITT 表。

### E. 端口与通道 — `CarlinkPorts.kt`
```kotlin
object CarlinkPorts {
    const val UIBC = 4321
    const val RTSP = 7236
    const val RTP = 15550
    const val AUTH = 57209
    const val CONTROL = 57219
    const val MEDIA = 57229
    const val SENSOR = 57239
    const val CERT = 57249
    const val VIDEO = 57259
}
```
通道↔端口：CONTROL→57219、AUTH→57209、SENSOR→57239、MEDIA(AUDIO)→57229、CERT→57249、VIDEO→57259；UIBC/RTSP/RTP 归 WFD 子系统。

### F. protobuf 使用（`CarlinkCodec.kt`）
- 生成类：`com.ucar.databus.proto.UCarProto.{ControlIndex, AuthIndex, AudioIndex, SensorIndex, CertIndex, GetUCarConfigResponse, ...}`。
- 分通道 dispatch：按 `(category, method)` 选对应的 `*Index` 子消息 `parseFrom(body)`。
- **加密通道**：AUTH 完成后（除 AUTH 通道明文外）body 用 `session_key` AES-128-GCM 解密后再 parse；发送时反之。dataFormat 位区分是否加密。
- 心跳：CONTROL.heartbeat(1) 每 2s 一次。

### G. AUTH 握手（`CarlinkAuth.kt` + `CarlinkCrypto.kt`）
- 曲线 **EC P-256（secp256r1）**；`AuthRequest{authPk, authPkHmac, agreementPk, agreementPkSig, random(Na), id(6B), model, workModes}`
- 车机回 `AuthResponse{authPk(S), agreementPk(S'), agreementPkSig, random(Nb), result, workModes, screenInfo}`
- ECDH 共享密钥 → HKDF-SHA256 → `session_key` / `uibc_session_key`（AES-128-GCM）。
- `AuthConfirm{cipher}`：手机 IP 用 session_key 加密回传；车机解密后拿到手机 IP，用于后续 socket 连接。
- `result`：0=ok / 1=need-conn / 2=need-confirm / 3 / 4。
- 快速重连：`AndroidKeyStore` 存 `server_auth_key_for_client_<id>`，Room/SharedPreferences 记录 Peer。
- 复用：`shared/.../airplay/AirPlayCrypto.kt` 已有 `hkdfSha512`/`chachaSeal` 等，**新增 P-256 ECDH + HKDF-SHA256 + AES-GCM 三个函数**（BouncyCastle 已在 shared 依赖里）。

### H. BLE 配网（`CarlinkBleServer.kt` + `CarlinkBleMessages.kt`）
UUID（已从 `G0/q` 确认）：
- Advertise Service：`0000FCFB-0000-1000-8000-00805F9B34FB`；adv data `00000001-...`、scanResponse `00000002-...`
- GATT Service：`2abcc850-9935-4f8a-ba84-123456789100`
  - 特征 `...9101`（phone→car 写，**ClientInfo JSON**）
  - 特征 `...9102`（car→phone notify，**ServerInfo JSON**）
  - 特征 `...9103`（备用）
  - CCCD `00002902-...`

ClientInfo（手机写入，车机解析）字段：`id, name, model, band, mac, type, channel, manufactures?(可选), pinCodeOrAuthentication?`
ServerInfo（车机 notify 手机）字段：`name, ssid, psk, mac, freq, port(0), type, ipAddress`

流程：收到 ClientInfo → 起 WiFi 建组（复用 `WirelessHotspotManager`）→ 组好后 `notifyCharacteristicChanged(…9102, ServerInfo)`。

### I. WiFi 承载（复用 `shared/network`）
`CarlinkController` 里按能力选后端（与 CarPlay 一致）：
```kotlin
val mgr: WirelessHotspotManager = when {
    useP2p  -> WifiP2pGroupManager(...)
    else    -> LocalOnlyHotspotManager(...)   // Android 8+ 首选
}
val info: WirelessHotspotInfo = mgr.start(timeoutMs)   // ssid/psk/ip/channel
```
5G 热点：沿用 `ForceFiveGhzHotspotManager`（ADB 改 hostapd），否则退 2.4G。

### J. 视频接收（`CarlinkVideoSink.kt` + `TsDemuxer.kt` + `WfdRtspClient.kt`）
链路：`VIDEO(57259) TCP → RTP 去头 → MPEG2-TS(188B) 解复用 → PES → H264/H265 ES → Annex-B → AndroidMediaSink.onVideoFrame()`。
- 复用 `shared/media/AndroidMediaSink`（构造时给 `surface`，内部已做 MediaCodec 解码泵）与 `MediaCodecSupport.toAnnexB/annexBNalUnits`。
- `TsDemuxer`：解析 PAT(0x00)/PMT(0x02) 找 video PID，处理 PES 跨包与 PTS/DTS（约 300~400 行）。
- `WfdRtspClient`：按标准 WFD `OPTIONS→M1(GET_PARAMETER)→M3(SET_PARAMETER)→M4(SETUP)→M5(PLAY)` 协商分辨率/fps/编码；参数取自 `GetUCarConfigResponse`（`videoDisplayW/H`、`fps`、`isSupportHevc`）。
- 音频：MEDIA(57229) 通道 `AudioIndex{audio_type}` + PCM/压缩包 → `AndroidMediaSink` 音频侧。

### K. 触控回传（`CarlinkSensor.kt`）
UIBC：JSON 触摸事件经 UIBC(4321) 或 SENSOR(57239) 回传，必要时 AES-GCM(`uibc_session_key`) 加密。`CarlinkView` 的 `onTouchEvent` → 归一化坐标 → 发送。

---

## 第三部分：抓包测试方案（P0，落地前必做）

> 目的：用蒲公英做"已知正确实现"的对照，验证上面的字节级规格，避免闭门造车返工。

### K1. 环境
- 车机：MTK8666 Android9 userdebug（`127.0.0.1:5557`，有 root）。
- 手机：一台支持 CarLink 的安卓（ICCOA）。
- 工具：`adb`、`tcpdump`（车机侧）、`hci_snoop`/`btsnoop`（蓝牙 HCI 日志）、Wireshark。

### K2. 抓 BLE 配网（明文 JSON，最易验证）
1. 车机装蒲公英 → 开 CarLink；手机开蓝牙。
2. 车机侧抓 HCI：`adb shell su -c "cp /data/misc/bluetooth/logs/btsnoop_hci.log /sdcard/"` 后 pull，Wireshark 看 ATT 写/通知 → 核对 ClientInfo/ServerInfo JSON 字段与 UUID。
3. 或直接 `adb logcat | grep -i "GattServerCallback\|onCharacteristicWrite\|notifyServerInfo"`（蒲公英有详细日志）。

### K3. 抓 TCP 通道帧（验证 20B 头 + protobuf）
1. `adb shell su -c "tcpdump -i any -s0 -w /sdcard/carlink.pcap 'tcp port 57209 or tcp port 57219 or tcp port 57229 or tcp port 57239 or tcp port 57249 or tcp port 57259'"`。
2. 手机连上车机 CarLink，走完连接。
3. pull pcap → Wireshark：先看 AUTH(57209) 的 AuthRequest/Response（此时未加密，可读），核对 `authPk` 长度=64（x||y）、`random`、`id` 6 字节、版本号；再用我们算的 HKDF 派生 key 解后续加密帧，核对 CRC16 与 `messageSize/seqId/method`。
4. 对照 `ucar.proto` 用 `protoc --decode` 或 Wireshark protobuf 解析器校验字段号。

### K4. 抓视频（验证 WFD/TS）
1. 同时抓 `tcp port 7236`（RTSP）和 `udp port 15550`/`tcp port 57259`（RTP/TS）。
2. Wireshark 看 RTSP `M1..M7` 的 `wfd_video_formats/wfd_audio_codecs/wfd_client_rtp_ports` 具体取值 → 决定 `WfdRtspClient` 的协商参数。
3. 看 TS 流：`tshark -r x.pcap -Y "rtp" -T fields -e rtp.payload` 或 Wireshark "MPEG-TS" 解析，确认 video PID、编码（H264/H265）、PES 打包方式。

### K5. 产出
- `docs/carlink-capture-notes.md`：每类通道的真实帧样本（hex）+ 字段解读 + 与本文档的差异修订。
- 用抓到的真实样本写 `CarlinkFrameTest.kt` / `TsDemuxerTest.kt` 单元测试（放 `carlink/src/test`），先让解析器通过真实数据，再接整机。

> **建议**：抓包与"P1 骨架代码"并行——先按本文档规格把 `CarlinkFrame`/`TsDemuxer` 写出来，用抓包数据做单测校验，比纯手写快且准。

---

## 第四部分：分期与验收

| 阶段 | 内容 | 验收 |
|---|---|---|
| P0 抓包 | K2~K4，产出抓包笔记 + 修订规格 | 每通道有真实样本，规格无歧义 |
| P1 骨架+连接 | 模块/接线/BLE 配网/WiFi 建组/AUTH 打通 | 手机连上、`AuthResponse.result=0`、session_key 派生成功 |
| P2 视频 | RTSP 协商 + TS 解复用 + MediaCodec 上屏 | 车机看到手机镜像 |
| P3 音/触控 | MEDIA 音频 + UIBC 触摸 | 有声音、可反向操作手机 |
| P4 打磨 | 心跳/断线重连/快速重连/5G 热点/多分辨率 | 接近可用、稳定 |

单人估时：P0 3~5 天；P1 1~2 周；P2 2~3 周；P3 1~2 周；P4 1~2 周（合计 6~9 周）。

---

## 第五部分：关键风险与对策

1. **WFD/TS 兼容性（最大工作量）**：不同手机 WFD 参数差异大 → 严格按 `GetUCarConfigResponse` 上报能力集，RTSP 协商按标准实现；TS 解析用抓包样本做单测兜底。
2. **Android9 + MTK8666 的 5G 热点**：沿用 `ForceFiveGhzHotspotManager`；不行就 2.4G。
3. **protobuf 引入与 R8**：加 keep 规则；javalite 体积小、适合车机。
4. **BLE GATT Server 首次实现**：Hplay 无先例，广播/连接/MTU/notify 时序按 K2 抓包校准。
5. **三协议单活互斥**：切协议统一收尾——停 BLE 广播、关热点、断 socket、停 video。建议抽 `CarlinkController.close()` 与现有 `CarPlayController.close()` 对齐，在 `ProtocolPickerActivity.choose()` / `saveSettingsAndReconnect()` 切协议时先 `close()` 旧协议。
6. **认证细节**：`authPkHmac`/`agreementPkSig` 的 HMAC/签名 key 与算法需按抓包确认（文档里标注为待验证项）。

---

## 附：本次已完成的仓库改动
- 新增 `carlink/src/main/proto/ucar.proto`（748 行，来自蒲公英，已核对含全部消息与 `java_package=com.ucar.databus.proto`）。
- 其余代码改动按第一~二部分落地（尚未写入，待你确认后实施）。
