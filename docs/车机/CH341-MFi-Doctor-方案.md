# CH341-MFi Doctor — Windows 端监测与 CarPlay 准入测试工具（方案）

> 状态：已实现并交付（v1.3.0；P0~P3 全部落地，exe 已交叉编译出包，见 [CH341-MFi-Doctor-使用说明.md](CH341-MFi-Doctor-使用说明.md)）
> 关联设备：USB-ch341-mfi（CH341-MFi 3.0 开源板，WCH CH341 + MFi343S，oshwhub `project_hutacjoq`）
> 关联车机：CAR-F3F243（trinket / spm8666p2_64_car，Android 13，root）
> 关联仓库：本仓库 `com.hpplay`（xcertplay）

---

## 0. 为什么做这个

现状判断一块 CH341-MFi 板子的好坏，必须：插到车上 → 装 App → 起 App → 抓 logcat → 读 I2C 扫描 → 倒推是软件问题还是硬件问题。一轮 30 分钟起步，且车机不通电就没法做。

目标是把它搬到桌面：**USB 插笔记本 → 双击一个 exe → 30 秒内浏览器里出现结论**，并且把"上车前必须通过的 MFi 准入检查"固化成一个卡口，绿灯才允许上车。

---

## 1. 技术选型

| 层 | 选型 | 理由 |
|---|---|---|
| USB 访问 | **WCH 官方 `CH341DLLA64.DLL` 为主路径**，`winusb.dll`（SetupAPI 枚举）、`libusb-1.0.dll` 为备选 | 三个后端都是纯 Go 走系统调用，无 CGO、无第三方 Go 依赖。选 WCH DLL 为主路径，是因为 CarPlayStation（同样支持这块 `project_hutacjoq` 板）就是用 `CH341OpenDevice` / `CH341WriteRead` 跑通的，且不改用户驱动；WinUSB 路径与我们在车机上用 usbfs 实测验证过的 `SET_CONFIGURATION` + bulk 流程一一对应 |
| 驱动 | **WCH 官方驱动（CH341SER）**为主，无需换驱动；备选 WinUSB（Zadig 安装）、libusbK filter | 用官方驱动可保留串口功能（COM 口照常可用），也避免 Zadig 换驱动的副作用；WinUSB/libusbK 作为需要自己实现 0xAA 流协议时的备选 |
| 语言 | **Go 1.24+**（无 CGO） | 原选 Python+PyInstaller，但 PyInstaller **无法从 macOS 交叉编译出 Windows exe**，而交付形态明确要求 exe。Go 可 `GOOS=windows GOARCH=amd64 go build` 直接交叉编译出单文件 exe，且用户机器零运行时依赖 |
| 后端 | `net/http`（REST + SSE），`127.0.0.1:8765` | 标准库自带，无框架依赖；REST 拉状态 + SSE 推热插拔事件 |
| 前端 | 单文件原生 HTML/CSS/JS（`go:embed`） | 无 npm、无构建步骤、离线可用；exe 启动自动拉起浏览器 |
| 打包 | `go build` + `-trimpath -ldflags "-s -w"` | 交付 `ch341-mfi-doctor.exe`，双击即用 |

备选路线：若要求彻底无 Python 运行时，改 **Rust + rusb + axum**（单静态 exe），协议层工作量约 1.5×，但分发最干净。

---

## 2. 目录结构

```
tools/ch341-mfi-doctor/
├── main.go                      # 入口：起 HTTP 服务 + 自动开浏览器
├── build.sh                     # go test + 交叉编译 dist/*.exe
├── go.mod                       # module ch341doctor（无第三方依赖）
├── internal/
│   ├── core/                    # 层间契约：UsbDevice/UsbHandle/UsbBackend/I2cTransport
│   ├── usb/                     # Windows 后端：WinUSB(SetupAPI+winusb.dll) + libusb-1.0.dll + 跨平台 stub
│   ├── ch341/                   # CH341 I2C stream 编解码 + 会话（claim/复位/bulk/脉冲复位）
│   ├── mfi/                     # MFi 寄存器客户端 + I2C 地址扫描器（移植自仓库 Kotlin）
│   ├── diag/                    # 五级（实为 6 级）诊断流水线 + 六条故障判定规则
│   ├── simulator/               # 开发者自测用的假设备（**不链接进生产 exe**）
│   └── server/                  # REST + SSE 服务 + 内嵌单页看板
│       └── web/index.html       # 看板页面（go:embed，零 CDN）
└── scripts/check-usb-driver.ps1 # Windows 驱动自检（列出 VID_1A86 设备与 WinUSB 接口状态）
```

协议层与仓库 Kotlin 实现一一对应，便于双向校验：

| Windows 工具 | 仓库 Kotlin |
|---|---|
| `internal/ch341/session.go` | `shared/.../Ch341UsbHost.kt` |
| `internal/ch341/stream.go` | `shared/.../Ch341I2cStreamEncoder.kt` |
| `internal/mfi/scanner.go` | `shared/.../mfi/MfiDeviceScanner.kt` |
| `internal/mfi/client.go` | `shared/.../mfi/MfiAuthenticationClient.kt` |

---

## 3. 诊断流水线（网页逐级展示）

| 级 | 名称 | 内容 | 产出 |
|---|---|---|---|
| Stage 0 | 驱动与枚举 | 设备在否、VID/PID、bcdUSB、speed、接口类/子类/协议、端点表（地址/方向/maxpkt）、驱动栈 | 描述符 JSON + 驱动 OK/缺失 |
| Stage 1 | USB 通道 | claim interface → `SET_CONFIGURATION(0→1)` → vendor `0xA1 wValue=0x6102` → bulk OUT `[0xAA,0x61,0x00]` → bulk IN 回读 | 每步 PASS/FAIL + hexdump + 耗时 |
| Stage 2 | I2C 总线 | 扫描 `0x08`~`0x77`，每地址记录 ACK / NACK / TIMEOUT | 扫描结果表 + 网格热力图 |
| Stage 3 | MFi 芯片识别 | 候选 `0x10`、`0x11`：选设备版本寄存器 `0x00`（STOP）后单独纯读 | 7-bit 地址 / 8-bit 写读地址 / device version |
| Stage 4 | MFi 协议 | protocol major、accessory list 读取 | 协议版本、配对记录数 |
| Stage 5 | CarPlay 准入 | iPhone 是否枚举（`05ac:*`）、accessory 认证状态 | 准入结论（绿/黄/红） |

每级都可展开原始字节。

---

## 4. 故障判定矩阵（把已踩的坑固化成规则）

| 现象 | 判定 | 下一步建议 |
|---|---|---|
| 设备枚举不到 | 驱动缺失 / 被其它程序独占 | 装 WCH 官方驱动（`wch` 后端）或用 Zadig 换 WinUSB；关掉占用该设备的程序（车机上另一个 `com.hpplay` 会抢同一设备） |
| bulk 全超时，且 `SET_CONFIGURATION` 返回非 0 | 复位失败 / 端点未激活 | 工具内置复位后重新 claim |
| bulk 全超时，但 `SET_CONFIGURATION` 成功 | 未复位，或复位后未重新 claim 接口 | 工具已固化"先复位再 claim、claim 失败则重开句柄" |
| 读全部立即超时（0 字节） | SDA/SCL 无上拉，或总线被拉低 | 按使用说明 4.3 量：**VCC=3.3V**、VCC→SDA≈**4.7k**、VCC→SCL≈**4.7k**、**MFi343 的 EP 对 GND ≈0Ω** |
| 只有一个地址有 ACK（`0x10` 或 `0x11`） | MFi343 的地址由芯片内部固定，**没有复位脚** | 这不是故障：只要 Stage3 读出 device version 就正常；**不要加复位上拉**（板上没有 RST 节点） |
| 全部地址 NACK（含读回全 0xFF） | 芯片不在位 / 虚焊 / 无供电 / 还在休眠 | 查 MFi343S 焊接与 VDD；桥接器对被拒地址会回 0xFF 填充，不能当成"有应答" |
| 芯片识别成功但 accessory 认证失败 | MFi 凭证问题 | 对比车机 BUILT_IN 证书与硬件认证路径 |
| Stage 1 过、Stage 2 全空 | 硬件侧 I2C 不通，软件已排除 | 直接上车意义不大，先修板子 |
| 之前在车机上判过"芯片无应答" | 那是 USB 层问题，**没验到芯片** | 车机那次 bulk 在 USB 层就超时（缺 SET_CONFIGURATION），I2C 命令根本没上总线；以桌面上的本工具结果为准 |

---

## 5. Web 看板

- **顶部状态条**：`● 正常` / `● 异常` + 一句话根因（如"USB 通道正常，I2C 总线无器件应答 → 疑似缺少 SDA/SCL 上拉或芯片无供电"）
- **左侧**：设备卡片（VID/PID、驱动、端点、插拔时间）
- **中间**：五级流水线时间线，每级可展开 hexdump
- **右侧**：I2C 扫描热力表（`0x08`~`0x77` 网格：ACK 绿 / NACK 灰 / TIMEOUT 红），鼠标悬停显示原始帧
- **底部**：实时日志流（SSE 推送插拔与传输事件）+ 按钮「重新检测」「导出报告(JSON/NDJSON)」

---

## 6. "连上 CarPlay 测试" 的边界（重要）

**能在 Windows 测的** —— CarPlay 的**准入层**：
- MFi343S coprocessor 是否在线、协议版本、accessory list
- iPhone 是否被 CP 识别、accessory 认证/配对记录
- 这是目前真正卡住车机的那一环（`mfiTarget=BUILT_IN` vs 硬件 MFi 认证）

**不能在 Windows 测的** —— CarPlay 的**数据面**（视频/音频/iAP2 通道），它需要 Android 车机端 App + 真 iPhone。

因此本工具的定位是**上车前放行卡口**：Stage 0~5 全绿才上车，省掉"到了车上才发现板子坏了"这一轮。

可选增强（P3）：把 Windows 端的 CH341 以 **TCP 网关**形式暴露给车机 App，让车机 App 通过网络操作桌面上的板子 —— 这样连完整 App 流程都能不上车验证。

---

## 7. 实施阶段

| 阶段 | 内容 | 状态 | 验收 |
|---|---|---|---|
| P0 | USB 层 + 驱动自检 + SET_CONFIGURATION/bulk 自检 + 极简页 | 已实现 | 能回答"设备通不通" |
| P1 | I2C 扫描 + 判定矩阵 + 热力图 + 报告导出 | 已实现 | 能回答"坏在哪一环" |
| P2 | MFi CP 协议 + accessory list + iPhone 准入检测 | 已实现 | 能回答"CarPlay 准入过不过" |
| P3（可选） | 网络桥：车机 App 远程使用桌面 CH341 | 待排期 | 不上车跑完整流程 |

---

## 8. 风险与依赖

1. **驱动安装需管理员权限 + 一次 Zadig 操作**：启动时自检驱动状态，缺失则弹图文引导（内嵌截图）
2. **USB 供电**：笔记本口对 MFi343S 供电可能不足，建议独立供电 USB hub
3. **Python 环境**：交付 exe 后用户零依赖；若要求源码自跑则需 Python 3.12
4. **板子接口模式**：已确认 PID `0x5523` 的接口为 `FF/01/02`、端点 `0x02` OUT / `0x82` IN、maxpkt 32，工具按此实现并允许运行时自适应

---

## 9. 交付物

- `tools/ch341-mfi-doctor/` —— 完整源码与测试
- `dist/ch341-mfi-doctor.exe` —— Windows 单文件可执行
- `docs/车机/CH341-MFi-Doctor-方案.md` —— 本方案
- `docs/车机/CH341-MFi-Doctor-使用说明.md` —— 用户操作手册（含 Zadig 引导）

---

## 10. 已确认的点（评审结论）

1. **驱动路线**：v1.2.0 起以 **WCH 官方 `CH341DLLA64.DLL` 为主路径**（不用换驱动、保留 COM 口，与 CarPlayStation 同一条路），**`winusb.dll` 与 `libusb-1.0.dll` 为备选**；`auto` 顺序 `winusb → wch → libusb`。
2. **交付形态**：**直接给 exe**（`dist/ch341-mfi-doctor-windows-amd64.exe` / `-arm64.exe`），同时保留源码与一键构建脚本 `build.sh`。
3. **是否做 P3 网络桥**：P0~P3 全部落地；网络桥把桌面上的 CH341 以 TCP 暴露给车机 App（`shared/src/main/java/com/hpplay/transport/RemoteCh341Transport.kt`）。
4. **判定逻辑对齐 CarPlayStation**：全 `0xFF` 读回判为"从器件未应答"、CP 唤醒多轮重试（8 轮 × 50 ms）、总线零应答时 200 ms 后复扫 —— 这三条来自 CarPlayStation 的 `I2cMfiSigner`，已固化进 `internal/mfi` 与 `internal/diag`。
5. **硬件测点以 3.0 板原理图为准**（不是猜的，逐网核对过）：MFi343 的引脚是 `5`=SDA、`6`=SCL、`8`=VCC、`1/4/7/EP`=GND、**`2/3`=NC（没有复位脚）**；上拉是 **4.7 kΩ（R2→SDA、R3→SCL）**，VDD 是 **3.3V**（U2 MG6226T3-33 LDO），**CH341F 的 D0~D5 未引出**。所以"D0 脉冲重锁 CP"和"补 RST 上拉"这两条在这块板上**都不成立**。详见使用说明 4.1 / 4.3。
