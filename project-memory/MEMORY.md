## 参考 App Wplay（fork）
- Wplay 1.3.0/1.3.1 为 xcertplay 商业 fork；包名 `com.shilapi.xcertplay`；混淆 `defpackage.*`
- 无线两能力已移植本项目
- hotspot repair 走 ADB(localhost:5555) 改已保存配置；F510C 无 root 方案

## 测试环境
- 测试车机：MTK8666 Android9，`spm8666p2_64_car`，userdebug
- 真机：127.0.0.1:5557(root, spm8666p2_64_car, Android 9)，debug APK

## 投屏链接后隐藏右上角「切换协议」按钮（2026-10-26）
- **现象/诉求**：carlife / iccoa(CarLink) / CarPlay 投屏链接成功后，用户反馈右上角仍有一个「切换协议」圆角小按钮，应该隐藏（驾驶中误触会切走协议）。
- **按钮三处来源（统一叫"切换模式"是用户口语）**：
  - CarPlay：`common/.../CarPlayHostActivity.kt` 的 `switchProtocolButton`（Gravity.TOP|END，R.string.protocol_home_switch）。
  - CarLink(ICCOA)：`carlink/.../CarlinkHostActivity.kt` 的 `switch`（同名 Gravity.TOP|END）。
  - CarLife：`carlife/.../CarlifeHostActivity.kt` 的 `cornerSwitchButton`（经 `withCornerSwitch()` 叠加在 pad 与安装页右上角）。
- **判定"已链接"的锚点（各不相同，勿混用）**：
  - CarPlay 用 `activeScreenStreamTypes.isEmpty()`：在 `updateDebugOverlays()` 里与设置齿轮同步显隐——未连显、已连隐。
  - CarLink 用 `videoReady`：`onVideoStarted` 回调里置 GONE，并新增 `updateSwitchProtocolVisibility()` 在 `showConnectionInfo()` 兜底（onResume 回等待态时恢复 VISIBLE）。
  - CarLife 用 `openEngineWithOverlay()`（引擎启动=链接）：启动引擎前把按钮 GONE；`showPad()`（从悬浮齿轮回主页）恢复 VISIBLE。CarLife 引擎是独立 App，无内置切换入口，故未链接时该按钮是唯一的协议切换出口——**不要整体删按钮，仅链接后隐藏**。
- **未删按钮本身**：链接前（等待/未安装/主页 pad）仍需它回到协议选择页。

## Release 1.9.12 (1822) — 隐藏链接后右上角「切换协议」按钮（2026-10-26）
- 版本：1.9.11(1821) → **1.9.12(1822)**（versionCode 顺序 +1，非注释里的公式）。
- 内容：上一节「投屏链接后隐藏右上角切换协议按钮」修复（CarPlay/CarLink/CarLife）。
- 构建：`./gradlew :mobile:assembleRelease` 成功（R8 + shrinkResources + 签名）。
- 产物：`mobile/build/outputs/apk/release/Hplay-1.9.12.apk`，~17.2MB，签名 CN=Hplay（SHA-256 309e9a15…），versionCode=1822/versionName=1.9.12。
- SHA-256：`cef6e04bb62596bd02c2ffc3e046862a3b6470261f945467efb828793be4f98c`。

## 目标与构建
- **交付 `:automotive`，不再编 `:mobile`**（用户 2026-10-29 明确要求；此前「只做 mobile，弃 AAOS」的结论已作废）
- **为什么用 automotive：声道分离**。`automotive/src/main/res/values/config.xml` 里
  `config_advanced_audio_channel_mapping=true`，而 `mobile` 是 `false`。
  该开关读入 `CarPlayHostActivity.advancedAudioChannelMappingSupported`，决定 music→MEDIA(3) /
  导航→NAVIGATION(11) / 通话→PHONE(12) 的分声道行为。mobile 声全挤一个通道，不能用。
- **automotive 必须带 CarLife + CarLink**：两个协议 Activity（`CarlifeHostActivity`/`CarlinkHostActivity`）
  和 `assets/carlife-engine.apk`、`lib/arm64-v8a/libovmsink.so` 都要进包。
  已在 `automotive/build.gradle.kts` 补 `implementation(project(":carlife"))` / `(project(":carlink"))`。
- 两包 `applicationId` 同为 `com.hpplay`，同一台车机只能装其一，互相覆盖；`minSdk` 分别是 28 / 24。
- 装车机 APK：`automotive/build/outputs/apk/debug/Hplay-<版本>-debug.apk`（~42MB）
- common/shared 共用业务
- 构建：`./gradlew :automotive:assembleDebug`
- 出包后必查：`aapt2 dump resources <apk> | grep -A2 config_advanced_audio_channel_mapping` 应为 `true`；
  manifest 里要有 `CarlifeHostActivity` / `CarlinkHostActivity`

## 无线适配：Android9 信道读回
- JNI `LegacyHotspotNative.query(ifname)->int[3]`(errno,freq mantissa,exp)；`SIOCGIWFREQ` 直读；参考 `liblocal_hotspot_radio.so`
- 文件：`local_hotspot_radio.c`、`LegacyHotspotRadio.kt`、`HotspotRadioChannel.kt`
- 回退顺序：SoftAp 配置→SoftApCallback→驱动→0(auto)

## 无线适配：Android13+ 5GHz LOHS
- 反射 `SoftApConfiguration.Builder`(ssid/passphrase WPA2/setChannel(149,band=2) 或 setBand(2)) + `startLocalOnlyHotspot`
- 启动前检测到 2.4GHz 客户端先 disconnect()
- `SoftApChannelReader` 用 Proxy 代理 `WifiManager.SoftApCallback`（内部类不可代理）
- "Prefer 5 GHz" 开关仅 LOHS 显示

## F510C 5GHz 热点（结论：普通应用拉不起）
- 结论：普通应用无法真拉 5GHz SoftAP；此前"真机验证通过"为假成功（框架默认 AP，SSID `AndroidShare_7047`/`F510C-000000`）
- 真机复核：ap0 不存在、hostapd 未运行、`SoftApManagerReturnCodeCounts SUCCESS=0` → 无热点
- 频段仅由框架 `apBand` 决定：`setWifiApConfiguration` 写 TX49/读回 TX48；TX49 仅 uid1000 接受，root/app 均 SecurityException
- 写入：`/system/xbin/runconuid -u 1000 -g 1000 app_process -Djava.class.path=<dex> /system/bin HotspotAp set 1 <pkg>`
- dex：`shared/src/main/assets/hotspot/hotspot_ap.dex.b64`（5620B，md5 `0c81047c80b81871c55ddf32942e7404`，仅 `LHotspotAp;`）
- 拉热点走 `TetheringController`（`IConnectivityManager` TX24/25，`TETHERING_WIFI=0`）；需先 `appops set com.hpplay WRITE_SETTINGS allow`
- `softap.conf` 无 band（默认 2.4GHz）；`hostapd_ap0.conf` 框架重写，改文件无效；`channel=149` 非权威
- 国家码不达驱动：`service call wifi 27 s16 US` 回读 US，但 `iw reg get` 仍 `country 00`，5GHz 被监管域禁；`CountryCodeResponse` 只解析回读，误判解锁
- `SUCCEEDED` 判据弱：`awaitSoftApUp()` 只查 ap0 UP，看不到频段；UI "5GHz/channel=149" 仅写入值
- 验收看真实射频：`hostapd_cli -i ap0 status` 的 `freq=`（曾测 5785/5805，不可信）
- adb 坑1：非 PTY 下 app_process 忽略 `CLASSPATH`，须显式 `-Djava.class.path=<dex>`
- adb 坑2：`runconuid` stdout 为 adbd socket 时丢，须 `… 2>&1 | cat`
- `forceEnable()` 先 `svc wifi disable`，开关默认关；拉 SoftAP 断 wlan0 adb，恢复靠 `svc wifi enable`（~40–90s）
- 关键文件：`FiveGhzHotspotCommands.kt`、`ApBandHelper.kt`、`SoftApRadio.kt`、`ForceFiveGhzHotspotManager.kt`、`ForcedFiveGhzHotspotManager.kt`、`HostapdConfig.kt`、`TetheringController.kt`、`BootReceiver.kt`、`CarPlayHostActivity.kt`
- 待办：①诚实上报（ap0 UP + `iw dev ap0 info` 真实 freq，非5GHz报失败）②真打通需动框架层（softap.conf band+重启 wifi 或放开 regdomain），风险高、断车机 Wi-Fi

## CarPlay 音频：声道与焦点
- 声道按 usage 分开：music→MEDIA(声道3)、导航 alert→NAVIGATION(11)、通话→PHONE(12)
- 焦点/闪避未分开：`CarPlayAudioFocus` 全 App 共享一把 `AUDIOFOCUS_GAIN`（首个流定 AudioAttributes，其余复用）
- `onFocusChange` 对 LOSS/LOSS_TRANSIENT/CAN_DUCK 一律 `pause()` 所有轨（含音乐），并 `setWillPauseWhenDucked(true)` → 音乐被暂停非压低

## CarPlay 微信/QQ 语音消息（input=true 录音流）— 2026-10-30
- 现象（仅 CarPlay 车载场景）：微信按住说话点一下就自动取消 / 微信能发但不能播放语音条、QQ 与抖音录音发不出去。
- 根因：`CarPlayMediaEngine.onAudio` 把所有音频 SETUP 一律当播放流处理。iPhone 发来的 `input=true` 录音 SETUP 被回了本地 `dataPort/controlPort`（还去 listen），麦克风却从未启动；几秒后 iPhone 拆流 → 微信判定失败、QQ 录无声。不是采集质量问题。
- 第一次修复（1.9.19）：input 走独立 `onMicrophoneSetup`，立即启动 uplink，但**把 SETUP 回包改成只含 `{type, streamConnectionID}`、不返回端口** —— 这是错的，实测回归。
- 实测证据（2026-10-30 1.9.19 日志 `20261030-123557`，同一会话 6 次 input SETUP 全在 15–40ms 内被 TEARDOWN）：对比 1.9.18 日志 `20261030-100124`，同样类型的 input SETUP 带 dataPort/controlPort 回包时能活 4–6s（正好是一次按住说话时长）。**iPhone 要求 input 流的 SETUP 回包照常带 dataPort/controlPort，缺了它 30ms 内就拆流**（微信 playAndRecord 会话因此整体失败：既录不了也放不了）。
- 最终修复（1.9.20/1830，日志增强 1.9.21/1831）：input 流仍走正常播放流路径（listen + 回 `{type, dataPort, controlPort, streamConnectionID}`），但**在 SETUP 当场就注册并启动麦克风 uplink**（`pendingMicrophone` + `sink.onMicrophoneStarted`），不再等 session 级 SETUP（iPhone 根本不再发）。TEARDOWN/关会话经 `stopMicrophone` 停 uplink。
- 判别：`stream.plistBoolean("input")`（bplist 解码是 Boolean，兼容 1/"true"）；`requestedMicrophonePort` 规则对齐参考 App DiPlay：`telephony`/`speechrecognition` 恒视为麦克风流，其余 audioType 看 `input` 标志；仍需 dataPort ∈ 1..65535。**只凭 dataPort 存在判别会把播放流误当麦克风**（1.9.18 老逻辑的隐患）。
- 非通话流不再把 `AudioManager.mode` 切到 `MODE_IN_COMMUNICATION`：`microphoneNeedsCommunicationMode(audioType)` 只对 `telephony` acquire。
- 参考 App 佐证（DiPlay 0.2.20 反编译，`CarPlayMediaEngine.onAudio`）：type=100 的 input 流照样 listen 并回 dataPort/controlPort；麦克风另有 `MicrophoneStart`/`scheduleSilentStart(500ms)` 兜底，`wantsMicrophone` 对 telephony/speechrecognition 恒 true。
- 单测：`CarPlayMediaEngineTest`（input SETUP 立即启动 + 回包必须带端口 + input 判别 + plistBoolean）、`MicrophoneSourceTest`（mode 只对通话）；日志 `commMode=`。
- 版本：1.9.19(1829) → **1.9.20(1830)** → **1.9.21(1831)**（同修复，补 `Audio: microphone start/stop` 进会话日志，服务端上传的日志才看得到麦克风是否启动）。
- 1.9.21 实测（日志 `20261030-133222`）：微信/QQ **能听别人的语音**（播放恢复），input 流存活 11.2s / 7.0s，`Audio: microphone start type=100 audioType=speechrecognition codec=OPUS rate=48000 frameMs=20 targetPort=53388/60152` 正常打出，`Audio: microphone stop` 成对 → **协议层/启停已正确**；剩余问题是"自己发出去是空白无声音"，即采集或编码侧。
- 1.9.22(1832) 针对空白录音：1) `MicrophoneUplink` 增加会话日志：`Audio: uplink start type=… source=… rate=… commMode=…`、每秒 `Audio: microphone level … peak=NN%`、`Audio: microphone first packet … peak=… head=…`、读失败/编码 fallback 全部写入会话日志；2) **数字静音自愈**：非通话流采集到连续 300ms 全零 PCM（9600B @16k mono）即按 `VOICE_RECOGNITION → VOICE_COMMUNICATION(+MODE_IN_COMMUNICATION) → MIC` 阶梯换源重启录音（先开新录音器再释放旧的，最多 2 次），并把换源原因写进日志；3) `AndroidMediaSink` 新增 `onLog` 回调，`CarPlayHostActivity.createMediaSink` 注入 `appendSessionLog`（只写文件，不碰主线程的屏幕日志）。

## 统一出包目录 `APK 打包/`（2026-10-30 起，用户要求）
- 所有打包产物统一放仓库根目录的 **`APK 打包/`**（用户指定名称，含空格）；目录不存在时已创建。
- 自动化：`automotive/build.gradle.kts` 里 `assembleDebug` / `assembleRelease` 通过 `finalizedBy(collectDebugApk / collectReleaseApk)`，每次打包后自动把 `build/outputs/apk/<buildType>/*.apk` 拷进该目录（Copy 任务，不移动原产物）。
- 权威产物仍是 `automotive/build/outputs/apk/<buildType>/`（AGP/CI 依赖它）；`APK 打包/` 只是给人取包的统一入口。
- `.gitignore` 已加 `/APK 打包/`：出包产物不入库，目录空时无需提交。
- 当前内容：`Hplay-1.9.19-debug.apk`（1829）、`Hplay-1.9.20-debug.apk`（1830）、`Hplay-1.9.21-debug.apk`（1831）、`Hplay-1.9.22-debug.apk`（42MB，versionCode 1832 / versionName 1.9.22，最新）。

## 设置精简（已实现，2026-10

## 2026-10-19

## 2026-10-19 睡眠唤醒自启动（无 boot 广播）保活方案
- 现象：冷重启自启正常；熄火后多数是睡眠(少数关机)，睡眠唤醒不发 boot 广播，BootReceiver 收不到→CarPlay 不回前台。
- 方案：新增无障碍服务 `com.hpplay.StartupKeeperService`（`common/.../StartupKeeperService.kt`），用系统必绑的 AccessibilityService 当"系统已醒"探针：
  - 唤醒信号三选一：运行时 `ACTION_SCREEN_ON`/`ACTION_USER_PRESENT` 接收器、`onServiceConnected`（系统 resume 重新绑定即视为醒）、`TYPE_WINDOW_STATE_CHANGED`(非本包，仅唤醒后 35s 窗口内)。
  - 仿 BootReceiver 做脉冲 0/3/8/14/22/30s 多次拉前台（单次会被原厂桌面 boot 回抢盖回，实测 3s 单发会被盖；脉冲后稳定）。
  - `HostVisibility`(进程内 AtomicBoolean) 由 Activity onResume/onPause 维护，前台则不动，避免打扰用户；`loadAutoStartOnBoot` 关闭时不动。
  - 35s 去重把唤醒事件突发合并为一次。
- 使能：泛化 `UsbAccessibilityAutoConfirm`（shared）新增 `applyKeeper/isKeeperEnabled`、`commands(...,serviceClass)`；仍走 RootShell(回环 adbd, uid0)。Activity 在 `autoStartOnBoot` 时 onStart `ensureStartupKeeperEnabled()` + 启动页开关打开时调用；启动页加保活状态 pill(启用/需无障碍)。
- 注意：Android 9 无公开 `TYPE_SCREEN_STATE_CHANGED` 常量，改用运行时 SCREEN_ON 广播。
- 真机验证(127.0.0.1:5557, Android9, spm8666p2_64_car, root)：`input keyevent 223`(sleep)→`224`(wake) 后 keeper 记录 `reviving...(screen-on)`→`launch CarPlay pulse 3000ms`，CarPlay 保持 mResumedActivity 穿过 30s 桌面回抢窗口。
- 版本 1.4.8/1408；`mobile/build/outputs/apk/debug/Hplay-1.4.8-debug.apk`。

## 2026-10-19

## 2026-10-19

## 2026-10-19

## 2026-10-19

## 2026-10-19
## CarLife 阶段二~四完成（自包含方案，v1.5.0）
- **:carlife 模块**（`com.hpplay.carlife`，build.gradle.kts 用 com.android.library，依赖 :common；mobile 依赖它）。设置：settings.gradle.kts include(":carlife")。
- **自包含做法**：把独立 CarLife 引擎 APK（com.muyetuge.carlifevehicle，4.4MB 自包含百度 CarLife SDK，非本仓源码）作为 `carlife/src/main/assets/carlife-engine.apk` 打进 Hplay。首次用 CarLife 时由 `CarlifeEngine.install()` 用 `PackageInstaller` 流式安装（MODE_FULL_INSTALL，无 root），装好即启动。理由：引擎 dex 内资源 ID(0x7f)已烘焙，不能 merge 进 Hplay 资源；只能作为独立 package 共存。
- **授权链**：Android9 首次装需"安装未知应用"（appop REQUEST_INSTALL_PACKAGES）。`CarlifeHostActivity.startInstallOrPermission()`：`canRequestPackageInstalls()` 为假则跳 `ACTION_MANAGE_UNKNOWN_APP_SOURCES`，`onResume` 里 `awaitingPermission` 自动重试。manifest 声明 `REQUEST_INSTALL_PACKAGES` + `<queries><package com.muyetuge.carlifevehicle>`（API30+ 可见性）。
- **CarlifeHostActivity 双态**：引擎已装→CarLife 主页 pad（打开 CarLife / 切换协议）；未装→一次性安装页（安装 CarLife 引擎 / 切换协议，带引导文案）。因外部引擎无 Hplay 设置界面，pad 就是协议切换入口。
- **PackageInstaller 坑**：结果经 PendingIntent 广播(自定义 action + `setPackage`)回传；`STATUS_PENDING_USER_ACTION` 时取 `Intent.EXTRA_INTENT`(不是 PackageInstaller.EXTRA_INTENT!) 启动系统确认 Activity；`STATUS_SUCCESS` 才开引擎。PendingIntent 需 `FLAG_MUTABLE`(S+)。
- **ProtocolRouter 解析顺序**：ownCarlifeComponent(:carlife 的 CarlifeHostActivity) → externalCarlifeComponent → 回退 CarPlay。现在 own 恒存在，所以恒进 CarlifeHostActivity。
- **构建**：debug 26.8MB（未压缩 asset 直塞），release 7.47MB（压缩）。全部 lint/单测通过。
- 仍存的环境限制：CarPlay 主机在无 iPhone 时处于"等待 MFi 协处理器"，设置齿轮 0x0 不可点，故 CarPlay 设置内协议切换只能代码级确认。

## 2026-10-19
## VideoInCar (iOS 26/27 "CarPlay with AirPlay video") — v1.7.0
- 官方同屏形态：同一 CarPlay(AirPlay) 会话里 iPhone 把媒体 URL(insertPlayQueueItem)交给车机自播(Media3 ExoPlayer)，CarPlay UI 在下面保持连接；不是两路独立会话，故 cjtp(纯 AirPlay 镜像、无 CarPlay)无法实现。
- 协议要点(全移植自 DiPlay 0.2.20/0.2.21)：/info 必须带 videoPlaybackInfo(否则拆会话)；SETUP enabledFeatures 需回 videoPlayback；setVideoPlaybackAllowed 走 POST /command；type-130 的 VideoSettingsChannel(UUID BB493F61…)必须接受否则拆会话(ChaCha20-Poly1305,2字节LE长度,32字节头,sync→rply)；远程控制会话 controlType=1 无 socket，UUID A6B27562…/E3DC3EA6…，消息走 POST /command + X-Apple-StreamID + {params:{data:bplist}}；消息类型 insertPlayQueueItem/setRate/seek/stop/playbackInfo/property/error/playbackState/unhandledURL；requestUI "videoplayback:"。FairPlay(Apple TV+)放不了，普通 http(s)(Safari)可播。
- Hplay 落地：shared/airplay/VideoInCar.kt(协议常量+info+builders+parseItem+isPlayableUrl+featuresEx)、VideoSettingsChannel.kt、orchestration/CarPlayVideoListener.kt；AirPlaySession 加 videoInCar 字段/SETUP 协商/sendRemoteControlMessage/VideoPlaybackAvailability(等 SETUP+event 就绪再发,去重)/handleCommand 的 X-Apple-StreamID 路由+requestUI 分流；CarPlayMediaEngine.onDataStream 先走 videoDataStream(设置通道 listen + 远程会话分配 streamID,VIDEO_SETTINGS_STREAM_ID=2,FIRST_REMOTE=3)；CarPlayController.videoListener + sendVideoMessage。
- 关键设计：用户要求"开关开=强制 P 档"(不读真实档位)，故 VideoInCar.allowed=开关状态，无需 ParkedState/VideoInCarGate(已删除)。common/CarPlayVideo 编排、CarPlayVideoView 是半屏面板(右侧约46%宽,可切全屏)而非 DiPlay 全屏——因为要"画面同时可见":root 透明且 isClickable=false，面板外触摸穿透到 CarPlay 手势层；ExoPlayer 音频与 CarPlay 音频并存。IphoneResolvingDataSource 处理 app 自定义 scheme(unhandledURL 问 iPhone)。
- 依赖/开关：media3-exoplayer/hls/ui(1.11.1)加到 common；设置"显示与视频"分类加 VideoInCar 开关(默认关)，持久化 prefs key video_in_car；createAirPlayConfig 里 VideoInCar.allowed=videoInCar 并传 videoInCar。启动日志含 videoInCar=。
- 未验证：台架无 iPhone 配对，视频链路(协议握手/叠加层 z-order/触摸/音频并存)需真车真机 iOS27 实测。

## 2026-10-20
## cjtp(AirPlay镜像接收) 本地构建配方 /tmp/cjtp
- 用途: iPhone 屏幕镜像接收(UxPlay 定制), 与 Hplay CarPlay 同机共存。
- 包名 com.hbl.carairplay; 悬浮窗 TYPE_APPLICATION_OVERLAY+FLAG_NOT_FOCUSABLE, 可浮在 CarPlay 之上。
- 为共存已改: Prefs.kt DEF_SERVER_PORT 7000→7100, DEF_SERVER_NAME→"CarAirPlay-Mirror"(避开 Hplay CarPlay 的 7000+_airplay._tcp); versionCode5/0.1.4-coexist; build.gradle 加 buildToolsVersion "36.0.0"。
- 构建坑(已解决): ①git submodule 需钉到 gitlink 记录的 commit(不是默认分支): UxPlay 21eef8d/libplist f41b1ea/openssl-cmake 4edd36a/ffmpeg 38b8833, 且要 `git -C <sub> reset --hard HEAD` 才能出工作区文件; ②openssl-cmake 从 mirror.viaduck.org 下载 3.4.4 失败→预下 https://github.com/openssl/openssl/releases/download/openssl-3.4.4/openssl-3.4.4.tar.gz 到 /tmp 并把 BuildOpenSSL.cmake 的 URL 改本地 + URL_HASH SHA256=7bdf55ac20f2779e99e5eca306f824fad2b37dee5a06cc35ed5a8b85a6060010; ③本机需 platforms;android-36 + ndk 27.0.12077973 + cmake 3.22.1 + build-tools 36; ④gradle-8.11.1 发行包下载易损坏, 需校验 sha256 f397b287... 后手动 unzip 并 touch .ok。
- 产物: app/build/outputs/apk/debug/app-debug.apk (~15.8MB, 含 libairplay_native/libcrypto/liboboe arm64)。
## 2026-10-24
## 四款车型设置重构（前三种隐藏复杂设置到高级）
- **CarModel 已存在**（`shared/.../orchestration/CarModel.kt`：OTHER/F510C/STARLIGHT_S/MODEL_25，storageKey）。本次改 `CarPlayHostActivity.applyCarModelPreset`，按车型差异化套用：
  - **F510C（23/24 星光）**：`force5GhzHotspot=true`（强制车机自带 5G 热点）+ `hotspot5Ghz=true`（5G 局域网/同 WiFi）；autoWirelessAdb=true。用户诉求两点：①强制开启车机自带 5G 热点 ②手机与车同连一个 5G WiFi 局域网（默认车 WiFi 能连 5G 但慢，强制 5G 恢复速度）。
  - **STARLIGHT_S（24 星光 S）**：原生支持 5G，`force5GhzHotspot=false`（不强制），`hotspot5Ghz=true`。
  - **MODEL_25（25 款）**：5G 信道仅 149/153 可搜到 → `hotspotChannel=149`（新常量 `CarPlayRuntimeConfig.MODEL_25_HOTSPOT_CHANNEL(S)`），`force5GhzHotspot=false`（信道锁在 API<13 已自动走强制流）。
  - **OTHER**：关闭 force5G/autoWirelessAdb，并 **自动打开 advancedMode + 跳到 Advanced 分类**（`settingsCategorySelector?.invoke(ADVANCED_CATEGORY_INDEX=5)`），让用户自行配置。
- **隐藏复杂设置到高级**：`buildHotspotModeRows(advanced=false)` 里 Wuling 车机简单视图只留「5G 热点（车机热点）」+「手动热点」；F510C 额外直接露出「5G 局域网（同一 WiFi）」=EXISTING_WIFI（简单视图，带 SSID/密码输入）；`hotspot5Ghz` 开关、band/channel/security、WIFI_P2P、强制5G/无线ADB 仍只在 Advanced。OTHER 车机简单视图保持 LOHS/MANUAL 两项原样。
- 新增 `buildCarModelRow` 下方一行随车型变化的说明 `carModelNote`；`buildHotspotChannelRow` 对 MODEL_25 只列 0/149/153 并加提示；各车型选择后 Toast 说明。
- 字符串：`values/strings.xml`、`values-zh-rCN/strings.xml` 新增 `settings_car_model_applied_{f510c,starlight_s,25,other}`、`settings_car_model_note_*`、`settings_hotspot_channel_25_note`、`settings_wifi_mode_5g_hotspot`、`settings_wifi_mode_5g_lan`。
- 校验：`:common:compileDebugKotlin`、`:shared:compileDebugKotlin` 通过；`:shared:testDebugUnitTest`（CarModelTest/ManualHotspotConfigTest）通过。

## 2026-10-24 同局域网（EXISTING_WIFI）改为「零输入 + 真开 5GHz」
- **不再让用户填 SSID/密码**：`ExistingWifiManager(context, force5Ghz)` 只读系统当前已连 WiFi。
- 设置页 EXISTING_WIFI 分支删掉 SSID/密码输入框 → 只读一行「当前 Wi-Fi：<SSID>（5 GHz · 5745 MHz）」+ 刷新按钮 + 「强制 5 GHz（同一 WiFi）」开关（复用 `hotspot5Ghz`）。
- `CarPlayRuntimeConfig`：EXISTING_WIFI 不再 require existingWifiSsid（变可选守卫）。
- **真开 5GHz（STA 侧）**：新增 `shared/.../network/WifiBandCommands.kt`（`WifiBandCommands` + 纯函数 `WifiBandParser`）。
  流程 `ExistingWifiManager.ensure5GhzLink()`：当前 freq 已 5GHz 直接返回 → 需 `RootShell.isAvailable()`（本机回环 adbd，与强制热点同一通道）→ `cmd wifi start-scan`+`list-scan-results`（回退 `iw dev wlan0 scan`）→ 找同 SSID 的 5GHz BSSID → `wpa_cli set_network <id> bssid <5g>` + `select/enable_network` + `reassociate` → 轮询 `wpa_cli status` 的 `freq=` 确认真 5GHz；15s 未到就放弃并**如实显示 2.4GHz**。
- 密码：adb 读 `/data/misc/wifi/WifiConfigStore.xml`（`FiveGhzHotspotCommands.readWifiConfigStore()`），打码 `"*"` 丢弃，退回 App 可见值。
- 校验：`:shared:testDebugUnitTest`（含新增 `WifiBandParserTest` 7 条、`ExistingWifiConfigTest` 4 条）、`:common/:carlink/:mobile:compileDebugKotlin` 全绿。
- **前提/局限**：STA 侧切 5GHz 依赖车机 adb 通道（F510C 有）；无线 CarPlay 仍依赖蓝牙 iAP2 交网，F510C 蓝牙被原厂 nFore 独占时仍卡蓝牙。

## 2026-10-30 信道修复：默认读设置、写后回读、只发真实射频值（1.9.23/1833）
- **背景**：客户 23 星光反馈「手动换 36 还是跑 149」；日志 `20261030-133924`（1.9.18，同一局域网）证明 iAP2 走到 0x4301 后 iPhone 从未连 172.20.10.11:7000（全程 0 条 airplay 记录），而成功基线在 0x4301 后约 1.25 s 就 pair-setup。
- **默认信道改为设置值**：`DEFAULT_HOTSPOT_CHANNEL` 149 → **36（UNII-1）**；`LocalOnlyHotspotManager.FIVE_GHZ_DEFAULT_CHANNEL` 149 → 36（仅当 `setBand` 被拒时的最后兜底，auto 不再等于 149）。
- **迁移**：`AirPlayPersistence.loadHotspotChannel` 新增 `hotspot_channel_user_set` 标志 —— 用户没手动选过信道时一律返回新默认 36（旧版本首次启动写进去的 149 自动让位），用户手动选过则尊重其值；`applyCarModelPreset(MODEL_25)` 也不再覆盖用户手动选的信道；`BootReceiver.prepare()` 改为按设置值锁信道（原来传 0 永不纠偏）。
- **写后回读 + 重试链**：`ForceFiveGhzHotspotManager.applyFiveGhzBand()` 改为「band+channel → 被拒则 band-only → 再写一次 channel → `ApBandHelper.readChannel()`（新增 `HotspotBand.parseReadChannel`）回读」，把 `requestedChannel/observedChannel/channelNote` 放进 `Snapshot`；设置页状态在「请求≠实际」时显示「信道：请求 36，射频实际 149」。
- **只发真实射频值**：新增 `shared/network/LocalChannelProbe.kt`（`ApChannel`/`ChannelSource`/`LocalChannelProbe`，纯解析可单测）：`hostapd_cli status freq=` → 驱动 `SIOCGIWFREQ` → `iw dev` → 配置文件，带 source 与 `trustworthy`（只有前三者可信）；`ForcedFiveGhzHotspotManager.start()` 不再读 hostapd 配置文件里的 channel，不可信时按 0（auto）通告，`WirelessHotspotInfo` 增加 `channelSource`。
- **观测**：`CarPlayController` 新增一行会话日志 `Wi-Fi: channel requested=36 actual=149 source=hostapd freq=5745MHz backend=…`；新增 0x4301 后 4 s/10 s/25 s 看门狗，无 AirPlay 连接时写 `Wi-Fi: no AirPlay connection after Ns (channel=… backend=…)`，UNII-3 时附「try 36-48」提示 —— 下次现场日志可自证「手机没连」还是「连了没通话」。
- **UI**：`force_5ghz_status_channel_mismatch` 文案（中英）；同一局域网模式下信道项加注「本模式跟随对端 AP，本项不生效」（客户「换了 36 没用」的另一半原因）。
- **校验**：`:shared:testDebugUnitTest` 309 例全绿（新增 `LocalChannelProbeTest` 10 例、`HotspotBandTest` 读回信道、`ManualHotspotConfigTest` 默认 36）；`:automotive:assembleDebug` 通过，产物 `APK 打包/Hplay-1.9.23-debug.apk`（44.5 MB，versionCode 1833 / 1.9.23，`config_advanced_audio_channel_mapping=true` 已复核）。
- **待真机确认**：客户车上设 36 后 `hostapd_cli -i ap0 status` 的 freq 应为 5180；若仍 5745，看会话日志的 `actual=` 与设置页提示即为写不进去，而非用户没改。

## 版本号规则（2027-01-01 用户明确要求）
- **每次出 APK / 发 Release 前必须先改版本号**：`gradle.properties` 的 `hplay.versionCode` 顺序 +1、`hplay.versionName` 同步改；不允许沿用旧版本号重新打包发布（2027-01-01 用 `1990 / 1.9.181` 重复发 Release 被用户纠正）。
- tag 与 Release 标题用 `versionName`；资产名 `Hplay-<版本Name>[-debug].apk`；Release 说明里写清 `versionCode`/`versionName`、SHA-256 与适配车型。
- 版本号改动的记录方式沿用本文件既有格式：`## Release <版本Name> (<versionCode>) — <一句话>`，附产物路径与校验和。
- 当前基线：`versionCode 1990` / `versionName 1.9.181`（2027-01-01 发布 1.9.181，仅适配 23/24 款 F510C 非智驾版）。

## 仓库分工与同步口径（2027-01-01）
- **`Hplay`（`H-BL/Hplay`，public）只做发行**：用户说「发包」＝ 正式源码同步 + APK Release 都发到 Hplay（release + main 快照 + tag），不往 hplayd 发。`H-BL/hplayd`（private）只放源码与完整历史，不再发 release（2027-01-01 曾误发到 hplayd，已删除该 release、仅保留 tag `1.9.181` → `accdf68d`）。
- 本地 remote：`hplayd`（私有源码）、`hplay`（= `https://github.com/H-BL/Hplay.git`，对外）。Hplay 的 main 是一次性快照历史（`168a737` → `45e09f25`），与 hplayd 历史无共同祖先，同步用「worktree 检出 hplay/main + `git archive` 覆盖 + 提交」的方式，不 merge。
- **同步排除**：`project-memory/`（内部记事）、`promo/`（22MB 图片物料）；保留 Hplay 侧独有的 `README.en.md`、`asset/logo.png`。
- 同步后把 tag 移到同步提交：`git push -f hplay refs/tags/<版本>`，保证 tag 指向含该版本代码的提交。

## Hplay CI 首次跑绿（2027-01-02）
- **背景**：用户一直收到 GitHub「Android Build run failed」邮件。根因三层叠加，2026-11-12 建仓以来每次 push 都红。
- **第一层：secrets 全缺**。`Hplay` 仓库一个 secrets 都没有，`Prepare signing key` 直接 exit 1。已补齐 6 个（来源：本机 `keystore/hplay-release.jks`、`keystore.properties`、`shared/src/main/assets/offline-mfi/{certificate.p7b,identity.pk8}`）：`RELEASE_KEYSTORE_BASE64`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`、`MFI_CERTIFICATE_P7B_BASE64`、`MFI_IDENTITY_PK8_BASE64`。私密值不进仓库，只在 Actions secrets。
- **第二层：`ClusterFrameSenderTest.senderCanBeReopenedOnSamePort…` 在 Linux runner 抛 BindException**。Linux/Android 上监听 socket 的 `accept()` 还阻塞时 `close()` 不立刻释放地址，紧接着重绑同端口就是 EADDRINUSE（macOS 立刻释放，本地一直绿）。修法：监听器 `soTimeout=200ms`、`close()` 关闭后 `join(acceptThread, 400ms)`、`start()` bind 遇 BindException 每 50ms 重试最多 2s。**副产品是真 bug 修复**：车机上 ClusterLink 固定 10014/10020，进程重启不再可能因端口占用起不来。
- **第三层：lint**。`shared` 7 个 error（`abandonAudioFocusRequest` 需 API 26 而 minSdk 24；`configuredNetworks` / `BluetoothAdapter.address` 的 MissingPermission；`CONTROL_VPN`/`BLUETOOTH_PRIVILEGED`/`NETWORK_SETTINGS` ProtectedPermissions），已逐个改成版本判断 / `@SuppressLint` 加说明 / `tools:ignore`。`common` 16 errors（全是 `CarPlayHostActivity` 的 `Insets`/`getDisplay` NewApi）、`mobile`/`automotive` 少量，按 `shared` 既有做法建 `lint-baseline.xml` 并在各自 `build.gradle.kts` 挂 `lint { baseline = file("lint-baseline.xml") }`——只压存量，新改动仍会红。
- **结果**：run 53211560793（`00d12dfa`）`success`，7m34s；artifacts `debug-apks-<sha>`（31MB，含 mobile+automotive 签名 debug APK）。
- **以后的行为**：任何 push 到 `Hplay` 都会跑 `testDebugUnitTest + :shared/:common/:mobile/:automotive lintDebug + mobile/automotive assembleDebug + apksigner 验签 + 上传 artifacts`；**push tag 会额外触发 `release` job**（`assembleRelease` 两个 APK 并用 `gh release upload --clobber` 传到同名 tag 的 release）。

## F510C 空调 F510C-HVAC-E1 实车标定（2027-01-02，整车 READY）
- **前提已满足**：打火 READY 后（`/state` `hv_ready`+`gearValid`+`vehicleFresh`）CarProperty 写入立即落地——温度 31→32 回读 32（26.0℃）、A/C false→true、后除霜 true→false 全部生效。**7.3 的"电源态拒绝"怀疑被证实：未 READY 只到 HAL 不落地，READY 后即落地**。
- **风口 `0x25405017` 编码定案**（写入实测 + 原厂 `SGMWHvac` `ModeAnimSwitchView.updateWindMode` 交叉验证）：`1=吹面 / 2=吹脚 / 3=面+脚 / 4=脚+除霜 / 5=前除雾`；写 `6/16/20` 不报错但被静默吞成 `4`。→ `UltraVehicleState.DIRECTION_VENTS` 现有映射正确，**但绝不能把 Apple mask 16/20/4/6 或 AOSP 值原样写进厂商属性**；读回 5 要当"前除雾开启"而非送风模式。
- **内循环 `0x25405013`**：`1=内 / 2=外`，写回读一致 ✅。
- **风量 `0x15400500`（area 117）写 `4` 回读仍 `3`** → HAL 吞掉，档位只能走 `IHvac.setWindLevel()`（需 App 身份进程绑 `com.sgmw.lingos.hvac.HvacService`）。
- **AUTO 两条都不可用**：`0x21405235 AC_AUTO_CONTROL_REQUEST` 的 **areaId 是 0**（不是 1），写 0 回读仍 1（请求语义，0=不请求）；AOSP `0x1520050A HVAC_AUTO_ON` 本车 VHAL 未注册（IllegalArgumentException / NPE）。AUTO 开关只能走 IHvac 场景。
- **areaId 陷阱**：`0x21405235`=0、`0x25405017`=1、`0x15400500`=117(0x75)、后除霜 `0x23205025`=2；按错 area 读写只会静默返回旧值，看着像"写不进去"。
- 探针与文档：`Desktop/五菱仪表/tools/hvac-probe/hvac.jar`（`app_process … Hvac r/w <id> <area> [type] [value]`）；结论已写进 `Desktop/五菱仪表/CarPlay投屏_车辆页与空调页_设计与修改方案.md` §九。
- **仍未完成**：风量档位（IHvac）、AUTO 关闭（IHvac 场景）、iPhone 原生空调页三条 vent 端到端点一遍（看 `cpVehicle` 日志）、总电源写入单独测。
