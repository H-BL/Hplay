# 原厂 nFore 蓝牙栈 · 逆向分析与接入方案

- 日期：2026-10-21
- 目标：宝骏悦也Plus（F510C / MTK8666 / Android 9 / userdebug），frp 101.43.92.212:6000
- 对象：`com.nforetek.bt` v3.6.354（`/system/app/nFore_Hades/nFore_Hades.apk`）
- 产物：`re/nfore/nFore_Hades.apk`、jadx 反编译 `re/nfore/out/sources`（334 个 java）、`apktool_out/AndroidManifest.xml`

---

## 0. 结论速览（TL;DR）
1. nFore 不是黑盒驱动，而是一个**完整、Binder 化、对外开放**的蓝牙协议栈 App：11 个 AIDL 服务，`INfCommandManager` 是总入口。
2. 它**内置了"识别 iPhone(iAP) → 用 iAP 专用 RFCOMM UUID 建链"的逻辑**，用的 UUID `00000000-deca-fade-deca-deafdecacafe` **与 Hplay 里的 `IAP2_IPHONE_UUID` 完全一致**——就是同一条 iAP2 通道。
3. AIDL 暴露 `reqSppConnect(address)` / `reqSppSendData(address,byte[])` / `registerSppCallback(cb)`，且**服务端没有任何调用方鉴权**（无 getCallingUid / enforceCallingPermission），任何 App 都能绑定使用。
4. Hplay 现有 iAP2 协议栈吃的是**字节流抽象**（`BlockingDuplexByteStream`），`BluetoothRfcommDuplexStream` 只是其中一个实现。**只要新写一个"走 nFore SPP 的 DuplexStream"，iAP2 协议栈一行不用改。**
5. **推荐方案：Hplay 内置 nFore AIDL 客户端，用 nFore 的 SPP/iAP 通道替换 AOSP 蓝牙 bootstrap。** 不碰射频归属、不打断原厂蓝牙电话/音乐。

> 关于"设置里能看到 iPhone 已连接"：那是**厂商蓝牙电话 App（`com.sgmw.lingos.btcall` = SGMWBTPhone.apk）读的 nFore 栈**。系统框架的 AOSP 栈此刻 `dumpsys bluetooth_manager` 明确显示 `Bonded devices: 空 / mCurrentDevice: null / STATE_DISCONNECTED`，唯一的 `fc:9c:a7…` 记录是我 18:50 那次失败配对。也就是说——**iPhone 真实地活在 nFore 上，AOSP 上根本没有**。这不但不推翻方案，反而正是"直接用 nFore"的最强依据。

---

## 1. 提取与反编译
| 项 | 结果 |
|---|---|
| APK | `/system/app/nFore_Hades/nFore_Hades.apk`（602,939 B） |
| dex | 单个 `classes.dex`（2,137,440 B），**无 native .so，纯 Java + Binder** |
| Manifest | `sharedUserId=com.nforetek.bt`、`debuggable=true`、`persistent=true`、`targetSdk=28`、`minSdk=15` |
| 工具 | jadx 1.5.1（反编译 334 java）、apktool 3.0.3（manifest） |
| 本地目录 | `re/nfore/{nFore_Hades.apk, out/sources, out_fb, apktool_out}` |

### 服务清单（全部 AIDL/Binder）
`NfServiceManager`（总入口）、`NfServiceBluetooth`、`NfServiceHfp`、`NfServiceA2dp`、`NfServiceAvrcp`、`NfServicePbap`、`NfServiceHid`、**`NfServiceSpp`**、`NfServiceMap`、`NfServiceOpp`、`NfServiceGattServer`。
绑定方式：`action = com.nforetek.bt.manager.NfServiceManager`，`pkg = com.nforetek.bt`；`NfServiceManagerBinder extends INfCommandManager.Stub`（`onBind` 返回它）。

---

## 2. 核心证据（决定性代码）

### 2.1 nFore 的 SPP 服务：自动识别 iPhone 并走 iAP UUID
`com/nforetek/bt/profile/spp/SppService.java`：
```java
private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
private static final UUID IAP_UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe"); // ← iAP
...
if ((NfPrimitive.getProfiles(address) & 8192) > 1) {          // 8192 = NfDef.PROFILE_IAP
    Log.e(TAG, "Piggy Check is iPhone device (iAP1) . connect specific UUID ");
    mSocket = device.createRfcommSocketToServiceRecord(IAP_UUID);
    setNeedCallbackSppIapAuthenticationRequest(true);
} else {
    mSocket = device.createRfcommSocketToServiceRecord(SPP_UUID);
}
```
> `NfDef.PROFILE_IAP = 8192`（已核对 `bt/res/NfDef.java:369`）。也就是说，只要目标设备被识别为 iPhone，nFore 的 `reqSppConnect()` 就**自动用 iAP2 UUID 建 RFCOMM**——正是 Hplay 要的。

### 2.2 对外 AIDL（第三方可直接调用）
`INfCommandSpp` / `INfCommandManager`：
```
boolean isSppServiceReady();
boolean registerSppCallback(INfCallbackSpp cb);
boolean reqSppConnect(String address);      // 建立 RFCOMM（内部自动选 SPP/IAP UUID）
boolean reqSppDisconnect(String address);
boolean isSppConnected(String address);
void    reqSppSendData(String address, byte[] sppData);
void    reqSppConnectedDeviceAddressList();
```
`INfCallbackSpp`（回调，含数据与 iAP 认证事件）：
```
void onSppStateChanged(String address, String deviceName, int prevState, int newState);
void onSppErrorResponse(String address, int errorCode);
void onSppDataReceived(String address, byte[] receivedData);   // ← 收数据
void onSppSendData(String address, int length);
void onSppAppleIapAuthenticationRequest(String address);       // ← iAP 认证事件
void retSppConnectedDeviceAddressList(int n, String[] addr, String[] name);
```
`INfCommandBluetooth` / `INfCallbackBluetooth`（配对与设备）：
```
boolean reqBtPair(String address);
boolean reqBtPairedDevices();               // 触发 retPairedDevices(...) 回调
String  getBtLocalAddress();
void    retPairedDevices(int elements, String[] address, String[] name, int[] supportProfile, byte[] category);
void    onDeviceBondStateChanged(String address, String name, int prevState, int newState);
```

### 2.3 服务端无调用方鉴权
对 `manager/`、`service/` 全量搜索 `getCallingUid / enforceCallingPermission / checkCallingPermission / Binder.getCalling*` → **无任何命中**。结合 manifest 未定义自定义 signature 权限、`exported` 默认（有 intent-filter 即对外）——**第三方 App 可直接绑定并调用**。

---

## 3. Hplay 侧改造点（很轻）
`shared/src/main/java/com/hpplay/orchestration/CarPlayController.kt` 的无线路径：
```
selectWirelessBluetoothDevices()              // 现在：adapter.bondedDevices 过滤 PHONE_SMART ← 在 AOSP 上为空，卡这
  → for each device:
      device.createRfcommSocketToServiceRecord(IAP2_IPHONE_UUID).connect()
      → BluetoothRfcommDuplexStream(socket)   // BlockingDuplexByteStream 实现
      → Iap2Session.openWireless(stream)      // iAP2 协议栈，吃字节流
```
关键：`Iap2Session.openWireless(stream)` 只依赖 `BlockingDuplexByteStream` 抽象。**改造=把"选设备 + 建 socket + 包流"这三步换成走 nFore，`Iap2Session` 及之后全部不动。**

新增两个东西：
1. `NfSppClient.kt`：绑定 `com.nforetek.bt/.manager.NfServiceManager`（action 同上），持有 `INfCommandManager`，封装 `reqBtPairedDevices()` / `reqSppConnect(mac)` / `reqSppSendData` / `registerSppCallback`；内置回调用 `LinkedBlockingQueue` 收 `onSppDataReceived`。
2. `NfSppDuplexStream.kt implements BlockingDuplexByteStream`：`send()`→`reqSppSendData(mac,data)`；`recv()`←从队列取 `onSppDataReceived` 数据；`close()`→`reqSppDisconnect(mac)`。
3. `CarPlayController` 里加分支：检测到 nFore 可用（绑定成功 + `isSppServiceReady()`）时，走 `NfSppClient.reqSppConnect(iphoneMac)` → `Iap2Session.openWireless(NfSppDuplexStream)`；否则回落现有 AOSP 路径。

iPhone MAC 来源：`reqBtPairedDevices()` 的 `retPairedDevices` 回调里挑 `supportProfile` 含 iAP/PROFILE_IAP 的 Apple 设备（OUI FC:9C:A7…），或用已知 `FC:9C:A7:21:C1:52`，或读厂商 prefs。

> 之后仍需要 `startWirelessHotspot()`（无线 CarPlay 的媒体走 WiFi，蓝牙只是 bootstrap/控制）。这部分是现有代码，本方案不动；注意 AP 抢 wlan0 会掉 frp 的老问题照旧。

---

## 4. 风险与未知（必须在真机验证）
1. **iAP 认证谁做**：`onSppAppleIapAuthenticationRequest` 说明 nFore 会抛 iAP 认证事件。需确认：走 SPP/iAP 通道后，iAP2 认证是由 **Hplay 的 `Iap2Session` 在字节流上完成**（理想），还是 nFore 期待 App 调某个应答接口。**这是最大未知，先做 spike 验证。**
2. **iPhone 是否愿意在 nFore 的 iAP 通道上起 iAP2**：iPhone 已与 nFore 配对（HFP/A2DP 在用），理论上 SPP/iAP RFCOMM 可再开一条；但要看 iPhone 是否把该通道让给 CarPlay。需真机看 `onSppDataReceived` 是否有 iAP2 握手字节。
3. **`reqSppConnect` 是否要求先做 ACL/HFP 连接**：可能需先 `reqBtConnectHfpA2dp(mac)` 建立 ACL 再开 SPP。代码里 `connect()` 直接 `createRfcommSocket…connect()`，一般会自动建 ACL，但需验证。
4. **单连接数上限 7、并发保护**：nFore `MAX_CONNECTED_NUMBER=7`、有 `bPendingOutgoingConnection` 互斥，正常够用。
5. 原厂 App 若也占着 SPP 回调不受影响（多客户端各自注册回调）。

---

## 5. 方案对比（结合本次逆向）
| 方案 | 说明 | 可行性 | 工作量 | 风险 |
|---|---|---|---|---|
| **A. 有线 USB CarPlay** | iPhone 插线，Hplay 走 `IphoneUsbHost/Iap2UsbHost`，完全不碰蓝牙 | 高（需 USB Host 枚举 iPhone） | 小 | 低；要插线 |
| **B. 接入 nFore SPP/iAP（推荐无线方案）** | Hplay 绑 nFore AIDL，用 SPP/iAP 通道替换 AOSP bootstrap，iAP2 协议不变 | 中高（技术链路已打通，待 spike 验证 iAP 认证） | 中 | 中；iAP 认证与 iPhone 配合需实测 |
| C. 强行让 AOSP 抢蓝牙 | 两栈抢同一颗 MTK 芯片 | 低（AOSP 侧被 qtxa stub、射频被 nFore 占） | 大 | 高，且打断原厂蓝牙 |

**建议顺序**：先做 B 的 spike（成本低、验证核心未知），同时可并行确认 A 的 USB 枚举。若 B 的 iAP 认证走不通，再退 A。

---

## 6. 下一步（spike：用最小 APK 验证第三方可驱动 nFore）
写一个 ~50 行的验证 APK（内嵌 `com.nforetek.bt.aidl.*`）：
1. `bindService(action=com.nforetek.bt.manager.NfServiceManager)` → `INfCommandManager`；
2. `registerSppCallback` + `registerBtCallback`；`isSppServiceReady()`；
3. `reqBtPairedDevices()` → 打印 `retPairedDevices`（确认能读到 iPhone 及其 supportProfile）；
4. `reqSppConnect("FC:9C:A7:21:C1:52")` → 观察 `onSppStateChanged` 是否到已连接、`onSppDataReceived` 是否收到 iAP2 握手字节、是否触发 `onSppAppleIapAuthenticationRequest`。
5. 全量 logcat 记录，作为"B 可行/不可行"的判据。

> 这一步只读+建一条 SPP 连接，不动 Hplay、不动原厂蓝牙设置，安全可回退。
