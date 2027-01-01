# Hplay 接入 CarLink 方案（第三协议）

> 背景：Hplay 当前已有 CarPlay（原生实现）+ CarLife（外挂引擎）双协议、单活运行。用户希望再加入 CarLink。
> 参考 App「蒲公英 CarLink 0.3.0」= `com.ucarhu.carlinkhome`，本身就是一套完整、独立的车机端 App（ICCOA CarLink / UCAR SDK，含闭源原生库 `libovmsink.so`），普通 App 权限即可，无需 root / 系统签名。

---

## 0. 先看 Hplay 现有协议架构（决定复用方式）

- `Protocol` 枚举（`common/.../Protocol.kt`）：只有 `CARPLAY("carplay")`、`CARLIFE("carlife")`，未知值回退 CarPlay。
- `ProtocolRouter`：按当前协议解析出要启动的 Activity；CarPlay 走本包 `CarPlayHostActivity`；CarLife 走 `:carlife` 模块的 `CarlifeHostActivity`，或**已安装的外部引擎**（`EXTERNAL_CARLIFE_ENGINES`）。
- `RouterActivity`（唯一 launcher）→ 首次弹 `ProtocolPickerActivity`，之后直接转发。
- `BootReceiver` / `StartupKeeperService` 都调 `ProtocolRouter.resolveProtocolComponent`，自动跟随协议。
- 设置里 `buildProtocolRow()` 是 2 段开关（硬编码 index 0/1）。
- **CarLife 的实现方式 = 外挂引擎**：
  - `:carlife` 模块把 `carlife-engine.apk`（`com.muyetuge.carlifevehicle`，4.4MB）当 asset；
  - `CarlifeEngine` 用 `PackageInstaller`（MODE_FULL_INSTALL）首次安装、版本旧则静默升级；
  - `CarlifeHostActivity` 负责装/开引擎，并申请"悬浮窗"权限后起 `CarlifeOverlayService`（全屏引擎上的浮动齿轮，点它回到 Hplay 设置/切协议）；
  - 引擎是独立包、独立 UI，Hplay 不合并它的资源。

**关键结论**：CarLink 完全可以沿用同一套"外挂引擎"骨架，不需要在 Hplay 里重写 CarLink 协议。

---

## 1. 三条技术路线对比

| 路线 | 做法 | 工作量 | Hplay 体积 | 主要风险 |
|---|---|---|---|---|
| **A. 外挂引擎（推荐，复刻 CarLife）** | 新建 `:carlink` 模块，把蒲公英 APK 当 asset，PackageInstaller 安装后启动，复用 overlay/router/picker | 1–2 天 | +15~18MB（裁 arm64 后） | **版权/再分发授权**；第三方 App 不可控 |
| **B. 仅检测已安装引擎（零分发）** | 不打包，只在 `ProtocolRouter` 增加 `externalCarlinkComponent()` 探测 `com.ucarhu.carlinkhome`，装了就交给它 | 半天 | 0 | 需用户自行安装蒲公英；首次体验割裂（无引导） |
| **C. 原生重写 CarLink 协议** | 在 `shared/` 自研 BLE 配网 + WiFi AP/P2P + ECDH + 多路 Socket + WFD(Miracast) Sink | 数月 | 取决于实现 | `libovmsink.so` 闭源，**无 UCAR SDK 授权几乎不可行**；法律风险 |

**推荐 A**（要产品级自主再评估 C）。B 可作为 A 之前的 0 成本验证手段。

---

## 2. 推荐方案 A 详细设计

### 2.1 新增模块 `:carlink`（照抄 `:carlife` 结构）
```
carlink/
  build.gradle.kts            // com.android.library, namespace com.hpplay.carlink, 依赖 :common
  src/main/AndroidManifest.xml // REQUEST_INSTALL_PACKAGES / SYSTEM_ALERT_WINDOW / FGS + <queries>
  src/main/assets/carlink-engine.apk   // 蒲公英引擎（裁 arm64）
  src/main/java/com/hpplay/carlink/
    CarlinkEngine.kt          // 安装器：PACKAGE=com.ucarhu.carlinkhome
                              //        ACTIVITY=com.ucarhu.carlinkhome/.HomeActivity
    CarlinkHostActivity.kt    // 安装/启动引擎 + 起 overlay（仿 CarlifeHostActivity）
    CarlinkOverlayService.kt  // 浮动齿轮（可把 CarlifeOverlayService 泛化复用）
```
- `settings.gradle.kts` 加 `include(":carlink")`；`mobile/build.gradle.kts` 加 `implementation(project(":carlink"))`。
- library 模块的 manifest 会自动 merge 进 app，无需改 mobile manifest（除 `<queries>` 已含在模块里）。

### 2.2 协议枚举 / 路由 / UI 三处接线
1. `Protocol.kt`：加 `CARLINK("carlink")`。
2. `ProtocolRouter.kt`：
   - `CARLINK_ACTIVITY = "com.hpplay.carlink.CarlinkHostActivity"`；
   - `EXTERNAL_CARLINK_ENGINES = ["com.ucarhu.carlinkhome/com.ucarhu.carlinkhome.HomeActivity"]`；
   - `resolveProtocolComponent()` 增加 CARLINK 分支（own module → 外部引擎 → 回退）；
   - `isCarlinkAvailable()`。
3. `ProtocolPickerActivity`：从 2 卡片改 3 卡片（建议 3 列，或 2+1 换行）。
4. `CarPlayHostActivity.buildProtocolRow()`：分段从 2 项改 3 项，`index→Protocol` 映射改成 `listOf(CARPLAY, CARLIFE, CARLINK)[index]`（现在硬编码 `index==1`）。
5. `BootReceiver` / `StartupKeeperService`：无需改（已走 router）。

### 2.3 引擎体积裁剪（重要）
- 蒲公英 APK 38MB，其中 **x86 / x86_64 / armeabi 原生库约 30MB**；车机是 arm64（MTK8666 `spm8666p2_64_car`），只保留 `arm64-v8a` 即可，重打包后约 **15~18MB**。
- 做法：解包删 `lib/x86*`、`lib/armeabi-v7a` → 重新 zip（`resources.arsc`/dex 不动）→ 用 `apksigner` 重签（或保留原签；后续升级引擎须同签）。
- 若做 ABI split，仅 arm64 版 Hplay 内置引擎；x86 模拟器版不带。

### 2.4 安装与启动（复用 CarlifeEngine 全流程）
- `PackageInstaller` MODE_FULL_INSTALL 首次装；`needsUpdate()` 静默升级；`STATUS_PENDING_USER_ACTION` → 拉起系统确认。
- 首次进 `CarlinkHostActivity`：装引擎 → 申请 overlay 权限 → `CarlinkOverlayService.start()` → 启动 `com.ucarhu.carlinkhome/.HomeActivity` → `finish()`。
- 蒲公英引擎的运行时权限（蓝牙/定位/WRITE_SETTINGS）由引擎自己弹，Hplay 不用代劳。

### 2.5 单活与冲突处理（必须做）
- Hplay 是单活协议。CarPlay 会占用 BLE 广播 + WiFi(7000)，CarLink 也会占 BLE 广播 + WiFi AP + 57xxx 端口——**两者不能同时跑**。
- 切协议时显式收尾：
  - 离开 CarPlay → 停 `CarPlayBonjour`/VPN/热点、关 BLE 广播；
  - 离开 CarLife/CarLink（外部引擎）→ `am force-stop` 引擎包 + `CarlinkOverlayService.stop()` + 关热点；
  - 在 `ProtocolPickerActivity.choose()` 和设置 `saveSettingsAndReconnect()` 提交协议处统一调用一个 `stopOtherEngines(target)`。
- 首次安装引擎后建议直接进引擎（与 CarLife 一致），设置齿轮浮在上面。

### 2.6 权限清单（模块 manifest）
```xml
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES"/>
<uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>
<uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE"/>
<uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>
<queries><package android:name="com.ucarhu.carlinkhome"/></queries>
```

---

## 3. 风险与待确认（按优先级）

1. **版权 / 再分发授权（决定性）**：蒲公英是第三方商业 App。把它的 APK 打进 Hplay 属于再分发，需授权。若没有授权 → 只能走 **B（仅检测已安装）**，或去谈 **UCAR/CarLink SDK 授权**做 C。**这一条决定 A 是否可行。**
2. **Android 9 + 5G 热点**：蒲公英在 SDK<30 用反射建 AP；MTK8666 Android9 的 5G 热点是本项目已知难点（Hplay 自己都要靠 `ForceFiveGhzHotspotManager` 走 ADB 改 hostapd）。**需真机验证无线 CarLink 能否在目标车机跑通**，否则只能 2.4G 或不可用。
3. **引擎可控性**：第三方 App 的更新/崩溃/隐私不受 Hplay 控制；清晰度/帧率等参数只能进它自己的 UI 调，Hplay 设置无法联动。
4. **体积**：+15~18MB（裁 arm64 后），当前 debug 39MB → 约 55MB。
5. **签名一致性**：升级引擎须与原 APK 同签，蒲公英若换签要重新处理。

---

## 4. 建议的落地顺序

1. **先做 0 成本验证（路线 B 的前置）**：在目标车机（MTK8666 Android9）上手动装蒲公英 0.3.0，实测"安卓手机 → 车机无线 CarLink 投屏 + 触摸回传 + 5G 热点"是否真的能通。**这一步决定要不要继续。**
2. 若可用、且拿到**再分发授权** → 做 **A**（复刻 CarLife 外挂引擎，含 2.2~2.6）。
3. 若可用但无授权 → 做 **B**（仅探测已安装引擎 + 引导用户装），或推进 **C**（评估 UCAR SDK 授权）。
4. 若目标车机跑不通（尤其 5G 热点）→ 记录问题，评估是否换引擎版本或等 SDK。

---

## 5. 与 CarLife 接入的差异点（实施时注意）

| 点 | CarLife 引擎 | 蒲公英 CarLink 引擎 |
|---|---|---|
| 包名 | `com.muyetuge.carlifevehicle` | `com.ucarhu.carlinkhome` |
| 入口 | `...activity.MainActivity` | `com.ucarhu.carlinkhome.HomeActivity` |
| 形态 | 纯"引擎"（无独立首页感） | 完整独立 App（有自己的首页/设置/状态页） |
| 大小 | 4.4MB | 38MB（裁 arm64 后 ~15-18MB） |
| 无线要求 | CarLife 协议 | BLE 配网 + WiFi AP/P2P + WFD；5G 热点在 Android9 需验证 |
| 额外 | — | 需 `<queries>` 声明包可见性；可能需要它在后台保活 |
