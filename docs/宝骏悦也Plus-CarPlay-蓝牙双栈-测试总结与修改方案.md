# 宝骏悦也Plus CarPlay「连不上」——双蓝牙栈测试总结与修改方案

- 日期：2026-10-21
- 车机：宝骏悦也Plus（F510C / spm8666p2_64_car，MTK8666，Android 9，userdebug）
- 远程通道：frp 101.43.92.212:6000 → 车机 adb 5557（serial AEFWF664DH46KA0608）
- App：Hplay（com.hpplay）1.9.8 / 1818
- 手机：iPhone（蓝牙 MAC `FC:9C:A7:21:C1:52`，Apple OUI）

## 一、结论（一句话）
这台车是**「双蓝牙栈」**：真正的蓝牙由原厂 **nFore 私有栈**（`com.nforetek.bt`，对外名 **悦也PLUS-334687**）独占；Android 标准栈（`com.android.bluetooth`，名 F510C-000000）只是个**被厂商 stub 掉的空壳**。
- **能"读"两个栈的数据** —— 可以。
- **不能"一起用"两个栈** —— 不能。两颗栈共用**同一颗 MTK 蓝牙芯片**，射频被 nFore 独占，AOSP 侧拿不到射频。
- 所以"让 iPhone 配到 Android 栈、Hplay 直接拿到"（原方案2）**实测不可行**。

## 二、命令实测证据（app_process 直接调 android.bluetooth API）
1. AOSP `BluetoothAdapter`：name=`F510C-000000`，`getBondedDevices().size = 0`（前后都 0），`bt_config.conf` 里 `[Device]` 段数量 = 0。
2. `getRemoteDevice("FC:9C:A7:21:C1:52")` 能构造句柄，但 `bondState = 10 (NONE)`。
3. **发起配对** `createBond()` 返回 true，但状态 `10 → 11(BONDING) → 10(NONE)`，**10 秒后失败**：
   `BluetoothBondStateMachine: bondStateChangeCallback: Status: 10 Address: FC:9C:A7:21:C1:52 newState: 0`（Status 10 = 失败）。
4. **发起扫描** `startDiscovery()` 返回 true，但 14 秒**发现 0 个设备**（周围明明有很多蓝牙设备），且日志：
   `W/Qtxa: bluetooth startDiscovery(), bind server failed` —— AOSP 的 `BluetoothAdapter` 被厂商用 `com.qtxa.comm.QtxaServiceManager` 桥接层改过，非系统进程下 qtxa 服务不可用。
5. 对比：nFore 侧仍持有这台 iPhone（`com.sgmw.lingos.btcall` 的 `deviceAddress=FC:9C:A7:21:C1:52`、`SGMWSetting.xml` 的 `lastConnectedAddress=FC:9C:A7:21:C1:52`），是**活的连接**。

## 三、为什么"读到了也白搭"
Hplay 走的是 `android.bluetooth`（AOSP）。它要完成无线 CarPlay，除了"知道 iPhone 的蓝牙地址"，还必须**通过蓝牙建立 iAP2 的 RFCOMM 通道**（`BluetoothRfcommDuplexStream`）。而 RFCOMM 也要占用那颗被 nFore 独占的射频——AOSP 开不了（实测扫描 0 设备、配对失败）。
=> 就算把 nFore 里读到的 `FC:9C:A7:21:C1:52` 塞给 Hplay，它接着调 AOSP 开 RFCOMM 一样会失败。**瓶颈是"射频独占 + AOSP 被 stub"，不是"读不到设备"。**

## 四、可行的修改方案（按推荐度）
### 方案 A（推荐，风险最低）：有线 USB CarPlay，绕开蓝牙
- Hplay 已内置完整 USB/iAP2 通道（`IphoneUsbHost` / `Iap2UsbHost` / `Iap2UsbMuxHost` / `Iap2WiredCarPlayEndpoint`）。
- 做法：iPhone 用数据线插车机 USB（车机需以 USB Host 接 iPhone），Hplay 走有线 CarPlay，**完全不依赖蓝牙配对**。
- 优点：不受双栈冲突影响；缺点：要插线。
- 验证点：确认该车 USB 口对 iPhone 能枚举为 USB Host（CarLife/CarPlay 车机通常支持）。

### 方案 B（无线，工作量大）：Hplay 对接 nFore 栈
- Hplay 不再依赖 AOSP 配对，而是：①从 nFore 读 iPhone 蓝牙地址（已验证可读）；②通过 nFore 的 `NfServiceBluetooth/NfServiceSpp` 打开到 iPhone 的 RFCOMM/iAP2 通道（**需逆向 nFore 的 AIDL，确认它是否开放任意 UUID 的 RFCOMM**，不一定开放）。
- 风险：nFore 为私有栈、无文档，可能根本不暴露 iAP2 RFCOMM；需真机反复验证。仅在"必须无线"时考虑。

### 方案 C（不推荐）：强行让 AOSP 抢蓝牙
- 需先 `pm enable` 被禁用的 AOSP 蓝牙设置页，再设法让 AOSP 在 nFore 释放射频时抢到并配对——本质是两颗栈抢同一颗芯片，会打断原厂蓝牙（电话/音乐），且实测 AOSP 射频在这台车上是死的。不具可行性。

## 五、若走方案 A 需要的代码改动（Hplay）
1. `CarPlayController`：当检测到"无线蓝牙不可用（AOSP bonded 为空且厂商为双栈车）"时，**不再无限重试并报错**，而是提示并自动切到 **wired/USB** 路径（`startIphone()`/USB 分支）。
2. `CarPlayHostActivity`：启动页在双栈车（可用 `com.nforetek.bt` 存在 + AOSP 名以 F510C 开头 判定）时，把默认入口指向"有线 CarPlay"，并给出"请用数据线连接 iPhone"的提示。
3. 失败文案：把当前 `No iPhone paired over Bluetooth` 的误导性提示，改为"该车蓝牙由原厂栈管理，无线 CarPlay 不可用，请使用数据线（有线 CarPlay）"。
4. 保留无线路径，但在双栈车自动降级，避免每 2 秒重试刷屏。

## 六、复现/测试脚本
- 探测程序：`/tmp/btprobe`（javac+d8 → app_process），已在车机实测，输出见第二节。
- 车机上产物：`/data/local/tmp/btprobe.dex`（只读探测，可删）。
