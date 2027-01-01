# nFore SPP 通道 · 真机验证结果（含对上一版结论的修正）

- 日期：2026-10-21
- 验证手段：最小验证 APK `com.probe.nfspp`（内嵌 nFore 全套 AIDL，绑定 `NfServiceManager`）
- 设备：宝骏悦也Plus，frp 101.43.92.212:6000

---

## 一、验证做了什么（全部成功执行）
APK 成功：绑定 `com.nforetek.bt/.manager.NfServiceManager` → 拿到 `INfCommandManager` →
`getNfServiceVersionName()=3.6.354,…MT8666_Pie_v0.0.17`、
`getBtLocalAddress()=50:C3:A2:1B:93:5D`、
`registerSppCallback=true` / `registerBtCallback=true`、
`reqSppConnect("FC:9C:A7:21:C1:52")=true`。
**结论：第三方 App 通过 AIDL 驱动 nFore 完全可行，接口确实对外开放。**

## 二、但连接失败了，且暴露了真正的架构
调用 `reqSppConnect` 后：
```
[spp] state FC:9C:A7:21:C1:52 110->120           // 开始连接
[bt]  bond FC:9C:A7:21:C1:52 330->331            // 触发重新配对 BONDING
bt_btif: bta_dm_authentication_complete_cback deleting fc:9c:a7:21:c1:52 - result: 0x05   // 认证失败
[bt]  bond 331->330 ; [spp] state 120->110 ; ERROR code=98
```
`0x05 = 认证失败`。**nFore 的 SPP 一建 RFCOMM 就去重新配对，而 AOSP 里没有这台 iPhone 的链路密钥，iPhone 用旧密钥拒绝 → 认证失败。**

## 三、关键修正：nFore 不是独立射频栈，而是 AOSP 蓝牙进程内的注入式管理层
证据（推翻上一版"双栈、nFore 独占射频"的说法）：
1. 真正跑 bluedroid 的是 **`com.android.bluetooth`（pid 20659）**，`bt_btif / bta_dm_*` 都在它里面。
2. `nFore`（`com.nforetek.bt`，pid 1088）**纯 Java 进程，不加载任何蓝牙 native .so**。
3. nFore 通过绑定 **`com.android.bluetooth/.nfservice.NfJniService`**（`exported=true`）来干活——即 nFore 是在 AOSP 蓝牙进程里注册的一个 **native/binder 服务层**，HFP/A2DP/SPP 都经由它落到同一套 bluedroid。
4. 两边共用**同一个适配器地址 `50:C3:A2:1B:93:5D`**、共用**同一个密钥库 `/data/misc/bluedroid/bt_config.conf`**。

> 换句话说：不存在"两个射频栈二选一"。只有一个 bluedroid 射频，nFore 是它的一个"增强管理层"，标准 `BluetoothAdapter` 是它的"标准门面"。

## 四、真正的问题：这台车当前根本没有 iPhone 的配对密钥
- `bt_config.conf` 与 `bt_config.bak` **完全一致，只有 [Info]/[Adapter]，0 个 [Device] 段**（即没有任何配对链路密钥）。
- 且 `TimeCreated = 2026-10-19 15:35:16，FileSource=Backup` —— **配对库在 10-19 被重置/回滚过**。
- 原生蓝牙设置页实况：**"当前已连接"下只有 USB（充电）；"之前连接的设备"为空**；`dumpsys bluetooth_manager` 里 `Bonded devices: 空 / mCurrentDevice: null / STATE_DISCONNECTED`。
- 所以：**此刻 iPhone 与这台车并没有蓝牙配对**。你之前看到的"已连接 iPhone"是更早的状态（很可能是 10-19 重置之前，或另一台车 `F510C-450608`）。

## 五、这对方案意味着什么（修正后）
**之前判断"nFore 内置 iAP 通道、能直接拿到"——技术上 nFore 确实会走 iAP UUID（`00000000-deca-fade-…`，与 Hplay 一致），但前提是目标设备"已配对、有链路密钥"。现在这台车没有密钥，所以任何基于蓝牙的路（无论 AOSP 还是 nFore）都会卡在"重新配对 → 0x05 认证失败"。**

### 真正的根因链
1. 配对库在 10-19 被重置 → iPhone 链路密钥丢失；
2. iPhone 仍持有旧密钥，重新配对时拒绝 → `0x05`；
3. 无论走 AOSP `BluetoothAdapter` 还是 nFore `reqSppConnect`，都因此失败。

### 修正后的可行方案（按优先级）
**① 先做"干净重配对"（前置，必须）**
- 手机端：设置 → 蓝牙 → 忽略此车（"F510C-000000"/"悦也PLUS-334687"）。
- 车机端：打开蓝牙设置页 →"之前连接的设备"里若有余项删除；或直接重新配对。
- 重新配对成功后，`bt_config.conf` 会重新出现 `[Device]` 段（含 LinkKey），`bondedDevices` 才非空。
- 只有这一步做成，后面所有蓝牙路径才可能通。

**② 若只想要"手机蓝牙音乐/电话"** → 干净重配对后走 nFore 原生即可（系统自带的连接）。

**③ 若要无线 CarPlay** → 干净重配对 + 让 nFore 把该设备识别为 iPhone（PROFILE_IAP）后，Hplay 用 nFore SPP 的 iAP 通道（即上一版方案 B），此时才可能建链成功；仍需验证 iAP2 认证由谁完成。

**④ 有线 USB CarPlay** → 完全绕开配对问题，最稳，仍建议作为兜底（设置页"当前已连接"已显示 USB，说明 USB 通道在）。

## 六、给用户的直接建议
先问一句：**你现在在车上，能不能用 iPhone 正常连蓝牙放歌/打电话？**
- 能 → 那台"已连接"的是**另一台车**（`F510C-450608`），当前这台 `F510C-000000` 需要你重新配对一次 iPhone；
- 不能 → 说明这台车确实掉了配对（10-19 重置所致），需要重新配对。
无论哪种，**先在这台车上做一次干净的蓝牙重配对**，是所有方案的第一步。

## 七、残留清理
- 探测 App `com.probe.nfspp` 已 `force-stop`；安装包可 `pm uninstall com.probe.nfspp` 删除。
- 探测未改变配对库（仍 0 个 [Device]），未改系统设置。
