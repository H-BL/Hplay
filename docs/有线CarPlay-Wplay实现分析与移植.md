# 有线 CarPlay：Wplay 分析 → 最终回退到实测可用实现（1.3.3 / 1.4.4 / 1.8.1）

日期：2026-11-02（更新：加入 1.3.3 基准，结论反转）

## 结论（最终）

用户提供了三个**实测有线 CarPlay 可用**的包：**1.3.3 (1303)、1.4.4 (1404)、1.8.1 (1801)**。

经与 git 对应提交（`362e5e40` / `7ea7a56e` / `099878f4`）逐字节比对：

| 文件 | 三版是否相同 |
| --- | --- |
| `IphoneUsbHost.kt` | **完全相同**（shasum `044b7594…`） |
| `IphoneCarPlayConfiguration.kt` | 仅日志 TAG 不同（1.3.3 叫 `xcertplay-usb`） |
| `CarPlayController.kt` 有线核心段（`openDataPaths`…`pairNewRecord` 之前） | **完全相同**（shasum `a02462fa…`） |

也就是说：**三个可用版本共用同一条有线实现，且这条实现与 1.9.x 的两段式完全不同。**
本项目最终**以这条实现为准**，Wplay 的分析只作为旁证保留（见后文第二节）。

### 可用实现（= 本次落地的形态）

```
iPhone 授权
 └─ onIphonePermission: IphoneCarPlayConfiguration.find(device) != null ?
      ├─ 是 → openDataPaths(device)                       ← 配置已就绪，直接开
      └─ 否 → beginReenumeration(device)                  ← 发 vendor 0x52
                └─ onStatus(WaitingForReenumeration)
                └─ iPhone 重新枚举 → onIphoneAttached → requestPermission
                     └─ 再次 onIphonePermission（重试上限 2 次）
                          └─ find() != null → openDataPaths

openDataPaths:
  1. openIap2UsbSessionAsync → find() 一次 setConfiguration
                              （返回 false 只 WARN "reported failure; claiming anyway"）
                              → claim usbmux
  2. openNcm(device)          → **另开一条 connection** 打开 NCM
                              （NcmUsbBridge.open: claim comm+data, setInterface(alt)）
  3. runStack(session, ncm):
        mux(USBMUX) → lockdown pair → com.apple.carkit.service → CSM
        → attachVpn(ncm, ncmHostMac)          ← NCM/VPN 在 iAP2 之前 attach
        → Iap2WiredControlClient.run(...)     ← ident → MFI → 订阅 → 0x4301 → 长驻
```

关键点：
- **一次 setConfiguration**，没有 config 3 → config 6 的两段式；
- **0x52 只在 `find()` 没找到完整配置时才发**（不是每次都发）；
- **NCM 与 usbmux 是两条独立 connection**；
- **NCM/VPN 在 iAP2 之前 attach**；
- 无控制面重建、无 `skipIdentificationAndMfi`。

### 与 1.9.167 的差异（本次回退掉的）

1.9.167 引入了「两段式」：先切 config 3 只 claim usbmux → iAP2 握手到 0x4301 → 关连接 →
**再发一次 0x52** → 等重枚举 → config 6 → **重建 CSM 并 skipIdentificationAndMfi**。
这条路径与三个可用版本都不同，本次已整体回退。

### 关于「硬件限制」的结论已作废

此前根据「Wplay 在该车机也出不了画面」判定为 MTK xHCI 硬件缺陷。现在 1.3.3/1.4.4/1.8.1
在同一车机都能正常有线 CarPlay，**该判定不成立**；问题出在 1.9.x 引入的两段式流程本身。

---

# 以下为历史分析记录（Wplay 1.3.2 逆向，保留备查）

日期：2026-11-02
范围：**只涉及 CarPlay 有线（USB）路径**。无线 CarPlay、CarLife、CarLink、AirPlay 镜像、分声道音频均未改动。

- 参考实现：`参考 App/Wplay-1.3.2.apk`（包名 `com.shilapi.xcertplay`，混淆 `defpackage.*`，jadx 反编译）
- 被替换实现：Hplay 1.9.167 的「两段式」有线流程

---

## 一、Wplay 1.3.2 有线 CarPlay 的实现逻辑

关键类（`defpackage`，jadx 命名）：

| 类 | 作用 |
| --- | --- |
| `gs` | CarPlayController 等价物。`gs.M()` = 有线入口，`gs.N()` = 打开 NCM，`gs.U()` = 控制面接线 |
| `t91` | iPhone USB 助手：权限、`setConfiguration`、claim usbmux |
| `ut1` | NCM 桥（NTB16 封装/解包、status 通知） |
| `zm1` | USB 描述符选择：`q()` 选 CarPlay 配置，`R()` 找 usbmux 接口 |
| `i31` | USBMUX host（对端 `[0x04/0x85]` 一对 bulk 端点） |
| `gh1` | Lockdown（配对 + 服务通道） |
| `p31` | iAP2 有线控制循环 |
| `qb`/`kc`/`or` | 状态机回调与后台任务 |

### 1. 启动与发现

```
gs.b0()  → transport == WIRED 时注册两个 receiver：
           - <pkg>.IPHONE_USB_PERMISSION
           - android.hardware.usb.action.USB_DEVICE_ATTACHED
```

**Wplay 不注册 DETACH receiver**：拔线只表现为控制面失败，交给上层重连。

### 2. 授权后的选择：直接 setConfiguration，不做阶段一

`gs.I(PermissionResult)`：

```
mfI 请求 / 重复授权都被 compareAndSet 吃掉（只处理第一次）
→ A() 得到 t91
→ M(usbDevice, usbConfiguration)
```

`gs.M()`：

```java
this.N = bs.n;                  // 状态 = DATA
K(yv.a); K(sv.a);              // 上报 "selecting configuration"/"opening data paths"
t91.A().x.execute(h91(t91, usbDevice, usbConfiguration, kc, 0));  // 后台线程
```

`h91 → t91.a(device, configuration)`（`t91.java:24`）：

```java
UsbDeviceConnection conn = usbManager.openDevice(device);      // ① 打开
UsbConfiguration cfg = zm1.q(device);                          // ② 直接找「含 NCM + usbmux」的配置
if (!conn.setConfiguration(cfg))
    Log.w("setConfiguration " + cfg.getId() + " reported failure; claiming anyway");  // ③ false 只告警
UsbInterface mux = zm1.R(cfg);                                 // usbmux = ff/fe/02
UsbEndpoint[] ep = zm1.Q(mux);                                 // 优先 0x04/0x85
conn.claimInterface(mux, true);                                // ④ 仅 claim usbmux
return new k31(conn, ep.out, ep.in, this.d);                   // → USBMUX 管道
```

**关键点 1**：Wplay 从来没有「先切 config 3（usbmux-only）把 iAP2 跑通」的阶段，它一上来就在**当前枚举出的配置里直接挑那个同时带 usbmux 和 NCM 的配置**（iPhone 上是 config 6）；`setConfiguration` 返回 false 也不判死。

`zm1.q(device)` 的选择条件：

1. 配置里存在 `ff/fe/02`（usbmux）**且** 存在 `02/0d`（CDC-NCM 控制，对应 `zm1.u()`）；
2. 且存在 `ff/fd/01`（Apple Ethernet）；
3. 都不满足时退化成「有 usbmux + NCM」即可。

**关键点 2**：Wplay 连 AppleEthernet 都要，我们的 `IphoneCarPlayConfiguration.find()` 反而**优先排除**带 AppleEthernet 的配置，这是与 Wplay 的实质差异（见第四节 H1）。

### 3. NCM 数据面：`gs.N()`

```java
UsbConfiguration cfg = zm1.q(device);                         // 与 t91 相同的选择
UsbInterface control = cfg 中 class==2 && subclass==13 的接口;  // 02/0d
UsbInterface data    = cfg 中 class==10 且带 bulk 端点、
                       alternateSetting 最接近 1 的接口;        // 0a/00
// status(NTB 中断)端点：control 接口里 dir==IN && type==INTERRUPT(3)

conn2 = usbManager.openDevice(device);                        // 第二条独立 connection
zm1.I(conn2, control.id)                                      // 读 NCM 描述符里的 host MAC
conn2.claimInterface(control, true);
conn2.claimInterface(data, true);
conn2.setInterface(data);                                     // 选 alt=1 数据 alt setting
return new ut1(conn2, data.bulkOut, data.bulkIn, statusEp, claimed, hostMac, cb);
```

`ut1` 构造时若存在 status 端点，立即起 `ncm-status-in` 守护线程（等 SPEED_CHANGE / CONNECTION_CHANGE 通知）。

**关键点 3**：usbmux 与 NCM 是**两条独立 `UsbDeviceConnection`**。单连接共享会让 bulk 传输互相干扰、iPhone 数秒内主动 CLOSE。

### 4. 控制面：`gs.U(usbmux, ncm)` —— 顺序是重点

```java
i31 mux = new i31(k31, diag);  mux.a();          // 1. USBMUX 版本握手 → 控制口
hh1 pair = 保存的 pair record ?: gs.O(gh1);      // 2. Lockdown 配对（缺失/失效才重新配对）
gh1.e(pair, label, "com.apple.carkit.service");  // 3. 开 carkit 服务（InvalidPairRecord/InvalidHostID → 重配对一次）
f31 csm = new f31(u11(k21(es)), "wired");        // 4. iAP2 CSM 通道
ncmHostMac = ncm.hostMac ?: 本机 MAC;
gs.b(ncm, ncmHostMac);                            // 5. ★ attach NCM/VPN —— 在 iAP2 之前
p31.run(identification, ba(linkLocal,7000,publicKey,ncmHostMac), ...);  // 6. iAP2 控制循环
```

注意第 5 步：**NCM/VPN 在 `Identification`/`MFI` 之前就已经 attach**。此时 NCM 的 bulk 端点会被 iPhone NAK（`NcmUsbBridge` 里也记录了这一点），直到后面发出 0x4301 才通。

`p31`（iAP2）顺序：

```
Identification → MFI → PowerSourceUpdate(charging=true) → 5 条订阅 →
HID StartMediaPlaybackRemote → 长循环：
    收到 0x4300 CarPlayAvailability → 回 0x4301 CarPlayStartSession(wired: linkLocal/7000/publicKey/ncmHostMac)
    收到 0xfffa/0xfffc → 位置上报开关
```

**关键点 4**：0x4301 由**同一个完成 MFI 的 CSM** 发出，没有「重建控制面 / 跳过 Identification+MFI」这一步。iPhone 那边 CarPlay 会话随 0x4301 起，NCM 上的 IPv6 随之通。

### 5. Wplay 的完整时序图

```
iPhone 插上
  └─ ATTACHED 广播 → (未授权) requestPermission → GRANTED
       └─ t91.a(): openDevice#1 → setConfiguration(含NCM+usbmux 的配置) → claim usbmux
            └─ k31 (USBMUX) ─┐
                             ├─ N(): openDevice#2 → claim NCM control+data → setInterface(alt=1)
                             │        └─ ut1 (NCM 桥)
                             └─ U(): mux 握手 → pair → carkit → CSM
                                     ├─ attach NCM/VPN (VPN service 建 tun0 = fe80::2)
                                     └─ p31: ident → MFI → power/subs → 0x4301
                                             └─ iPhone 开始经 NCM 的 IPv6 连 fe80::2:7000 (AirPlay)
```

### 6. Wplay 的失败处理

- `setConfiguration` 返回 false：只打 WARN，继续 claim。
- `mux` 握手 / 配对失败：`z(error)` → 状态 FAILED，连接全部关闭。
- `kc` 回调里，若 `setConfiguration` 失败时**已有历史可用配置**（`gs.K`），会用它重试一次（`gs.M(device, lastGoodConfig)`）；仅当配置 id 与历史一致才判失败。
- 无重试计数、无重枚举等待、无 0x52。

---

## 二、Hplay 改动前的有线实现（"两段式"，本次移除）

`CarPlayController.openDataPaths()` 起：

```
授权 GRANTED
 └─ openIap2UsbSessionAsync()          ① 选「usbmux-only、无 NCM、无 AppleEth」的轻配置(config 3)
      └─ setConfiguration(3) → claim usbmux
 └─ runPhase1Control()                ② 阶段一：mux → pair → carkit → CSM
      └─ Iap2WiredControlClient: ident → MFI → power/subs → HID
           └─ 收到 0x4300 → 发 0x4301 → onCarPlayStartSent
                └─ startDataPlanePhase()   ③ 阶段二
                     ├─ 关阶段一 csm + mux
                     ├─ 再发一次 vendor 0x52（重枚举请求）
                     ├─ requestCarPlayReenumerationAsync 后轮询等新 device 暴露 config
                     ├─ 超时 8s，每 400ms 一次，找到就 openIap2DataPlaneSessionSync()
                     │    ├─ 临时 connection setConfiguration(config)
                     │    ├─ connection A → claim usbmux
                     │    └─ connection B → claim NCM + setInterface(alt=1)
                     ├─ attachVpn()
                     └─ runPhase2Control()  ④ 重建 CSM，skipIdentificationAndMfi=true，
                                              再跑一遍 power/subs/0x4301
```

额外还有一套在 controller 里的 **0x52 重枚举状态机**（`Phase.REENUMERATION` + `reenumerationSourceName/Detached/Target` + `beginReenumeration/onIphoneDetached/onIphoneAttached`），用于等「真正 detach 后的新 deviceName」。

### 这套实现与 Wplay 的实质差异

| # | 差异 | 后果 |
| --- | --- | --- |
| D1 | Hplay 先切 **config 3**，再切完整配置 | 多一次 SET_CONFIGURATION，且 iPhone 在 config 3 上**没有 NCM 数据面**；数据面必须等第二次切换 |
| D2 | Hplay 在阶段二**又发一次 0x52** | 0x52 让 iPhone 重新枚举，期间所有端点/接口都会被内核重新 probe；实测 config 6 后出现 `xhci-mtk WARN Event TRB ... ep 10 with no TDs queued`（NCM bulk IN 端点反复异常） |
| D3 | Hplay 等重枚举的**新 device** 才继续 | 车机上 0x52 后 device 会以新名字出现、必需要重新授权，链条长且脆弱 |
| D4 | Hplay **重建 CSM** 并 `skipIdentificationAndMfi` | 同一个 iPhone 会话里第二次走 carkit + CSM，iPhone 侧可能视为重复会话；也丢掉阶段一的 iAP2 状态（订阅、HID） |
| D5 | Hplay 的 `find()` **优先排除** AppleEthernet 配置 | 与 Wplay 逆向（AppleEth 也在就选）相反，可能选到 iPhone 非首选的配置组合 |
| D6 | NCM/VPN 在 iAP2 **之后**才 attach | Wplay 是 CSM 一建立就 attach（NCM 先就位，0x4301 后自然通） |

> 说明：项目长期结论认为「config 6 后 NCM bulk IN 报 lost-TRB 是 MTK xHCI 驱动/端点资源缺陷」。Wplay 实测在同一车机上也「画面闪一下即消失」。本次改动按用户要求**改用 Wplay 的接线方式**（D1/D2/D3/D4/D6 全部对齐 Wplay），但不声称能绕过该硬件/固件层面的现象；真机结论需重新验证（见第五节）。

---

## 三、本次改动（文件级）

### 1. `shared/.../transport/IphoneUsbHost.kt`

- **删除** `openIap2UsbSessionAsync()` / `openIap2UsbSession()` / `openIap2OnConnection()`：即「先切 config 3 只 claim usbmux」的阶段一。
- **删除** `requestCarPlayReenumerationAsync()`（vendor 0x52），连同 `TransitionResult` / `Iap2SessionResult` / `runTransition()` / `0x52` 常量。
- **改写** `openIap2DataPlaneSessionSync()` 的语义与注释：现在它就是 Wplay 式的一步到位 —
  1. `IphoneCarPlayConfiguration.find()` 选「usbmux + NCM」配置；
  2. 临时 connection `setConfiguration`（false 只告警，与 Wplay `t91` 一致）；
  3. connection A → claim usbmux；
  4. connection B → `NcmUsbBridge.open()` claim NCM control+data + `setInterface(alt=1)` + 读 host MAC。
- `detachKernelCdcNcmViaRoot()`（root 通道 unbind 内核 cdc_ncm）保留：这辆车机内核会在 NCM 配置一出现就半绑 NCM 接口，属于平台性处理，不是流程差异。

### 2. `shared/.../transport/IphoneCarPlayConfiguration.kt`

- **删除** `findUsbMuxOnly()`（只为阶段一服务）。
- `find()` 保持不变（本轮不引入 D5 的变更，避免与「只替换接线方式」这一目标混在一起；见第六节遗留项）。

### 3. `shared/.../transport/Iap2WiredControlClient.kt`

- 删除 `skipIdentificationAndMfi` 与 `onCarPlayStartSent`（阶段二重建控制面专用）。
- 新增 `onSessionOpened` 回调：CSM 一建立就触发，controller 在这里 attach NCM/VPN —— 与 Wplay `gs.U` 中 `gs.b(ncm, hostMac)` 的位置一致。
- 移除「0x4301 后切阶段二」的注释与语义；`Iap2WiredControlStage` 删除无用的 phase2 语义，保持 `IDENTIFIED/AUTHENTICATED/SUBSCRIBED/CARPLAY_START_SENT`。

### 4. `shared/.../orchestration/CarPlayController.kt`

- `Phase` 枚举去掉 `REENUMERATION`。
- **删除** `beginReenumeration()`、`reenumerationSourceName/Detached/Target/Attempts` 及其注释、`MAXIMUM_REENUMERATION_ATTEMPTS`、`PHASE2_CONFIG6_WAIT_MILLIS`、`DATA_PLANE_POLL_INTERVAL_MILLIS`。
- `onIphonePermission()`：GRANTED 后**直接** `openDataPaths()`，不再按重枚举目标过滤。
- `onIphoneDetached()/onIphoneAttached()`：改为 Wplay 语义（拔线只记日志；仅在仍处于 IPHONE 阶段时响应 attach）。
- `openDataPaths()`：同步在工作 executor 上调用 `openIap2DataPlaneSessionSync()` → 直接进入控制面。
- `runPhase1Control()` + `startDataPlanePhase()` + `runPhase2Control()` **合并**为单个 `runWiredControl()`：

```
openIap2DataPlaneSessionSync(device)        // usbmux + NCM 两条 connection
  └─ Iap2UsbMuxHost.open(usbMux)
  └─ LockdownPairingClient / LockdownCarKitClient / Iap2Session.open
  └─ Iap2WiredControlClient.run(
        onSessionOpened = { attachVpn(ncm, ncmHostMac) },   // ★ NCM/VPN 在 iAP2 之前
        ... )
```

- 删掉对 `Iap2UsbSession` 的 import 与所有 "phase1/phase2" 日志措辞。

---

## 四、未改动的部分（确认清单）

| 项 | 状态 |
| --- | --- |
| 无线 CarPlay（热点/Bonjour/RFCOMM/Tunnel） | 未触碰；`startWireless*`、`Iap2WirelessControlClient`、`CarPlayBonjour` 全部原样 |
| CarLife（`carlife/` 模块、`CarLifeController`、`CarLifeAoaTransport`） | 未触碰 |
| CarLink（`carlink/` 模块） | 未触碰 |
| AirPlay 镜像（`airplaymirror/`） | 未触碰 |
| 分声道音频（`AndroidMediaSink` / `cp_*`） | 未触碰 |
| `CarPlayVpnService.attach()` / NCM tun0 | 未触碰（调用时机提前，接口不变） |
| 设置页「连接方式：自动/有线/无线」UI | 未触碰（`TransportPreference` 三态保留） |
| `TransportPreferenceTest` | 未触碰、通过 |

---

## 五、验证

### 已完成的静态验证

```bash
./gradlew :shared:compileDebugKotlin          # PASS
./gradlew :shared:testDebugUnitTest          # PASS（含 Iap2WiredControlClientTest / CarPlayMediaEngineTest 等）
./gradlew :automotive:assembleDebug          # PASS
```

### 真机验证步骤（127.0.0.1:5557）

```bash
adb connect 127.0.0.1:5557
adb install -r "APK 打包/Hplay-<新版本>-automotive-debug.apk"

# 1. 确认没插 iPhone（避免 xHCI 端点资源被其它 USB 设备占掉）
adb shell "lsusb 2>/dev/null || cat /sys/kernel/debug/usb/devices | grep -E 'Vendor|Product'"

# 2. 选「有线（USB）」后插线，观察日志
adb logcat -c
# ... 插线 ...
adb logcat -s hplay-usb:* Hplay:* | grep -E "wired|ncm|usbmux|0x4301|setConfiguration|claim|setInterface"

# 3. 期望的新日志序列（Wplay 顺序）
#   wired discover → permission granted
#   wired open: selecting the iPhone CarPlay configuration (Wplay single-pass)
#   carplay config chosen=<id> ...（含 02/0d 与 ff/fe/02）
#   setConfiguration <id> ok（若 false 只 WARN，继续 claim）
#   usbmux iface=.. (separate connection)
#   ncm descriptor hostMac=.. / claim iface=../.. / setInterface .. alt=1
#   wired open: usbmux + NCM connections ready
#   wired USBMUX host opened → pairing → carkit → CSM
#   wired NCM opened hostMac=..; attaching VPN before iAP2      ← Wplay 顺序
#   wired iap2 identification accepted → authentication accepted
#   wired iap2 tx=0x4301 carplay-start-session
#   （看不到）"phase1"/"phase2"/"0x52"/"re-enumeration"          ← 旧流程已移除

# 4. 数据面健康度
adb shell "ip -6 addr show tun0; cat /proc/net/dev | grep tun0"
adb shell "dmesg | grep -c 'no TDs queued'"     # 对比改前的 1.2 万次量级
```

- 判定成功：iPhone 出现 CarPlay 画面且 `tun0` RX 持续增长。
- 若仍「闪一下就消失」且 `no TDs queued` 继续暴涨，则确认为硬件/固件限制（与 Wplay 不接线方式无关），结论回到原「停止有线投入」的判断。

---

## 六、遗留项（本次刻意不做）

1. **D5（配置选择偏好）**：`IphoneCarPlayConfiguration.find()` 仍优先「无 AppleEth」的配置。要与 Wplay 完全一致应改为「AppleEth 存在也选」。单独改更易验证，建议作为下一轮独立改动。
2. `CarPlayStatus.WaitingForReenumeration` 与字符串 `stage_waiting_for_reenumeration` 仍保留（UI 层引用），当前无代码再上报该状态；可在确认无线/有线都不再需要后随 UI 一起清理。
3. `Iap2UsbSession` 仍被 `Iap2DataPlaneSession.usbMux` 使用（正常），但已不再单独对外暴露。
