# CH341-MFi Doctor 使用说明（Windows）

> 配套方案：[CH341-MFi-Doctor-方案.md](CH341-MFi-Doctor-方案.md)
> 适用设备：USB-ch341-mfi（CH341-MFi 3.0，WCH CH341 + MFi343S，oshwhub `project_hutacjoq`）
> 目标：把"这块板子到底通不通"从"上车 30 分钟"缩短到"桌面 30 秒"。

---

## 1. 它解决什么

以前判断一块 CH341-MFi 板子的好坏，必须：插到车上 → 装 App → 起 App → 抓 logcat → 读 I2C 扫描 → 倒推是软件问题还是硬件问题。

Doctor 把同一套检查搬到桌面：

- **USB 插笔记本**（不需要车机、不需要 iPhone）
- **双击 exe**，浏览器自动打开 `http://127.0.0.1:8765`
- 点「重新检测」→ 30 秒内看到六级流水线的结论：**正常 / 异常 + 根因 + 下一步怎么修**

它是**上车前的放行卡口**：全绿才允许上车。

---

## 2. 快速开始（Windows 10/11）

### 2.1 装驱动（只需做一次）

板子插上电脑后，Windows 会把它认成 `USB UART-LPT (COMx)`。Doctor 有三条路能拿到这块板子，**任选其一**：

#### 路线 A（推荐）：WCH 官方驱动 + `wch` 后端

不用换驱动，保留 WCH 自带驱动即可，Doctor 直接调用官方 `CH341DLLA64.DLL`（CarPlayStation 走的就是这条路）：

1. 装 [WCH CH341 驱动](https://www.wch.cn/downloads/CH341SER_EXE.html)（装完设备管理器里出现 `USB UART-LPT (COMx)`）
2. 把 `CH341DLLA64.DLL`（64 位）放到 exe 同目录，或装进系统
3. 直接跑 Doctor，后端选 `默认` 即可；会自动识别为 `wch`

优点：不破坏串口功能（COM 口照常可用）、是 CarPlayStation 验证过的路径。

#### 路线 B：Zadig 换 WinUSB + `winusb` 后端

Doctor 自己实现 CH341 的 0xAA 流协议，需要更底层的 bulk 访问权限：

1. 下载 [Zadig](https://zadig.akeo.ie/)（免安装绿色版）
2. `Options` → 勾选 `List All Devices`
3. 在下拉框里选中 `USB UART-LPT (COMx)`（或 `USB-SERIAL CH341 (COMx)`）
   - 认不出？看 `Device ID` 是否是 `VID_1A86&PID_5523`（MFi 3.0 板）或 `VID_1A86&PID_5512`
4. 右侧 `Replace Driver with:` 选 **WinUSB** → `Install Driver`
5. 装完**拔插一次**板子

> 需要保留串口功能（用 PuTTY 连 CH341）：改用 **libusbK (v4.7.0.0)** 驱动，Doctor 同样支持（`libusb` 后端）。

也可以用仓库自带的脚本先看驱动状态：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\check-usb-driver.ps1
```

输出里出现 `WinUSB : 已安装（可用）` 即可。

> 两条路互斥：同一个设备只能挂一个驱动。已经用 Zadig 换成 WinUSB 了，就走路线 B；想走路线 A 需先用 Zadig 换回 `CH341SER`，再装官方驱动包。

### 2.2 运行

双击 `ch341-mfi-doctor.exe`，浏览器会自动打开看板。

命令行参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--port` | `8765` | HTTP 端口 |
| `--host` | `127.0.0.1` | 监听地址（默认只监听本机；要给局域网其它机器看改成 `0.0.0.0`） |
| `--open` | `true` | 启动后自动打开浏览器（`--open=false` 关闭） |
| `--backend` | `auto` | `auto` / `winusb` / `wch` / `libusb`（`auto` 顺序：winusb → wch → libusb，**只连真实硬件，没有模拟器**） |
| `--mfi-test` | — | 按 Apple 数据手册跑一次 MFi 3.0 寄存器自检，在控制台打印结果后退出 |
| `--bridge` | — | 开启 TCP 桥接，让车机 App 通过网络用桌面上的 CH341，例如 `0.0.0.0:8770` |
| `--list` | — | 只列出 USB 设备后退出 |
| `--version` | — | 打印版本 |

### 2.3 看结果

看板从上到下、从左到右：

| 区域 | 看什么 |
|---|---|
| 顶部状态条 | `● 正常` / `● 异常`，异常时直接给根因和处置建议 |
| 左·设备卡片 | VID/PID、驱动名与驱动状态、速度、接口类/子类/协议、端点表（`0x02` OUT / `0x82` IN，maxpkt 32） |
| 中·流水线 | Stage0~Stage5 逐级徽标（通过/警告/失败/跳过）+ 耗时；点开看 hexdump 与逐项明细 |
| 右·I2C 地址 | MFi343 的固定地址 `0x10`（总线写 `0x20` / 读 `0x21`）：绿=ACK、灰=NACK、红=TIMEOUT；下方「深度扫描全部地址」可扫 `0x08`~`0x77` |
| 底部·日志 | 实时日志流（插拔、每级耗时、传输错误）+「重新检测」「导出报告」 |

「导出报告」会下载 `ch341-mfi-report-YYYYMMDD-HHMMSS.json`，含全部原始字节，可直接贴给开发或存进工单。

---

## 3. 六级流水线在查什么

| 级 | 名称 | 查什么 | 挂了说明 |
|---|---|---|---|
| Stage 0 | 驱动与枚举 | 设备在不在、描述符、端点表、驱动栈 | 驱动没装 / 被别的程序独占 |
| Stage 1 | USB 通道 | claim interface → `SET_CONFIGURATION(0→1)` → bulk OUT `[0xAA,0x61,0x00]` → bulk IN 回读 | 复位没做或没重新 claim；这是**车机上真实踩过**的坑 |
| Stage 2 | I2C 总线 | 按数据手册 67.5.3 探测固定地址 `0x10`（发一次 `0x20`，看到 ACK 就说明芯片活了）；必要时可深度扫描 `0x08`~`0x77` | 硬件侧 I2C 不通，软件已排除 |
| Stage 3 | MFi 芯片识别 | 候选 `0x10`、`0x11`：选设备版本寄存器 `0x00` 后单独纯读 | 芯片没焊好 / 供电缺失 / 地址不是候选值 |
| Stage 4 | MFi 协议 | protocol major(0x02)、证书长度(0x30)与证书体(0x31..)、认证状态(0x10) | MFi 凭证或协议不匹配 |
| Stage 5 | CarPlay 准入 | accessory 认证状态、配对记录、iPhone 枚举 | 到这一步仍红就别上车了，先修硬件 |

---

## 4. 常见结论 → 怎么修

| 看板现象 | 根因 | 处置 |
|---|---|---|
| Stage0 设备没枚举到 | 驱动缺失 / 线是充电线 / USB 口供电不足 | 换数据线、换 USB 口、用带供电的 hub；装 WinUSB；关掉占用该设备的程序 |
| Stage1 bulk 全超时，但 SET_CONFIGURATION 成功 | 复位后没重新 claim 接口 | Doctor 已固化"先复位再 claim"；仍有异常则拔插一次再测 |
| Stage2 全部 TIMEOUT（读 0 字节） | SDA/SCL 没有上拉，或总线被拉低 | 按 4.3 的表量：VCC、VCC→SDA、VCC→SCL、MFi343 的 EP |
| Stage2 只有一个地址有 ACK（`0x10` 或 `0x11`） | MFi343 的地址由芯片内部固定，这是正常的 | 只要 Stage3 能读出 device version 就没问题；这块板没有 RST 脚，不要加复位上拉 |
| Stage2 全部 NACK | 芯片不在位 / 虚焊 / 无供电 | 查 MFi343S 焊接与 VDD |
| Stage3 过了，Stage4 证书读不出 | 证书窗口读失败或凭证不匹配 | 对比车机 `BUILT_IN` 证书与硬件认证路径 |
| Stage4 过了，Stage5 认证失败 | accessory 认证没通过 | 确认配对记录与 iPhone 侧状态 |

### 4.1 这块板（3.0 / MFi343）的真实电路 —— 来自 3.0 板原理图逐网核对

来源：立创工程 `project_hutacjoq` 的 **MFI3.0 原理图**（文件 `ch341-to-mfi-chip`）+ 官方 `BOM表.xlsx`。下面每一行都对着原理图核过，不是猜的。

**U3 = MFI343S00177-L（DFN-8，3.0×2.0，中心 1.6mm 散热焊盘 EP）**

| 引脚 | 网络 | 说明 |
|---|---|---|
| 1 / 4 / 7 / 9(EP) | **GND** | EP 是散热焊盘，也是地；**EP 没焊好芯片就是死的** |
| 2 / 3 | NC | 空脚 |
| **5** | **SDA** | → CH341F 的 pin23 |
| **6** | **SCL** | → CH341F 的 pin24 |
| **8** | **VCC** | 3.3V（U2 LDO 输出） |

> **MFi343 没有复位引脚。** 2.0 板那颗 MFi337 的第 7 脚是 RST（接 CH341F 的 CS0）；3.0 换成 MFi343 之后这个脚不存在。
> 所以：**CP 的 I2C 地址由芯片内部固定**，既不会被复位锁到 0x10，也不会被 CH341 的 D0 脉冲改地址 —— 这块板上根本不存在"RST 上拉缺失"这种故障。

**U1 = CH341F（QFN-28）**

| 引脚 | 网络 |
|---|---|
| 1 | ACT# → R1（2kΩ）→ GND |
| 2 | RST#（CH341F 自身复位脚）NC |
| 9 | V3（已接） |
| 10 / 11 | UD+ / UD− → D1（USBLC6-2P6）→ USB |
| 13 / 14 | XI / XO（晶振） |
| **23 / 24** | **SDA / SCL** → MFi343 的 pin5 / pin6 |
| 15~22 | NC（**D0~D5 全部未引出**） |
| 28 / 29 | VCC 3.3V / EP→GND |

**电源与上拉**

| 位号 | 值 | 作用 |
|---|---|---|
| U2 | MG6226T3-33 | USB 5V → **VCC 3.3V**（C5 / C6 各 2.2µF） |
| R1 | 2kΩ | ACT# 下拉 |
| **R2** | **4.7kΩ** | **VCC → SDA** |
| **R3** | **4.7kΩ** | **VCC → SCL** |
| C2 / C4 | 100nF | CH341F / MFi343 的 VCC 去耦 |

**由此得到四条结论**

1. **万用表该量四项**：VCC = 3.3V；VCC→SDA ≈ 4.7kΩ；VCC→SCL ≈ 4.7kΩ；**MFi343 的 EP 对 GND ≈ 0Ω（导通）**。
2. **没有 RST 这回事**：不要找 RST 节点、不要加复位上拉、不要用 D0 脉冲复位。2.0 板多出来的两个 4.7kΩ（R4/R5）在 3.0 板上消失，是**正确的简化**（MFi337 才有 RST/CS0）。
3. **地址固定**：总线上最多只有一个地址有 ACK，0x10 或 0x11 都可能；只要能读出 device version，芯片就是活的。
4. **车机那次"CP 没应答"不作数**：车机侧 bulk 传输在 USB 层就超时了，I2C 命令根本没上总线。

---

### 4.2 3.0 板设计审查（原理图 + BOM 表双向核对）

| 器件 | **MFI3.0（你手上这块）** | MFI2.0（新版） | MFI2.0 旧版 |
|---|---|---|---|
| U1 | CH341F（QFN-28） | CH341F | CH341F |
| U3（协处理器） | **MFI343S00177-L**，DFN-8 3.0×2.0，EP 1.6mm，LCSC C33770534 | MFI337S3959，USON-8 2.5×2.5（Infineon） | MFI337S3959 |
| U2（电源） | **MG6226T3-33 LDO（3.3V）** | MG6226T3-33 LDO | TPS62237 DC-DC + L1 10µH |
| 上拉/电阻 | R1=2k，**R2/R3=4.7k**（只有两个） | R1=2k，**R2/R3/R4/R5=4.7k**（四个） | R1=2k，R2~R5=4.7k（四个） |
| 电容 | 4×100nF + 2×2.2µF | 同左 | 2×2.2µF + 4.7µF + 6×100nF |
| 保护 | D1 USBLC6-2P6 | 同左 | 同左 |

**审查结论**

1. **VDD 是 3.3V，不是 5V。** USB 口进来的 5V 经 U2（MG6226T3-33）降到 3.3V，给 CH341F 和 MFi343 供电。量 VCC 时按 3.3V 判定。
2. **上拉是 4.7kΩ（不是 2.2k）。** 3.0 板的 R2/R3 就是 4.7kΩ 拉到 3.3V，对应 SDA/SCL。
3. **3.0 板比 2.0 板少两个 4.7kΩ，这不是缺陷。** MFi337 有 RST/CS0（和另一个 IO），需要额外的上拉；MFi343 没有复位脚，**少掉的上拉是正确简化**。→ "加一颗 4.7k 到 RST" 这条修复建议对 3.0 板**无效**，别去焊。
4. **真正的头号风险是焊接。** MFi337 的 USON-8（2.5×2.5）换成了 MFi343 的 DFN-8 + 1.6mm EP 散热焊盘，而板子是 OSP 表面处理 —— 虚焊/连锡概率最高，EP 没焊到地芯片就不工作。作者自己也提醒 OSP 不建议直接用热风枪。
5. **BOM 不完整。** 板上丝印能看到 `C8`，但 BOM 只列了 C1~C6；原理图上 XI/XO 有连线而 BOM 里没有晶振。→ 下单/核对时以实物为准，BOM 当参考。
6. **总线是干净的**：板上没有别的 I2C 从设备，唯一的应答者只能是 MFi343。
7. **CH341F 的 D0~D5 没有引出**，所以 GPIO 脉冲复位这条路在这块板上不存在（反正 MFi343 也不需要）。

---

### 4.3 万用表怎么测（按 3.0 板实际电路，四步出结论）

工具：万用表（欧姆档 / 直流电压档 / 二极管档）、细探针或面包板夹、USB 供电（插电脑即可）、拍照记录。

> 先把板子从 USB 接收器外壳里取出（**先拍照**，MFi343 很小），或者用夹子直接夹住 DFN-8 的焊盘。

**第 0 步：先找到 5 个点**

| 要找的点 | 怎么找 |
|---|---|
| **VCC（3.3V）** | U2（MG6226T3-33，SOT-23-3）的 OUT 脚；或 MFi343 的 pin8 |
| **GND** | MFi343 的 **EP 散热焊盘**（中间那块大焊盘）就是地，最好碰 |
| **SDA** | U3 的 pin5（与 CH341F pin23 相连） |
| **SCL** | U3 的 pin6（与 CH341F pin24 相连） |
| **V3** | CH341F 的 pin9（板上已接，用来确认 CH341 侧的 3.3V 轨） |

> 认不准 SDA/SCL 就用断电电阻法：**VCC 对哪个焊盘是 4.7kΩ，那个就是 SDA/SCL**（板上只有 R2/R3 两个 4.7k）。

**第 1 步：断电静态测（拔掉 USB）**

| 测量 | 期望 | 不对说明 |
|---|---|---|
| VCC ↔ GND | 4.7kΩ ~ 5.1kΩ（= R2+R3 串联） | 开路/短路 = R2 或 R3 没焊/焊错 |
| VCC ↔ SDA | 4.7kΩ（单独） | OL = R2 缺件或虚焊；0Ω = SDA 短路 |
| VCC ↔ SCL | 4.7kΩ（单独） | OL = R3 缺件或虚焊；0Ω = SCL 短路 |
| **MFi343 EP ↔ GND** | **≈0Ω（导通）** | **OL = 中心散热焊盘没焊上 → 芯片必死的头号原因** |
| MFi343 各脚 ↔ GND（二极管档：红笔接脚、黑笔接 GND） | 0.45~0.65V | **OL = 虚焊；0.1V 以下 = 短路** |
| CH341F 各脚 ↔ GND（二极管档） | 0.4~0.8V | 全 OL = CH341F 虚焊 |

**第 2 步：通电动态测（插上 USB，等 2 秒）**

| 测量 | 期望 | 不对说明 |
|---|---|---|
| VCC ↔ GND | **3.3V ± 0.2V**（LDO 输出） | 0V = LDO 没工作 / 5V 没进板；5V = 没经过 LDO |
| SDA ↔ GND（直流档） | ≈3.3V（空闲高） | **0V = 总线被拉死**（芯片钳位/短路） |
| SCL ↔ GND | ≈3.3V | 0V 同上 |
| V3（CH341F pin9）↔ GND | 3.3V 或悬空 | **0V = CH341 侧供电/接线有问题** |
| USB 口 5V 与板端 | 5V ± 0.2V | 0V = USB 没供电/口或线坏 |

**第 3 步：万用表当"逻辑分析仪"（可选，但很有用）**

在 SDA、SCL 各串一颗 1kΩ 电阻，然后用万用表**交流电压档**分别测 SDA、SCL 对地：

- 跑一次 Doctor 的「重新检测」（Stage2 探测固定地址 `0x10`）时，SCL 上应该出现跳变（交流档读数明显跳动）。
- **SCL 完全不动** → CH341F 根本没在发 I2C → USB 层/驱动问题，跟板内电路无关。
- SCL 在动、SDA 一直是高 → CP 从来没 ACK → 回到第 1、2 步看上拉、供电和焊接。

**第 4 步：如果是焊接问题（EP 不导通 / 二极管档读 OL）**

1. 先补 **EP 散热焊盘**：少量助焊剂 + 烙铁把中心大焊盘和地连上（DFN 的 EP 最容易虚焊）。
2. 再逐脚补焊 MFi343 的 pin5/pin6/pin8（作者提醒 OSP 板别用热风枪，先给焊盘镀锡）。
3. 确认 C4（100nF，MFi343 的 VCC 去耦）确实紧贴并焊牢。
4. 重新插 USB，跑 Doctor。

**第 5 步：看报告怎么对号入座**

| Stage2 结果 | 含义 | 下一步 |
|---|---|---|
| 112 个地址里有一个 ACK（0x10 或 0x11） | 芯片活着！ | 后面是 MFi 协议/证书问题，与硬件无关 |
| 全部 NACK / 0xFF 填充 | 芯片在总线上但不响应 | 查供电、焊接、上拉（第 1、2、4 步） |
| 全部 timeout | USB 层或写方向没通 | 查驱动/后端/线材，与板内电路无关 |

## 5. 边界（重要）

**能在 Windows 测的** —— CarPlay 的**准入层**：

- MFi343S coprocessor 是否在线、协议版本、accessory list
- accessory 认证/配对状态

**不能在 Windows 测的** —— CarPlay 的**数据面**（视频 / 音频 / iAP2 通道），它需要 Android 车机端 App + 真 iPhone。

所以 Doctor 是**上车前的卡口**，不是完整的 CarPlay 替代品。要完全不上车跑通全流程，用 P3 网络桥（见第 8 节）。

---

## 6. 没有模拟数据（重要）

**v1.3.0 起，这个 exe 里没有模拟器。**

- 生产构建只注册三个真实后端：`winusb`（Zadig 装 WinUSB）、`wch`（WCH 官方 CH341DLL）、`libusb`（libusb-1.0.dll）。
- 二进制里**没有** `internal/simulator` 包（`go tool nm` 查得到），也没有 `--simulate` / `--scenario` 参数。
- 看板与报告里的每一个数字都来自你插着的那块板子；板子不在，后端就报"不可用"，不会拿假设备顶替。
- 仓库里的 `internal/simulator` 与 `cmd/devserver` 只服务于开发者自测，**不随交付包分发**。

判别方法（打开导出的 JSON，看顶层 `backend` 与 `simulated` 两个字段）：

| 字段 | 正常值 | 含义 |
|---|---|---|
| `backend` | `"winusb"` / `"wch"` / `"libusb"` | 数据来自真实驱动 |
| `simulated` | `false` | 真实读数（生产构建恒为 false） |
| `device.product` | `CH341 USB UART-LPT` | 板子上报的原始产品名 |
| `device.serial` | 真实序列号 | 板子上报的原始序列号 |

如果 `backend` 是空字符串，说明三个后端都没可用（驱动没装 / 板子没插），这时工具会明确告诉你缺什么。

---

## 6.1 看板长什么样（生产 exe 实拍）

下面这张是**生产 exe 在没有插板子时**的真实画面：没有设备就如实报"未检测到 CH341-MFi 桥接芯片"，并给出安装驱动与重新插拔的处置建议；没有红色横幅，也没有任何假读数。插上板子后同一张图会变成设备信息卡 + 六级流水线 + I2C 固定地址面板。

![CH341-MFi Doctor 看板](CH341-MFi-Doctor-看板.png)

---

## 7. 从源码构建

```bash
cd tools/ch341-mfi-doctor
./build.sh          # 跑测试 + 交叉编译 dist/ch341-mfi-doctor-windows-amd64.exe 等
```

依赖：Go 1.24+。无第三方 Go 依赖，纯标准库 + Windows 系统调用。

---

## 8. 网络桥（P3）：板子留在桌面，车机 App 照样能跑

Doctor 起桥后，会把桌面上的 CH341 以 TCP 暴露出去，车机端的 App 通过 `RemoteCh341Transport` 走 TCP 访问 I2C——**板子不用插到车上**，就能在车机上跑完整的 MFi 认证链路。

桌面侧：

```bash
./ch341-mfi-doctor.exe --bridge 0.0.0.0:8770
```

车机侧（App 内）：

```kotlin
RemoteCh341Transport(
    host = "桌面电脑的局域网 IP",
    port = 8770,
).use { transport ->
    transport.open()
    val data = transport.transaction(0x11, byteArrayOf(0x00), 1)
}
```

客户端实现：`shared/src/main/java/com/hpplay/transport/RemoteCh341Transport.kt`；桥接协议（Go 端）：`tools/ch341-mfi-doctor/internal/bridge/bridge.go`。

---

## 9. 交付物

| 文件 | 说明 |
|---|---|
| `tools/ch341-mfi-doctor/dist/ch341-mfi-doctor-windows-amd64.exe` | Windows x64 主程序（7.1 MB，单文件，无需运行时） |
| `tools/ch341-mfi-doctor/dist/ch341-mfi-doctor-windows-arm64.exe` | Windows ARM64 |
| `tools/ch341-mfi-doctor/dist/ch341-mfi-doctor-darwin-arm64` | macOS 开发版（本机自测） |
| `tools/ch341-mfi-doctor/scripts/check-usb-driver.ps1` | Windows 驱动自检脚本 |
| `docs/车机/CH341-MFi-Doctor-使用说明.md` | 本文件 |
| `docs/车机/CH341-MFi-Doctor-方案.md` | 方案与选型记录 |
| `docs/车机/CH341-MFi-Doctor-看板.png` | 看板截图（生产 exe 实拍，无假数据） |

当前版本 **v1.3.1**，`--version` 与看板状态条都会打印它。产物校验值：

```text
ch341-mfi-doctor-windows-amd64.exe
  sha256 d70aa899531d12a3690cd8b68500e9724c6167d85d6ff727d59c0fb712517f45
ch341-mfi-doctor-windows-arm64.exe
  sha256 fae5991c56b636e64a9635dd7691dab9af1a57c3aa184380ccc25362944a99c4
```

自检（发布前跑过）：

```text
go tool nm dist/ch341-mfi-doctor-windows-amd64.exe | grep internal/simulator   → 无输出
strings  → CH341DLLA64.DLL / CH341DLL.DLL / winusb.dll / setupapi.dll / libusb-1.0.dll
```


---

## 10. 确认这份报告是真实读数

打开导出的 JSON，看顶层 `backend` 与 `simulated` 两个字段：

| JSON 字段 | 正常值 | 含义 |
|---|---|---|
| `backend` | `"winusb"` / `"wch"` / `"libusb"` | 数据来自真实驱动 |
| `backend` | `""`（空） | 三个后端都不可用：板子没插，或驱动没装 |
| `simulated` | `false` | 真实读数（生产构建恒为 false） |
| `device.product` | `CH341 USB UART-LPT` | 板子上报的原始产品名 |
| `device.serial` | 真实序列号 | 板子上报的原始序列号 |
| `device.driver` | Windows 上的真实驱动名 | 例如 `WinUSB` 或 `WCH CH341 (CH341DLL)` |

**v1.3.0 起不会再出现假数据**：exe 里没有模拟器包，也没有 `--simulate` / `--scenario` 参数；后端选不到真实驱动时直接报错并说明每个后端缺什么，不会用假设备顶替。

### 10.1 拿到新版本后按这个顺序做

```text
1. 插板子
2. 跑 scripts\check-usb-driver.ps1     → 必须看到 "WinUSB : 已安装（可用）"
   没看到就按 2.1 节用 Zadig 换驱动，然后拔插一次板子
3. 双击 ch341-mfi-doctor.exe
4. 看板顶部必须显示后端 winusb（或 wch）、版本 v1.3.0，没有红色横幅
5. 点「重新检测」
6. 导出报告 JSON，确认 backend 是 winusb/wch/libusb 之一、simulated == false
```

只有第 6 步的 JSON 才能用来判断板子哪里有问题。

### 10.2 仍然读不到真实设备怎么办

| 现象 | 原因 | 处置 |
|---|---|---|
| 启动即报「没有可用的真实 USB 后端」 | 没装 WinUSB 驱动 | 用 Zadig 绑定 WinUSB，再拔插板子 |
| 提示「未检测到绑定 WinUSB 驱动的 USB 设备（当前驱动：X）」 | 板子还在用 CH341 串口驱动 | Zadig 选 `USB UART-LPT (COMx)` → Replace Driver with WinUSB |
| 驱动是 WinUSB 但设备不出现 | 另一个程序占着设备 | 关掉串口助手/其它占用 COM 的程序，再插拔 |
| 想保留串口功能 | 串口驱动和 bulk 访问互斥 | 改用 `wch` 后端（官方驱动）或 libusbK |

---

## 11. v1.2.0：多了一个后端，判定也按 CarPlayStation 校准了

### 11.1 新增 `wch` 后端（不用 Zadig）

v1.1.0 之前只有 `winusb`（要 Zadig 换驱动）和 `libusb`（要 libusbK + DLL）两条路。v1.2.0 增加了 **`wch`**：直接调用 WCH 官方的 `CH341DLLA64.DLL` / `CH341DLL.DLL`，**装官方驱动就行，不用换驱动，COM 口也不受影响**。这正是 CarPlayStation 用的那条路。

| 后端 | 需要什么 | 适合谁 |
|---|---|---|
| `winusb` | Zadig 把设备换成 WinUSB | 已经换过驱动的机器 |
| `wch` | WCH 官方驱动（CH341SER）+ `CH341DLLA64.DLL` | 想保留串口功能的新机器 |
| `libusb` | libusbK filter + `libusb-1.0.dll` | 需要 libusb 生态 |

`auto` 的顺序是 `winusb → wch → libusb`，全都不通就直接报错并说明每个后端缺什么。

官方 DLL 从哪拿：装完 [WCH CH341 驱动](https://www.wch.cn/downloads/CH341SER_EXE.html) 后，在 `C:\Windows\System32\` 下找 `CH341DLLA64.DLL`（64 位系统）；也可以从 WCH 驱动包里直接拷一份放到 exe 同目录。

### 11.2 扫描与判定按 CarPlayStation 校准

v1.2.0 把 CarPlayStation（同样支持这块 `project_hutacjoq` 板）的三处关键行为搬了过来：

1. **读回全 `0xFF` = 从器件没应答**。USB-I2C 桥在被 NACK 时仍然报"成功"，只是把读缓冲区填成 `0xFF`。以前这会被误当成"有应答但数据是 0xFF"，现在归类为 NACK，并区分「总线空闲填充」与「真的没接器件」。
2. **唤醒重试**：CP 刚上电常常处于休眠状态，第一次读被 NACK 属于正常。工具现在会连读 **8 轮（每轮间隔 50 ms）** 候选地址 `0x10` / `0x11`；总线扫不到任何地址时还会 **200 ms 后复扫一遍**。
3. **判定文案对齐**：总线全静时的建议改成 CarPlayStation 的原话口径 —— *"the coprocessor is unpowered, held in reset, or not wired to this bridge"*，并附上 4.1 节的万用表测点。

另外 Stage3（MFi 芯片识别）现在是**恢复级**：即使 Stage2 总线扫描失败也会继续唤醒重试；一旦在唤醒轮里找到芯片，Stage2 的 fail 会降级为 warn，Stage4/5 继续往下跑。

---

## 12. v1.2.1：按 3.0 板原理图把判定改对了

对照 **MFI3.0 的原理图**（`ch341-to-mfi-chip`）逐网核对之后，改了三件事：

1. **删掉了所有关于 RST/CS0 的判定与建议。**
   MFi343（DFN-8）的 `2/3` 脚是 NC —— **它根本没有复位引脚**，I2C 地址由芯片内部固定。
   此前"CP 被 D0 脉冲重锁到 0x10""补一颗 4.7k 到 RST"这两条建议对这块板是错的，已全部删除。
2. **R4 规则收紧。**
   以前"芯片在 0x10 应答、0x11 不应答"就会报 warn —— 那对地址固定的 MFi343 是**误报**。
   现在只有在 **0x10 应答且协议阶段仍然没过** 时才提示；芯片在 0x10 上一切正常时判为 **通过**。
3. **建议改成对准 3.0 板电路的测点**：VCC=3.3V、VCC→SDA=4.7kΩ、VCC→SCL=4.7kΩ、
   **MFi343 的 EP 散热焊盘对 GND ≈ 0Ω**（DFN-8 + OSP，EP 没焊好芯片就是死的），
   并提示用二极管档逐脚找虚焊。

---

## 13. v1.3.0：手册级 MFi 3.0 寄存器自检 + 彻底去掉模拟数据

### 13.1 按 Apple 数据手册逐寄存器自检（18 项）

工具现在内置一个**按 Apple《MFi 3.0 Coprocessor》数据手册**写的自检，直接对 MFi343 的 7 位地址 `0x10`（写地址字节 `0x20` / 读地址字节 `0x21`）发标准的 I2C 时序：

| 自检项 | 寄存器 | 期望 |
|---|---|---|
| Device Version | `0x00` | `0x07` |
| Authentication Revision | `0x01` | `0x01` |
| Auth Protocol Major / Minor | `0x02` / `0x03` | `0x03` / `0x00` |
| Device ID | `0x04` | `00 00 03 00` |
| Error Code | `0x05` | `0x00` |
| Self-Test Status | `0x40` | `0x00` |
| Challenge Data Length | `0x20` | `0`（没有挑战时） |
| Device Certificate Serial | `0x4E` | 32 字节 ASCII |
| Accessory Certificate Length | `0x30` | `607`~`609` |
| Accessory Certificate Data | `0x31`~`0x35` | 128 字节一页分页读，并解析 X.509 |
| Write Challenge | `0x21` | 必须正好写 32 字节 |
| Start Challenge Response | `0x10` | 写 `0x01` 启动 |
| Wait For Challenge Response | `0x10` | bit6-4 Procedure Results = 1 |
| Challenge Response Length / Data | `0x11` / `0x12` | `64` 字节 |
| Error Code After Authentication | `0x05` | `0x00` |
| Sleep-Wake | `0x60` | 写 `0xEE` 休眠后再读要能醒 |

用法：

- 看板：点「MFi 3.0 寄存器自检」按钮，结果逐行显示（通过=绿，失败=红），并给出证书摘要（主题、签发者、序列号、有效期、ECDSA P-256 / SHA-256）。
- 命令行：`ch341-mfi-doctor.exe --mfi-test` → 打印表格后退出（退出码 0 表示全部通过）。

手册要点：读寄存器要**两笔事务**（先写寄存器号并 STOP，等 ≥5 ms，再纯读）；证书读完要等 `t_CERT`（手册未给数值，工具用可配常量，默认 100 ms）；写 `0x20`（Challenge Data Length）会返回 Error Code `0x02`，因为它是只读寄存器。

### 13.2 生产构建里没有任何模拟数据

- 二进制只注册 `winusb` / `wch` / `libusb` 三个真实后端，`go tool nm` 里查不到 `internal/simulator`。
- 删除了 `--simulate` / `--scenario` 参数，看板后端下拉里也没有 simulator。
- 判定引擎新增一条：**芯片在 `0x10` 正常应答、协议阶段也通过、只是总线上没有 iPhone** → 判为**通过**并注明"CarPlay 准入未测"，不再误报 warn。


## 14. v1.3.1：按数据手册固定地址探测

**改了什么**

1. **Stage 2 不再扫 112 个地址**。MFi343 的 I2C 地址是芯片内部固定的：7 位地址 `0x10`，总线写字节 `0x20`、读字节 `0x21`（数据手册 67.5.3 / Table 67-15）。默认只发一次 `0x20`（只带寄存器号、不带数据），CH341 回的 ACK 状态字节里地址字节 ACK 即证明芯片活了。
2. **看板右侧从 112 格热力图换成「I2C 地址」面板**：一个大格子显示固定地址 `0x10` 的状态（绿=ACK / 灰=NACK / 红=TIMEOUT），下面写明「7 位地址 0x10 · 总线写 0x20 · 总线读 0x21」。
3. **保留深度扫描作为排查手段**：看板右侧「深度扫描全部地址」按钮会扫 `0x08`~`0x77`（只在你怀疑板子不是 MFi343、或者芯片被改成别的地址时才用）；命令行等价参数 `--deep-scan`。
4. **修了一个真实 bug**：Self-Test Status（寄存器 `0x40`）按手册 Table 67-24 是 **0=Error、1=Pass**，健康协处理器应回 **0x80**（bit7=1）。v1.3.0 里判成了 bit7=0 才算通过，已改正（`internal/mfi3/selftest.go`）。

**怎么用**

- 正常排查：什么都不用改，直接点「重新检测」。
- 怀疑地址不对：点右侧「深度扫描全部地址」。
- 命令行：`ch341-mfi-doctor-windows-amd64.exe --deep-scan`
