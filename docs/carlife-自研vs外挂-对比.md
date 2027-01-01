# CarLife 自研实现 vs 原「外挂引擎」方案 对比

> 结论：自研版已经把 CarLife 从「装一个别人的 App 再拉起来」改成了「自己实现车机端协议栈」。
> 架构干净、权限更少、包体更小、外壳与 CarPlay/CarLink 统一、可控可调；
> 代价是协议面只覆盖当前链路所需，手机端换版本/新特性要自己跟进。
>
> 本文所有数字来自本仓 git HEAD（外挂版）与当前工作区（自研版）的实际代码/产物核对。

---

## 1. 一句话概括两条路线

| | 外挂版（git HEAD，已从工作区删除） | 自研版（当前工作区） |
|---|---|---|
| 一句话 | Hplay 只做「安装器 + 悬浮齿轮」，投屏全靠百度官方车机引擎 `com.muyetuge.carlifevehicle` | Hplay 自己实现 CarLife 车机端协议栈（发现/建链/握手/加密/解码/音频/触摸），引擎不再存在 |
| 仓库里的痕迹 | `carlife/src/main/assets/carlife-engine.apk` + `CarlifeEngine.kt` + `CarlifeOverlayService.kt` | `carlife/src/main/java/com/hpplay/carlife/{protocol,session,crypto,transport,video,audio,usb,proto}/` |

---

## 2. 逐维度对比

| 维度 | 外挂引擎版 | 自研版 | 结论 |
|---|---|---|---|
| 协议实现方 | 百度官方 SDK（引擎内 5.53 MB `classes.dex`，自带 **85 个 `.proto`**） | 本仓手写 protobuf 运行时 + **14 个消息类**（`proto/CarlifeMessages.kt`） | 自研只覆盖当前链路所需消息 |
| Hplay 侧代码量 | **788 行**（`CarlifeEngine.kt` 136 + `CarlifeOverlayService.kt` 212 + `CarlifeHostActivity.kt` 440） | **3448 行**主代码（14 个文件）+ **996 行**单测（6 个文件） | 工作量差 4~5 倍，但换来完全可控 |
| 资产包体 | 引擎 APK **4,461,766 B ≈ 4.26 MB**（内含 4 套 ABI 的 `libBugly_Native.so`） | **0 资产**（`carlife-engine.apk` 已删） | APK 体积直接减 4.26 MB |
| 安装形态 | 首次用 CarLife 时用 `PackageInstaller`（`MODE_FULL_INSTALL`）把引擎当**独立包**装到系统里 | 无安装流程，Hplay 直接起自己的 Activity | 车机上从「两个 App」变回「一个 App」 |
| 权限 | `REQUEST_INSTALL_PACKAGES` + `SYSTEM_ALERT_WINDOW` + `FOREGROUND_SERVICE`(+`SPECIAL_USE`) + `POST_NOTIFICATIONS` + `<queries> com.muyetuge.carlifevehicle` | 只要 `ACCESS_WIFI_STATE` / `INTERNET` / `ACCESS_NETWORK_STATE` | 权限面大幅收敛，安装不再需要「安装未知应用」 |
| 悬浮齿轮 | 必须有 `CarlifeOverlayService`（`TYPE_APPLICATION_OVERLAY`）——因为引擎是全屏独立 App，压住后回不去 Hplay 设置 | **不需要**：自研宿主与 CarPlay/CarLink 同一套外壳，齿轮/三指下滑/状态条原生就在 | 删掉一个易被系统杀、依赖特殊权限的服务 |
| 协议版本 | 引擎自带，改版 = 换 asset + 抬 `BUNDLED_VERSION_CODE` 静默升级 | 自己维护：`CarLifeCompat.VERSION_NAME=2026.01.31.1511-android` / `VERSION_CODE=2026013115` / `CHANNEL=20352101` / `DEVICE_ID=12345678` + 9 项 `FeatureConfig` | **填错手机端直接回 `AUTH_RESULT=false`**（`CarLifeCompat.kt` 注释），需持续跟进 |
| 连接建立 | 引擎内部完成（Hplay 看不见） | `CarLifeWire.kt`：UDP **7999** 监听取手机 IP，再主动连 **7 条 TCP**：CMD 7240 / VIDEO 8240 / AUDIO 9240 / TTS 9241 / VR 9242 / TOUCH 9340 / UPDATE 9440 | 链路可观测、可诊断 |
| 有线 | 引擎内 AOA | `CarLifeAoa.kt`：车机做 Host，AOA 51/52/53 切换，bulk 端点 + 8 字节头 | 自研 |
| 握手状态机 | 引擎内部 | `CarLifeSession.kt`：VERSION(4,1) → MATCH_STATUS → STATISTIC_INFO → MD_INFO/HU_INFO/HU_AUTH_REQUEST → AUTH_RESULT → RSA 公钥 → AES 密钥 → ENCRYPT_READY → FEATURE_CONFIG → VIDEO_ENCODER_INIT | 状态可单测（`CarLifeSessionTest.kt` 等） |
| 内容加密 | 引擎内部 | `CarLifeCrypto.kt`：车机 RSA-2048（X509 Base64 下发）→ 手机 RSA/ECB/PKCS1 回传 16 字节 AES → 会话 AES/ECB/PKCS5（无 IV，仅载荷）；解密失败降级明文；`0x18001` 明文豁免 | 与引擎语义逐条对齐 |
| 视频 | 引擎硬解 | `CarLifeVideoDecoder.kt`：裸 Annex-B H.264 → MediaCodec → Surface；同步泵线程 + 10 ms 输入缓冲等待；硬解失败回退 `OMX.google.h264.decoder` | 1080p/720p 可切（`carlife_video_height`） |
| 音频 | 引擎三路音频 | `CarLifeAudioRouting.kt`：MEDIA=`USAGE_MEDIA` / 导航=`USAGE_ASSISTANT` / VR=`USAGE_MEDIA`，contentType 全部 `SPEECH`；两套策略 `CARLIFE_ENGINE`（引擎实测值）/ `WULING`（车机私有 `cp_media`/`cp_navi` 标签，反射注入、写不进自动降级） | 声道可按车机切换，比外挂更细 |
| 触摸/硬键 | 引擎内部 | TOUCH 通道 `MSG_TOUCH_ACTION` + `MSG_TOUCH_CAR_HARD_KEY_CODE`；`MediaSession` 抢方向盘按键派发权 | 自研 |
| 心跳/超时 | 引擎 10 s 无下行即断 | 1 s 心跳，超时**放宽到 30 s**（切后台回前台不再反复黑屏重连） | 体验更好 |
| 外壳一致性 | 引擎是另一个 App，只能靠悬浮齿轮补入口 | 与 CarPlay/CarLink 共用等待卡片、状态条（`StatusRailView`）、齿轮、设置页 | 一致 |
| 协议外特性 | 引擎自带 BT HFP/AUX、触摸板、加速计等 85 个 proto 的实现 | 未实现（proto 存在但无对应逻辑） | **自研的明确短板** |
| 可维护性 | 跟随引擎，引擎黑盒；出问题只能等版本 | 全链路可读可测（6 个 JVM 单测覆盖帧编解码/会话/音频/TTS） | 自研占优 |
| 合规/分发 | 打包第三方官方引擎并侧载安装 | 全自研，不夹带第三方引擎 | 自研占优 |

---

## 3. 代码位置索引

**自研版**
- 帧格式与常量：`carlife/src/main/java/com/hpplay/carlife/protocol/CarLifeFrame.kt`
- 握手常量（对齐引擎）：`carlife/src/main/java/com/hpplay/carlife/protocol/CarLifeCompat.kt`
- 会话状态机：`carlife/src/main/java/com/hpplay/carlife/session/CarLifeSession.kt`
- 加解密：`carlife/src/main/java/com/hpplay/carlife/crypto/CarLifeCrypto.kt`
- 无线承载：`carlife/src/main/java/com/hpplay/carlife/transport/CarLifeWire.kt`
- 有线 AOA：`carlife/src/main/java/com/hpplay/carlife/usb/CarLifeAoa.kt`
- 视频解码：`carlife/src/main/java/com/hpplay/carlife/video/CarLifeVideoDecoder.kt`
- 音频路由：`carlife/src/main/java/com/hpplay/carlife/audio/CarLifeAudioRouting.kt`
- 宿主界面：`carlife/src/main/java/com/hpplay/carlife/CarlifeHostActivity.kt`（799 行）、`CarLifeController.kt`（465 行）
- 极简 protobuf：`carlife/src/main/java/com/hpplay/carlife/proto/ProtoIO.kt` + `proto/CarlifeMessages.kt`

**外挂版（git HEAD，可用 `git show HEAD:<path>` 查看）**
- `carlife/src/main/java/com/hpplay/carlife/CarlifeEngine.kt`（安装器：包名 `com.muyetuge.carlifevehicle`、`MainActivity`、`BUNDLED_VERSION_CODE=2026013115`）
- `carlife/src/main/java/com/hpplay/carlife/CarlifeOverlayService.kt`（悬浮齿轮）
- `carlife/src/main/assets/carlife-engine.apk`（4,461,766 B，85 个 `.proto` + `classes.dex` 5.53 MB + `libBugly_Native.so` ×4 ABI）

---

## 4. 取舍建议

- **继续自研**的前提：目标机型是已验证的自研链路（当前跑通的是「投屏画面 + 媒体音 + 导航播报 + 触摸/硬键」），且愿意承担百度协议版本跟进。
- **保留外挂作为兜底**的价值：引擎是完整产品（85 proto 覆盖 BT 音频、触摸板、加速计等），一旦自研在协议升级或新机型上卡住，可把引擎 APK 重新放回 `assets` 并恢复 `CarlifeEngine.kt` 快速回退——但要接受 4.26 MB 包体与「安装未知应用 + 悬浮窗」权限。
- **不要混用**：两条路线都叫「CarLife」，同时存在会导致两个入口、两种权限语义与协议版本号不一致，优先保证任何时刻只有一条路线生效。
