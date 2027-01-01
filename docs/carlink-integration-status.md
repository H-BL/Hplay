# Hplay 集成 CarLink —— 实施状态与联调指南

> 目标：在 Hplay（`com.hpplay`，仅 mobile）内**原生实现** ICCOA CarLink 车机端（Sink），
> 不把蒲公英当外挂引擎。连接层自研，视频层复用从蒲公英 APK 提取的 `libovmsink.so`（作者已授权）。

## 一、已完成（可运行、已单测/联调验证）

### 1. 协议接线（三协议）
- `Protocol.CARLINK` 枚举；`ProtocolRouter` 解析到 `com.hpplay.carlink.CarlinkHostActivity`。
- 协议选择页（`ProtocolPickerActivity`）与设置页（`CarPlayHostActivity`）均出现 **CarLink** 卡片。
- 点 CarLink → 实测 `mResumedActivity = com.hpplay/.carlink.CarlinkHostActivity` ✅。

### 2. `:carlink` 模块（自研连接层 + 复用 .so 视频层）
| 文件 | 作用 |
|---|---|
| `proto/CarlinkFrame.kt` | 20B 大端帧头 + **CRC-16/ARC（poly 0xA001，反射式）**，与蒲公英查表逐值吻合 |
| `proto/CarlinkPorts.kt` | 端口/类别/消息类型/数据格式/来源枚举 |
| `proto/CarlinkCodec.kt` | protobuf-lite 编解码（`com.ucar.databus.proto.UCarProto`，protoc 预生成） |
| `auth/CarlinkCrypto.kt` | P-256 ECDH → HKDF-SHA256 → **AES-128-GCM（pgy 分帧）**（JDK JCA，无额外依赖；RFC5869 官方向量通过） |
| `auth/CarlinkAuth.kt` | AUTH 握手（AuthRequest→AuthResponse→AuthConfirm→得手机 IP + 会话密钥；含 serverRandom/authPkHmac/agreementPkSig，逐字节对齐 pgy） |
| `channel/CarlinkChannel.kt` | 通用帧通道（切帧/CRC/可选 AES-GCM 加解密） |
| `channel/CarlinkControl.kt` | CONTROL 通道（心跳/get_port/get_ucar_config/disconnect） |
| `conn/CarlinkConnection.kt` | 车机端 TCP 服务端：监听 **AUTH 57209 / CONTROL 57219 / MEDIA 57229 / SENSOR 57239 / CERT 57249 / VIDEO 57259 六个端口**（对齐 pgy），后四者建链+加解密+保活 |
| `video/NalUtil.kt` | Annex-B / AVCC 归一化、参数集抽取、关键帧判定 |
| `video/CarlinkVideoDecoder.kt` | MediaCodec 异步解码到 Surface（参照蒲公英 VideoPlayerV2：不设 csd，带内 SPS/PPS） |
| `video/CarlinkVideoSink.kt` | 消费 .so 回调：视频→解码器，音频→AAC 解码 |
| `CarlinkController.kt` | 编排：监听→认证→`SinkNative.start(手机IP,7236,…)`→解码上屏 |
| `CarlinkHostActivity.kt` | 宿主全屏 SurfaceView + 状态条 + 切换协议入口 |
| `com/ucarsink/sink/natives/SinkNative.java` | JNI 门面（类名/签名严格匹配 .so 的 RegisterNatives） |

### 3. 实测验证（arm64 Android9 模拟器 `api28_test`）
- Host 稳定运行，**四端口全部 LISTENING**（57209/57219/57239/57229）。
- 用独立 Python 手机端（`/tmp/carlink_phone_sim.py`，仅用标准密码学库）端到端跑通：
  - AUTH 握手成功，双方 **HKDF 派生会话密钥逐字节一致**（车机端 AES-GCM 成功解出 `phoneIp=192.168.232.2`）；
  - 加密 CONTROL 通道建立，车机回 `GetUCarConfigResponse`（双向 AES-GCM 解密成功）；
  - 认证完成即自动触发 `SinkNative.start(host=192.168.232.2:7236) -> true`。
- 18 个 JVM 单测全绿（帧/CRC 5、加密 4、NAL 9）。

## 二、关键实测结论（修正早期假设）
- `SinkNative.start` 第 1 参数是**手机 IP（RTSP 源 host）**，`libovmsink.so` 是 **RTSP 客户端**，主动连 `rtsp://手机IP:7236`。
- 参数顺序 `(host, port, w, h, dpi, fps, uibcEnc, lowLatency, hevc)`。
- `.so` 上报 `wfd_client_rtp_ports: RTP/AVP/TCP;unicast 19000`（RTP over TCP 19000）、音频 `AAC`。
- **解码器必须"收到视频初始化后再建"**：无视频时提前建 MediaCodec 在 swiftshader 模拟器上会被 SIGKILL（真机无此问题，但设计上也更正确）。

## 三、待办（真机 + 真手机联调阶段）
1. ~~BLE 配网服务端~~ ✅ 已实现 GATT Server + 广播（`ble/CarlinkBleServer.kt`，广播字节与 pgy 逐字节一致）。
2. ~~WiFi AP 承载~~ ✅ 已用 `LocalOnlyHotspotManager` 实现（`net/CarlinkHotspot.kt`），SSID/PSK 经 BLE ServerInfo 下发；**绝不主动断当前 WiFi**。真机 nfortek 栈 `setWifiApEnabled` 不可用，走 Tethering/LocalOnlyHotspot。
3. **UIBC 输入反控**（车机触摸/按键 → 手机）：`SinkNative.onUibcEvent` + uibc_session_key。**未实现（P1）**。
4. **SENSOR 上行**（GPS/灯光/档位）、MEDIA 通道具体消息、CERT 通道。`acceptSensor`/`acceptMedia` 目前仅建链打日志，**未实现（P1）**。
5. **真实手机端 E2E**：需要一台装 CarLink 的手机完成 BLE→WiFi→AUTH→推流，验证真实视频帧到达与 codec/帧格式。**待真机联调**。
6. **鉴权增强**：`authPkHmac/agreementPkSig` 已按 pgy 公式实现（见 §五）；"快速连接"（已配对免确认）路径与 `PeerDatabase` 持久化**未实现（P1）**。

## 五、与蒲公英(pgy) 逐字节对齐审计（2026-10-21）
> 此前仅用自写 Python 手机模拟器自洽，未对齐真实手机。对比 pgy smali（`参考 App/蒲公英carlink_0.3.0_4.apk.1`）后，修正 AUTH 加密层如下：

- **会话密钥派生**（pgy `I0/a.a()`）：`shared = ECDH(我方agreement私钥, 手机agreementPk)`；`salt = SHA-256(Na ‖ Nb)`（Na=手机 AuthRequest.random，Nb=车机 32B 随机）；`sessionKey = HKDF-SHA256(shared, salt, "session_key", 16B)`；**uibc_session_key 与 session_key 是同一把**（旧实现误用未 SHA256 的 salt 且派生成两把不同密钥）。
- **AES-GCM 分帧**（pgy `R0/a.c()`/`R0/a.b()`）：载荷为 `[4B BE ivLen][iv][4B BE ctLen][ct‖tag]`，`ctLen = 明文长 + 16`；解密支持多段拼接。旧实现是裸 `iv(12)‖ct`，**与 pgy 不兼容**，已改为分帧（`CarlinkCrypto.aesGcmEncrypt/Decrypt`）。
- **AuthResponse 字段**：`random=Nb(32B)`；`authPkHmac = HMAC-SHA256(SHA256(Nb ‖ PIN), authPkBytes)`；`agreementPkSig = SHA256withECDSA(authPk ‖ Nb ‖ Na)`（用我方 EC 私钥，等价 pgy AndroidKeyStore 私钥）。旧实现缺 `authPkHmac/agreementPkSig` 且 random 仅 16B。
- **PIN 来源**：AP 模式 PIN = 热点密码（`ServerInfo.psk`），已从 `CarlinkHostActivity.hotspotInfo.passphrase` → `CarlinkController.pinProvider` → `CarlinkConnection` → `CarlinkAuth` 全链路贯通。
- **已确认一致**：端口全对（AUTH 57209/CONTROL 57219/MEDIA 57229/SENSOR 57239/CERT 57249/VIDEO 57259、UIBC 4321、RTSP 7236、RTP 15550）；**六端口全部监听**（此前只绑 4 个，已补 VIDEO/CERT）；CONTROL 方法号全对（heartbeat=1/get_port=2/get_ucar_config=24/disconnect=23）；20B 帧头 + CRC-16/ARC；`libovmsink.so` 与 pgy 完全一致（同 md5）；BLE 广播字节、GATT 服务/特征、ClientInfo/ServerInfo 方向与 JSON 键全对。
- **仍存差距**：USB(AOA) 与 WiFi-P2P 两种承载未实现（仅 WiFi AP）；UIBC/SENSOR/MEDIA/CERT 消息体未实现；PeerDatabase 快速连接未实现。

## 四、构建与测试命令
```bash
# 单测
./gradlew :carlink:testDebugUnitTest
# 整包（装车机）
./gradlew :mobile:assembleDebug
adb install -r mobile/build/outputs/apk/debug/Hplay-1.8.1-debug.apk
```
模拟器联调（端口转发后跑手机模拟器）：
```bash
for p in 57209 57219 57239 57229; do adb -s emulator-5554 forward tcp:$p tcp:$p; done
python3 /tmp/carlink_phone_sim.py
```

## 五、2026-10-20 界面统一与可用性修复（已完成并模拟器验证）
1. **协议选择页三卡等高**：CarLink 卡片原比另两张高（副标题"安卓手机 · ICCOA CarLink 无线投屏"过长换行）。
   - 副标题缩短为 `安卓手机 · ICCOA`（en: `Android · ICCOA`）。
   - `ProtocolPickerActivity` 改用自定义 `EqualHeightLinearLayout`，三张卡片强制等高。实测三卡标题 bounds 完全一致（h=185）。
2. **CarLink 宿主不再黑屏**：`CarlinkHostActivity` 重写为与 CarPlay 一致的观感。
   - 全屏 `DefaultBackgroundDrawable` 渐变背景 + 居中「hero 等待卡片」（品牌图标 / 标题 CarLink / 进度条 / 状态药丸）。
   - 状态药丸随连接阶段更新：等待手机连接 / 正在认证 / 认证完成正在建立视频 / 正在建立画面 / 已断开 / 出错。
   - 视频层改用 `TextureView`（与 CarPlay 一致）。关键点：TextureView 必须始终 VISIBLE 才能创建 SurfaceTexture、触发 `onSurfaceTextureAvailable`；空闲时由上层不透明渐变覆盖层遮住，因此不黑屏；`CarlinkVideoSink.onVideoStarted` 回调时才隐藏覆盖层与卡片、露出视频。
   - `SettingsPalette` 由 `internal` 改为 public 供 carlink 模块复用。
3. 模拟器验证：进 CarLink 显示等待卡片（非黑屏）；四端口 LISTENING；手机模拟器完成 AUTH 后状态药丸更新为"Connecting display…"，进程稳定不崩溃；18 项单测全绿。

## 六、CarLife「车上能装、这台手机不行」排查方向（待真机日志）
- 引擎 `carlife-engine.apk`：包名 `com.muyetuge.carlifevehicle`，v1+v2 签名，全 ABI(arm64/armv7/x86/x86_64)，minSdk 21 / targetSdk 33 / compileSdk 36，extractNativeLibs=true。→ Android9 车机安装无障碍。
- 手机侧失败最可能：①未授予 Hplay「安装未知应用」权限（`canRequestPackageInstalls()` 为 false，SDK≥26）；②OEM(小米/华为/OPPO/vivo 等)对 `PackageInstaller` 会话安装的额外拦截；③手机 Android 版本/厂商对 targetSdk33 应用的安装或运行限制；④引擎运行时权限/组件被拦截。
- 精确定位需真机 `logcat`（过滤 `CarlifeEngine`、`PackageInstaller`、`PackageManager`、`ActivityManager`、`AndroidRuntime`）。当前沙箱无法访问该 USB 手机（仅 3080 dsh-web 端口对外，adb 5037/5555 不可达）。

## 七、2026-10-20（续）三宿主统一 + 选协议即授权 + CarLife 背景（1.8.2→1.8.6）
1. **三宿主右上角统一「切换协议」小按钮**：
   - CarPlay：原来没有，新增右上角胶囊按钮（`protocol_home_switch`）；原右上角的连接状态药丸(stageStatus)移到左上角，避免重叠。
   - CarLife：原为大按钮，改为右上角小胶囊（`withCornerSwitch` + `cornerSwitchButton`，覆盖已安装 pad 页与安装引导页）。
   - CarLink：本就是右上角小按钮，文案改用 `protocol_home_switch` 资源。
2. **选协议阶段即请求授权**（不再只在点 CarPlay 时才弹）：`ProtocolPickerActivity.onCreate` 里请求与 CarPlay 相同的运行权限（Android13+ 蓝牙连接+附近WiFi；Android12 蓝牙+定位；更低 定位），随后引导**悬浮窗特殊权限**（AirPlay 屏幕镜像/画中画需要）。验证：撤销定位后进选协议页先弹权限框，授权后再进跳转悬浮窗设置页。
3. **CarLife 宿主背景**：由纯色 `setBackgroundColor` 改为与 CarPlay/CarLink 一致的 `DefaultBackgroundDrawable` 全屏渐变。
4. 打包硬性规则：每次改完代码重新打包前必须先升版本号（versionCode+1、versionName 升位）。本轮 1.8.2→1.8.6，最终产物 `Hplay-1.8.6-debug.apk`(versionCode 1806)。

## 八、2026-10-20（续）品牌 logo 收敛（1.8.7）
- 三个协议共用的 `DefaultBackgroundDrawable` 之前会绘制 `ic_brand_mark`（C 播放箭头 = xcertplay 旧 logo），导致三协议背景里都有 xcertplay logo。已移除背景中的品牌绘制，只保留渐变+橙色光晕。
- CarLife 宿主（已安装 pad 页 + 引擎安装引导页）补上橘子 logo（`ic_brand_fruit`，96dp），与 CarPlay/CarLink 等待卡片一致。
- 结果：全 App 只保留橘子 logo；三协议背景干净统一。产物 Hplay-1.8.7-debug.apk(1807)。
