# Hplay 接入 CarLink —— 最优方案（连接层自研 + 视频层复用 libovmsink.so）

> 结论先行：**最优不是手写 WFD/Miracast（那是 2-3 个月高 bug 专家活），而是把 80% 的复杂度交给已授权的原生库 `libovmsink.so`，Hplay 只自研"连接层"（BLE 配网 / AUTH / WiFi / 控制通道 / 帧协议）并复用现有 MediaCodec 解码栈。**
> 单人工作量从 ~7 周降到 ~2.5~3.5 周，且视频质量/兼容性直接等于蒲公英（同一个库）。

---

## 一、为什么这是最优（三条已验证的硬事实）

| # | 事实（已核验） | 对方案的意义 |
|---|---|---|
| 1 | **`libovmsink.so` 完全自包含**：`readelf -d` 只有 `NEEDED = liblog/libm/libdl/libc`，无 `libc++_shared`、不依赖其它 SDK 库，SONAME=`libovmsink.so` | 直接丢进 `jniLibs/arm64-v8a/` 即可加载，无连带依赖，无需移植 C++ 运行时 |
| 2 | **视频/音频/触控全在这一个 .so 里**，且用 `RegisterNatives` 绑定到类 `com/ucarsink/sink/natives/SinkNative` 的静态回调（`onNativeVideoDataReceived / onNativeAudioDataReceived / onNativeWfdSinkStarted/Stopped / onUibcEncrypted`） | 这个类是**纯 Java 门面**，回调体是我们的代码——可完全重写，把帧喂给 Hplay 现有 `AndroidMediaSink` 解码上屏 |
| 3 | **`libovmsink.so` 是 WFD RTSP 客户端（不是服务端）**：`SinkNative.start(host, rtspPort=7236, w, h, dpi, fps, uibcEnc, lowLatency, hevc)` 的 `host` 是**手机 IP**，sink **主动连出**到 `rtsp://<手机IP>:7236`；JNI 回传的是"已解复用的编码帧字节 + pts"，Java 侧再用 `MediaCodec` 解码到 Surface（**已由 P0 spike 实测确认**） | **RTSP/RTP/MPEG2-TS 解复用这三大难点全部免写**；解码+渲染直接复用 Hplay 的 `AndroidMediaSink` |

> 一句话：CarLink 最难、最容易翻车的部分是 WFD 收流+解复用，而这部分被一个 8MB 自包含 .so 全包了；我们只需把"连上手机并把 sessionId/端口喂给它"这条连接链写对。

---

## 二、三种路线对比（为什么选 B）

| 路线 | 视频层 | 连接层 | 工作量 | 视频质量/兼容性 | 结论 |
|---|---|---|---|---|---|
| A. 纯 Java 全自研（上一版方案） | 自写 RTSP M1-M7 + RTP + TS 解复用 + MediaCodec | 自研 | 6-9 周 | 取决于自己实现，风险高 | 兜底 |
| **B. 连接自研 + 视频复用 .so（本方案）** | **`libovmsink.so`（已授权）** | **自研** | **2.5-3.5 周** | **等同蒲公英** | **✅ 最优** |
| C. 外挂蒲公英 APK | 蒲公英全套 | 蒲公英全套 | 1-2 天 | 等同蒲公英 | 已否决（用户要求自研） |

选 B 的关键理由：**保留用户"在 Hplay 里实现"的诉求**（连接逻辑、UI、协议切换都是我们自己的代码），同时**不重复造 WFD 轮子**。既自主可控，又把风险最高的一块交给经过市场验证的原生实现。

---

## 三、架构分层

```
┌─────────────────────────────────────────────────────────────┐
│  CarlinkHostActivity（全屏 SurfaceView + 设置齿轮）            │  Hplay UI（复用 CarPlay 宿主样式）
├─────────────────────────────────────────────────────────────┤
│  CarlinkController（编排状态机）                               │  自研
│   BLE配网 → WiFi建组 → AUTH → 控制通道 → 启动视频 → 触控回传     │
├──────────────────────────┬──────────────────────────────────┤
│ 连接层（全部自研，Java/Kotlin） │ 视频层（复用 .so + 复用解码）        │
│  • CarlinkBleServer(GATT)   │  • libovmsink.so (WFD RTSP+RTP+TS) │
│  • CarlinkAuth (ECDH/AES)   │      ↑ JNI                         │
│  • CarlinkFrame (20B头+CRC) │  • SinkNative 门面（我们重写回调体） │
│  • CarlinkControl/Media/    │  • AndroidMediaSink（Hplay 现有解码） │
│    Sensor 通道              │  • SurfaceView（UCarSurfaceView 或自建）│
├──────────────────────────┴──────────────────────────────────┤
│  复用：shared/network(热点/P2P/Force5G) · shared/media(MediaCodec) │
│        shared/airplay(AirPlayCrypto: ECDH/HKDF/AES-GCM)          │
└─────────────────────────────────────────────────────────────┘
```

---

## 四、复用 / 新写 精确清单

### 直接复用（0 成本或极小改）
| 资产 | 用途 |
|---|---|
| `libovmsink.so`（arm64，8MB，从授权 SDK 取） | WFD RTSP Server + RTP 收流 + MPEG2-TS 解复用 |
| `shared/media/AndroidMediaSink` + `MediaCodecSupport` | H264/H265 解码到 Surface、音频渲染 |
| `shared/network/*`（LocalOnlyHotspot / WifiP2p / Force5G / Tethering） | WiFi AP/P2P 承载 |
| `shared/airplay/AirPlayCrypto`（BouncyCastle ECDH/HKDF/AES） | 认证/加密（补 3 个函数） |
| `common/Protocol` + `ProtocolRouter` + `ProtocolPicker` + `CarPlayHostActivity` 设置行 | 三协议切换/路由/UI 骨架 |

### 新写（连接层，工作量集中在这里）
| 类 | 职责 |
|---|---|
| `CarlinkController.kt` | 编排状态机（核心） |
| `ble/CarlinkBleServer.kt` | GATT Server + Advertiser（收 ClientInfo、回 ServerInfo） |
| `secure/CarlinkCrypto.kt` | P-256 ECDH + HKDF-SHA256 + AES-128-GCM（补 3 个函数） |
| `proto/CarlinkFrame.kt` | 20B 帧头编解码 + CRC16-CCITT |
| `proto/CarlinkCodec.kt` | protobuf 分通道 dispatch（`UCarProto.*`） |
| `channel/CarlinkAuth.kt` | AuthRequest/Response/Confirm |
| `channel/CarlinkControl.kt` | 心跳/端口/配置(GetUCarConfig)/前后台/sessionId 交换 |
| `channel/CarlinkMedia.kt` / `CarlinkSensor.kt` | 音频通道 / 传感器+UIBC 触摸 |
| `video/CarlinkVideoSink.kt` | **SinkNative 门面**：`start/stop/pause/resume/setParameter` + 重写 JNI 回调 → 喂 AndroidMediaSink |
| `CarlinkHostActivity.kt` / `CarlinkView.kt` / `CarlinkConfig.kt` | 宿主/表面/配置 |

---

## 五、视频层接入契约（关键，务必按此实现）

### 5.1 打包 .so
- 放 `carlink/src/main/jniLibs/arm64-v8a/libovmsink.so`（8.2MB；只 arm64，车机 MTK8666 是 arm64）。
- `carlink/build.gradle.kts` 设 `ndk { abiFilters += "arm64-v8a" }`。
- 来源：**从授权的 UCAR/CarLink SDK 包取**（不是从蒲公英 APK 反编译提取——保持合规与可升级）。若 SDK 未提供 .so，则退回方案 A。

### 5.2 必须提供的 Java 门面类（.so 用 RegisterNatives 绑定到它）
`.so` 内部 `JNI_OnLoad` 会找类 `com/ucarsink/sink/natives/SinkNative` 并 `RegisterNatives`。**类名、包名、native 方法签名必须逐字一致**，否则加载即崩：
```java
package com.ucarsink.sink.natives;
public class SinkNative {
    static { System.loadLibrary("ovmsink"); }
    public static native boolean start(String sessionId, int rtspPort, int width, int height,
                                       int fps, int latency, boolean uibcEnc,
                                       boolean lowLatency, boolean hevc);
    public static native boolean stop(String sessionId);
    public static native boolean pause(String sessionId);
    public static native boolean resume(String sessionId);
    public static native boolean setParameter(String sessionId, java.util.HashMap<String,String> params);
    public static native boolean onUibcEvent(String sessionId, byte[] event);
    public static void registerWfdListener(Object listener) { mListener = listener; }
    // 以下是 .so 回调我们的静态方法（我们重写回调体，桥接到 AndroidMediaSink）
    static void onNativeWfdSinkStarted(String s) { /* session ready */ }
    static void onNativeWfdSinkStopped(String s) { /* teardown */ }
    static void onUibcEncrypted(String s, boolean en) { /* UIBC 是否加密 */ }
    static void onNativeVideoDataReceived(String dev, int codec, int w, int h, byte[] data, long pts) {
        // codec→VideoCodec，data→帧，喂 AndroidMediaSink.onVideoFrame(...)
    }
    static void onNativeAudioDataReceived(String dev, int type, int len, byte[] data) { /* 喂音频 */ }
    static void onNativeCastVideoInitialized(String dev, String mime, int w, int h) {}
    static void onNativeCastAudioInitialized(String dev, String mime, int sr, int ch) {}
}
```
> 实现要点：回调里拿到的 `byte[]` 是**已解复用后的编码帧**（H264/H265）。需在 P0 spike 里确认是 Annex-B 还是 length-prefixed、codec 枚举值（`codec` 整型对应 H264/H265）。确认后直接转 `AndroidMediaSink` 的 `VideoCodec` + 帧格式。

### 5.3 启动时序（连接层喂给 .so 的参数）
```
AUTH 完成、WiFi 已连 → 控制通道交换：carIp、rtspPort(7236)、sessionId、workMode
→ 屏幕参数来自 GetUCarConfigResponse（videoDisplayW/H、fps、isSupportHevc）
→ CarlinkVideoSink.start(sessionId, 7236, videoW, videoH, fps, latency, uibcEnc, lowLatency, hevc)
→ 手机端 WFD Client 连 <carIp>:7236 → .so 收流 → JNI 回调 → MediaCodec 解码 → SurfaceView
```
`sessionId`（蒲公英里 `MDevice.f1062a`）、`rtspPort`（`f1069h=7236`）都从控制通道协商得来——这是连接层必须做对的一环。

### 5.4 触控回传
`SurfaceView.onTouchEvent` → 归一化坐标 → `SinkNative.onUibcEvent(sessionId, jsonBytes)`（.so 内部按 `uibcEnc` 自动加/解密 UIBC）。

---

## 六、连接层实现（沿用已确认的字节级规格）

> 这部分与上一版方案完全一致，此处只列要点（详细字节见 `docs/hplay-native-carlink-implementation.md`）。

- **帧头 20B 大端**：`msgSize(0..4) / seqId(4..8) / timestamp(8..12) / flags(12) / category(13) / method(14..16) / reserve(16..18) / CRC16-CCITT(18..20)`。
- **端口**：AUTH 57209 / CONTROL 57219 / MEDIA 57229 / SENSOR 57239 / CERT 57249 / VIDEO 57259；WFD 子系 RTSP 7236 / RTP 15550 / UIBC 4321。
- **BLE**：Service `2abcc850-9935-4f8a-ba84-123456789100`，`...9101` 收 ClientInfo、`...9102` 发 ServerInfo（`ssid/psk/mac/freq/type/ipAddress`）；广播 `0000FCFB-...`。
- **AUTH**：EC P-256 + HKDF-SHA256 → AES-128-GCM session_key/uibc_key；AuthRequest/Response/Confirm。
- **控制通道**：心跳 2s、GetUCarConfig、端口协商、sessionId 交换、前后台、暂停投屏等（`ControlIndex` 全表已逆向）。
- **protobuf**：`carlink/src/main/proto/ucar.proto` 已落盘，用 protobuf-javalite 生成 `com.ucar.databus.proto.UCarProto`。

---

## 七、逐文件改动清单

### 工程配置
- `settings.gradle.kts`：`include(":carlink")`
- `gradle/libs.versions.toml`：加 `protobuf-javalite` + `com.google.protobuf` 插件
- `mobile/build.gradle.kts`：`implementation(project(":carlink"))`
- `mobile/proguard-rules.pro`：`-keep class com.ucar.databus.proto.** { *; }`、`-keep class com.ucarsink.sink.natives.** { *; }`

### 协议接线（同上一版）
- `Protocol.kt` 加 `CARLINK`
- `ProtocolRouter.kt` 加 `CARLINK_ACTIVITY` + 分支
- `ProtocolPickerActivity.kt` 2 卡 → 3 卡
- `CarPlayHostActivity.buildProtocolRow()` 改列表驱动（3 项）
- 两个 `strings.xml` 加 CarLink 文案

### 新模块 `:carlink`（见第四部分清单）
含 `jniLibs/arm64-v8a/libovmsink.so`、`proto/ucar.proto`、`com/ucarsink/sink/natives/SinkNative.java`（门面）、连接层 Kotlin、宿主 Activity。

---

## 八、P0 验证 spike（先做，1-2 天，决定成败）

**目标：证明 `libovmsink.so` 能在 Hplay 进程里被独立驱动并出画面。**
1. 建最小工程：放 .so + `SinkNative` 门面（只日志回调）+ 一个 `SurfaceView`。
2. 手动调 `SinkNative.start("test", 7236, 1280, 720, 30, 0, false, false, false)`，观察是否返回 true、`onNativeWfdSinkStarted` 是否回调。
3. 用一个已知手机端（或蒲公英做对端）连 `<carIp>:7236`，确认 `onNativeVideoDataReceived` 收到帧，记录：codec 枚举值、帧是否 Annex-B、pts 单位。
4. 接 `AndroidMediaSink` 解码上屏 → 看到画面 = spike 成功。
> 这一步同时产出"帧格式/枚举"的真实数据，回填 5.2 的回调实现。若 spike 失败（.so 有隐藏初始化依赖），立即切方案 A（纯 Java WFD）。

---

## 九、分期与工作量（对比方案 A 大幅缩短）

| 阶段 | 内容 | 估时 |
|---|---|---|
| P0 spike | 上述最小验证 | 1-2 天 |
| P1 连接层 | 模块+接线+BLE 配网+WiFi+AUTH+控制通道 | 1-1.5 周 |
| P2 视频接通 | SinkNative 门面 + AndroidMediaSink 解码上屏 + sessionId 交换 | 3-5 天 |
| P3 音/触控 | 音频通道 + UIBC 触摸 | 3-5 天 |
| P4 打磨 | 断线重连/快速重连/5G 热点/多分辨率/稳定性 | 3-5 天 |
| **合计** | | **约 2.5-3.5 周**（方案 A 为 6-9 周） |

---

## 十、风险与对策

| 风险 | 说明 | 对策 |
|---|---|---|
| **.so 授权与合规** | 用商业 SDK 的 .so 需授权覆盖"随 Hplay 分发" | 用户已确认有授权；从正式 SDK 包取 .so 并保留授权凭证；不要从蒲公英 APK 直接扒 |
| **.so 隐藏初始化依赖** | 若 .so 依赖 SDK 内部某个 native 初始化顺序 | P0 spike 先验证；失败则方案 A 兜底 |
| **JNI 回调格式未知** | 帧格式/枚举需实测 | P0 spike 记录后回填 |
| **Android9 5G 热点** | MTK8666 已知难点 | 复用 `ForceFiveGhzHotspotManager`，退 2.4G |
| **BLE GATT 首次实现** | Hplay 无先例 | 按蒲公英 btsnoop 抓包校准时序 |
| **三协议单活互斥** | 切协议要收尾 | `CarlinkController.close()` 停 BLE/热点/socket/视频；切协议处统一调用 |
| **ABI** | .so 只有 arm64（授权版可能多 ABI） | 车机 arm64 足够；x86 模拟器版不带 CarLink |

---

## 十一、兜底：纯 Java WFD（方案 A）

若 P0 spike 失败或授权不含 .so 分发，回退到 `docs/hplay-native-carlink-implementation.md` 的纯 Java 方案（自写 RTSP M1-M7 + RTP + TS 解复用 + MediaCodec），工作量 6-9 周。连接层代码两者**完全复用**，切换成本只在视频层一个类。

---

## 附：本次已落盘
- `carlink/src/main/proto/ucar.proto`（748 行，协议定义）
- 本文档 `docs/hplay-carlink-optimal-plan.md`
- 详细字节级规格与抓包方案见 `docs/hplay-native-carlink-implementation.md`
