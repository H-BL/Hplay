# CarLink P0 Spike —— 运行与验证清单

> 目的：证明 `libovmsink.so` 能在 Hplay 进程内被加载并驱动，RTSP sink 在 :7236 起监听，且能把编码帧回传给我们。这一步决定"复用 .so"方案是否成立。

## 已就绪的产物
| 文件 | 说明 |
|---|---|
| `carlink/src/main/jniLibs/arm64-v8a/libovmsink.so` | 从蒲公英 APK 提取（8.2MB，sha256 `311b7dcd…b0df1`）。Gradle 打包时自动 strip 调试符号 → ~1.45MB，功能不变 |
| `carlink/src/main/java/com/ucarsink/sink/natives/SinkNative.java` | JNI 门面类，**包名/类名/方法签名与 .so 的 RegisterNatives 表逐字一致**（已核验签名表） |
| `carlink/src/main/java/com/ucarsink/sink/natives/SpikeProbe.java` | 帧探针：打印前 30 帧的 codec 枚举/尺寸/pts/是否 Annex-B/头 24 字节 |
| `carlink/src/main/java/com/hpplay/carlink/CarlinkSpikeActivity.java` | spike 宿主：加载 .so → `start()` → SurfaceView + 日志 |
| `settings.gradle.kts` / `mobile/build.gradle.kts` | 已注册 `:carlink` 并依赖；`mobile/proguard-rules.pro` 已加 keep |

> ⚠️ **必须 arm64 真机**。`libovmsink.so` 只带 arm64；`emulator-5556`（x86）加载会 `UnsatisfiedLinkError`，不能用来验证。

## 前置：设备上线
当前 `127.0.0.1:5557` 与 `emulator-5556` 均 offline。恢复后：
```bash
adb connect 127.0.0.1:5557
adb devices          # 需显示 device 而非 offline
```

## 安装
```bash
cd /Users/houbaoling/xcertplay
./gradlew :mobile:assembleDebug
adb -s 127.0.0.1:5557 install -r mobile/build/outputs/apk/debug/Hplay-1.8.1-debug.apk
```

## 运行
```bash
adb -s 127.0.0.1:5557 shell am start -n com.hpplay/com.hpplay.carlink.CarlinkSpikeActivity
adb -s 127.0.0.1:5557 logcat -c
adb -s 127.0.0.1:5557 logcat | grep -E "CarlinkSpike|SinkNative|SinkProbe|ovmsink"
```

## 判定标准（按顺序）
1. **加载成功**：logcat 出现 `SinkNative: loaded libovmsink.so OK`；无 `loadLibrary(ovmsink) FAILED` / `JNI_OnLoad, registerNatives error` / `UnsatisfiedLinkError`。
   - 若失败：多半是方法签名或类名不符 → 用 `strings libovmsink.so | grep -E '\(L'` 复核签名表，改 `SinkNative.java`。
2. **start 返回 true**：出现 `SinkNative.start returned: true`。
   - 若 false：`start()` 前置条件未满足（可能需先 `setParameter` 某些参数，或 sessionId 格式）。
3. **端口监听**：
   ```bash
   adb -s 127.0.0.1:5557 shell "netstat -ltnp 2>/dev/null | grep 7236 || ss -ltnp | grep 7236"
   ```
   出现 `:7236 LISTEN` → .so 的 WFD RTSP Server 起来了。
4. **收到帧（关键）**：用一个 WFD 源连 `<车机IP>:7236`。可用：
   - 蒲公英 App（另一台车机/或本机装蒲公英当"手机端"不现实），更实际是用一台支持 CarLink 的手机，走完整配网连到本车机；
   - 或先只验证 1~3 步（证明 .so 可驱动 + 监听），帧契约留到连接层打通后再抓。
   收到帧时 `SinkProbe` 会打印：
   ```
   VIDEO#1 dev=.. codec=? 1280x720 len=? pts=? annexB=true head=00 00 00 01 67 ..
   ```
   **要记录**：`codec` 枚举值（H264/H265 分别是几）、`annexB` 真假、`pts` 单位（us 还是 ms）。

## 回填到正式实现
- 用上面记录的 `codec` 枚举与帧格式，实现 `CarlinkVideoSink` 里 `onNativeVideoDataReceived → AndroidMediaSink.onVideoFrame(VideoCodec, annexB)`。
- 若 `annexB=false`，说明是 length-prefixed，用 `MediaCodecSupport` 的 length→AnnexB 转换。
- `pts` 单位用于 `presentationTimeUs`。

## 若 spike 失败
退回纯 Java WFD 方案（`docs/hplay-native-carlink-implementation.md`）：自写 RTSP M1-M7 + RTP + TS 解复用 + MediaCodec。连接层代码完全复用，仅替换视频层一个类。

---

## ✅ P0 实测结果（2026-10-20，模拟器 api28 arm64 实测通过）

在 arm64 Android9 模拟器（`api28_test`）上实测，结论如下。

### 1) .so 可加载、可驱动 —— 成立
```
I ICCOA_JNI: JNI_OnLoad!
I SinkNative: loaded libovmsink.so OK
I ICCOA_JNI: native_wifidisplay_start,host:127.0.0.1, port:7236
I ICCOA_JNI: NativeRemoteDisplay started!
I RemoteDisplay: start WifiDisplaySink,host: 127.0.0.1:7236,1280:720, dpi:240, fps:30
I SinkNative: onNativeWfdSinkStarted session=[127.0.0.1:7236]
I CarlinkSpike: SinkNative.start returned: true
I WifiDisplaySink: We're now connected.     <-- .so 主动连上了我们的假服务器
```

### 2) 重大语义修正（推翻早期假设）
| 早期假设（错） | 实测真相（对） |
|---|---|
| `start()` 第 1 参数是本地 sessionId，.so 本地监听 7236 | 第 1 参数是**手机 IP（source host）**，.so 是 **RTSP 客户端**，**连出**到 `rtsp://<手机IP>:7236` |
| 参数顺序 `(id, port, w, h, fps, latency, …)` | 实为 `(host, port, w, h, **dpi, fps**, uibcEnc, lowLatency, hevc)`（日志 `dpi:240, fps:30`） |
| RTP 走 UDP 15550 | sink 上报 `wfd_client_rtp_ports: RTP/AVP/TCP;unicast 19000 0 mode=play` → **RTP over TCP，端口 19000** |
| 音频 LPCM | sink 上报 `wfd_audio_codecs: AAC 0000000F 00` → **AAC** |

> 这些都是 `.so` 内部的默认能力，未必需要连接层干预（`SinkNative.setParameter` 可覆盖部分）。连接层要做的是把 `host=手机IP` 喂对，并让手机端走标准 WFD 流程即可。

### 3) 抓到 .so 的 WFD 能力集（对连接层/对端适配是黄金数据）
主动发 M1 `GET_PARAMETER` 后，`.so` 回的 200 响应正文：
```
wfd_car_display_mode: mode=0;display=1280:720;dpi=240;fps=30
wfd_video_formats: 28 00 01 01 ffffffff ffffffff ffffffff 00 0000 0000 00 none none
wfd_audio_codecs: AAC 0000000F 00
wfd_client_rtp_ports: RTP/AVP/TCP;unicast 19000 0 mode=play
wfd_uibc_capability: input_category_list=GENERIC;generic_cap_list=Keyboard, Mouse, SingleTouch;hidc_cap_list=none;port=none;uibc_encrypted=true
ovm_control_capability: supported
wfd_standby_resume_capability: supported
```
> 注：`wfd_video_formats` 里 `ffffffff` 是"全部格式都支持"的掩码，`28`=native/CEA 分辨率集，`01 01`=profile/level。说明该 .so 对编码格式非常宽容，适配不同手机端压力小。

### 4) 尚未验证的部分（需真机 + 真手机）
- **真实视频帧到达**：需要一台真 CarLink 手机端走完 BLE 配网 → WiFi → AUTH → 控制通道 → 让手机把 RTSP/RTP 推给车机的 `host`，才能触发 `onNativeVideoDataReceived`，确认 codec 枚举与帧格式（Annex-B / length-prefixed）。模拟器无法产生真实手机推流，故此项留待真机联调。
- **参数顺序里 `dpi/fps` 的精确语义**：已从日志确认标签，但 `lowLatency/hevc` 两个 bool 的真实作用需真机对比。

### 结论
**"复用 libovmsink.so" 方案成立，风险最高的 JNI 加载/驱动/RTSP 客户端行为已全部实测通过。** 后续 P1 连接层（BLE/AUTH/WiFi/控制通道）把真实手机 IP 与 RTSP 流程接上，即可进入 P2 真实出画。
