# FRP 远程连接车机 · 完整操作手册

> 车机：`AEFWF664DS4BI12456`（3e521b）· Android 9 userdebug
> 服务器：`101.43.92.212`
> 更新：2026-11-04

---

## 一、这套系统是什么

```
车机端 App (com.hbl.adbtunnel)          云服务器 101.43.92.212         你的 Mac
┌──────────────────────┐   7000/tcp  ┌────────────────────┐        ┌──────────────┐
│ ADB调试隧道 v1.1     │ ──────────▶ │ frps v0.71.1       │        │ adb connect  │
│ 内置 frpc + 配置     │  TLS+token  │ 端口池 6000-6100   │ ◀───── │ 101.43.92.212│
│ 转发车机 adb:5555    │             │ Dashboard :7500    │  6000+ │  :6002       │
└──────────────────────┘             └────────────────────┘        └──────────────┘
```

**本质**：车机 App 把本机 adb 端口（5555）通过 frp 隧道映射到服务器公网端口，Mac 上对该端口 `adb connect` 即可像插了数据线一样调试。

---

## 二、快速开始（3 步连上车）

### 第 1 步：车机端确认 App 在线

```bash
# 车机上必须有 com.hbl.adbtunnel 在运行
adb shell "ps -A | grep adbtunnel"
# 预期：u0_a64  7010  379  ... com.hbl.adbtunnel
```

如果没在跑：
- 车机桌面上点 **「ADB调试隧道」** 图标
- 或在设置里允许自启动

### 第 2 步：Mac 端查看在线车辆

```bash
cd ~/FRP/mac
./adb-tunnel.sh list
```

输出示例：
```
------------------------------------------------------------
  CAR-095C4C      ->  101.43.92.212:6000
  CAR-685B01      ->  101.43.92.212:6001
------------------------------------------------------------
```

**「设备识别码」** 每台车唯一（如 `CAR-095C4C`），重装/重启不变。

### 第 3 步：连接

```bash
# 方式 A：一键连接所有在线车辆
./adb-tunnel.sh connect

# 方式 B：手动连指定端口
adb connect 101.43.92.212:6002

# 验证
adb devices
# 预期：101.43.92.212:6002   device
```

---

## 三、常用命令

### 3.1 Mac 端脚本（`~/FRP/mac/adb-tunnel.sh`）

| 命令 | 作用 |
|---|---|
| `./adb-tunnel.sh list` | 列出在线车辆（识别码 + 端口）|
| `./adb-tunnel.sh connect` | 一键连接所有在线车辆 |
| `./adb-tunnel.sh devices` | 查看已连接的 adb 设备 |
| `./adb-tunnel.sh disconnect` | 断开所有连接 |
| `./adb-tunnel.sh panel` | 打开中文面板（SSH 隧道 + 浏览器）|
| `./adb-tunnel.sh run <识别码> <adb命令>` | **直接对某台车执行 adb 命令** |

### 3.2 按识别码操作（推荐，多车在线时不会搞错）

```bash
# 支持全码 / 去 CAR- 前缀 / 大小写不敏感
./adb-tunnel.sh run CAR-095C4C shell getprop ro.product.model
./adb-tunnel.sh run 095c4c exec-out screencap -p > car.png
./adb-tunnel.sh run CAR-095C4C install app.apk
./adb-tunnel.sh run CAR-095C4C logcat -d | grep -i carplay
```

### 3.3 手动连接（脚本不可用时）

```bash
ADB=$HOME/Library/Android/sdk/platform-tools/adb

# 连接
$ADB connect 101.43.92.212:6002

# 断开重连（掉线恢复）
$ADB disconnect 101.43.92.212:6002; sleep 1; $ADB connect 101.43.92.212:6002

# 确认
$ADB devices
```

---

## 四、服务器配置（已在运行）

| 项目 | 值 |
|---|---|
| 服务器 | `101.43.92.212`（Ubuntu 22.04）|
| 部署目录 | `/opt/frp` |
| 镜像 | `fatedier/frps:v0.71.1` |
| 控制端口 | `7000/tcp` |
| **远程端口池** | **`6000-6100/tcp`**（每台设备占 1 个）|
| 官方面板 | `http://127.0.0.1:7500`（仅服务器本机）`admin` / `vj5gOIhFRc7YbdD2` |
| 中文面板 | 服务器 `7501`（systemd `frp-cn-panel`）|
| 认证 token | `686a670653a7bf474b16ef372e8ef982b00d0b550f54c05c` |
| 传输 | 强制 TLS + tcpMux |

### 4.1 运维命令（在服务器上）

```bash
cd /opt/frp
sudo docker compose ps            # 查看状态
sudo docker compose logs -f       # 看日志
sudo docker compose restart       # 重启
sudo docker compose down && sudo docker compose up -d   # 重载配置
```

### 4.2 腾讯云安全组（**最容易漏的一步**）

服务器本机 ufw 已放行，但**腾讯云安全组是独立防火墙**，必须单独放行：

| 端口 | 用途 | 必须 |
|---|---|---|
| `TCP:7000` | 车机客户端连接 | ✅ **必须** |
| `TCP:6000-6100` | adb 远程端口 | ✅ **必须** |
| `TCP:7500` | 管理面板 | ⚠️ 可选（建议只放你 IP）|

**判断方法**：
```bash
nc -vz 101.43.92.212 7000
# 超时 = 安全组没放行
```

---

## 五、排障

### 5.1 `adb: device offline`

**最常见**。按顺序试：

```bash
# ① 断开重连
adb disconnect 101.43.92.212:6002; sleep 1; adb connect 101.43.92.212:6002

# ② 循环重试（掉线时自动重连）
for i in $(seq 1 8); do
  adb connect 101.43.92.212:6002 >/dev/null 2>&1; sleep 3
  adb -s 101.43.92.212:6002 shell "echo ALIVE" 2>&1 | grep -q ALIVE && { echo "OK"; break; }
  adb disconnect 101.43.92.212:6002 >/dev/null 2>&1; sleep 4
done

# ③ 重启本地 adb
adb kill-server; adb start-server; adb connect 101.43.92.212:6002
```

### 5.2 `list` 显示车机不在线

| 检查 | 命令 |
|---|---|
| 车机 App 在跑吗 | `adb shell "ps -A \| grep adbtunnel"`（如果能连上）|
| 车机有网吗 | 看车机屏幕顶部有没有 4G 图标 |
| 服务器 frps 活着吗 | `ssh ubuntu@101.43.92.212 "cd /opt/frp && sudo docker compose ps"` |
| 7000 端口通吗 | `nc -vz 101.43.92.212 7000` |

### 5.3 车机整体断网（frp `no route to host`）

**这不是隧道问题，是车机网络层断了。**

原因：车机 frp 客户端要联网才能连服务器。常见诱因：
- TBOX LTE 拨号失败
- USB 总线异常（插 iPhone 后 xHCI 热重置会带走 LTE 模块）
- 车机休眠

**恢复**：
1. **熄火断电 30 秒以上再上电**
2. 等 **2-3 分钟**让 LTE 重新拨号
3. 车机 App 会自动重连

### 5.4 `ssh: connect to host 101.43.92.212` 失败

`list` 依赖 SSH 读面板 API。如果 SSH 不通：

```bash
# 测试 SSH
ssh ubuntu@101.43.92.212 "echo OK"

# 不行就用兜底模式（本地扫端口，慢但能用）
FRP_NO_SSH=1 ./adb-tunnel.sh list
```

### 5.5 能连上但命令很慢

frp 走公网，带宽有限（实测 ~0.3 MB/s）：

```bash
# 大文件先拷到车机 tmp 再拉（避免超时）
adb shell "cp /system/priv-app/X/X.apk /data/local/tmp/"
adb pull /data/local/tmp/X.apk ./X.apk

# 大文件用后台任务
adb pull /data/local/tmp/X.apk ./X.apk &
```

---

## 六、车机侧配置

### 6.1 App 信息

| 项 | 值 |
|---|---|
| 包名 | `com.hbl.adbtunnel` |
| 中文名 | ADB调试隧道 |
| 版本 | v1.1（versionCode=2）|
| 本地安装包 | `~/FRP/dist/ADB调试隧道-v1.1.apk`（10.6 MB）|
| 源码 | `~/FRP/android-app/` |

### 6.2 App 内的配置

App 内置了以下配置（无需手动填）：

```toml
serverAddr = "101.43.92.212"
serverPort = 7000
auth.token = "686a670653a7bf474b16ef372e8ef982b00d0b550f54c05c"
transport.tls.enable = true
```

### 6.3 安装/更新

```bash
# 安装
adb install -r ~/FRP/dist/ADB调试隧道-v1.1.apk

# 或推到车机再装
adb push ~/FRP/dist/ADB调试隧道-v1.1.apk /data/local/tmp/
adb shell "pm install -r /data/local/tmp/ADB调试隧道-v1.1.apk"
```

### 6.4 保证续航（防被系统杀）

```bash
# 加入电池优化白名单
adb shell "dumpsys deviceidle whitelist +com.hbl.adbtunnel"

# 允许自启动（如果有强制停止）
adb shell "am set-standby-bucket com.hbl.adbtunnel active"
```

---

## 七、这台车（3e521b）的专属记录

| 项 | 值 |
|---|---|
| **车机序列号** | `AEFWF664DS4BI12456` |
| **VIN** | `LK6AEAH9XRB409096` |
| **常用连接地址** | `101.43.92.212:6002` |
| **Android** | 9 / `spm8666p2_64_car` / userdebug / test-keys |
| **SELinux** | Permissive |
| **adbd 身份** | uid=0（`u:r:su:s0`）|
| **Magisk** | 30.7 |

### 7.1 已知问题

| 问题 | 现象 | 处理 |
|---|---|---|
| **插 iPhone 后断网** | frp 掉线、adb 掉线 | 原因是 xHCI 热重置带走 LTE 模块。**熄火断电 30 秒**恢复 |
| **隧道频繁 offline** | `adb devices` 显示 offline | 循环重连脚本（见 5.1）|
| **大文件拉取超时** | `adb pull` 卡住 | 先拷 `/data/local/tmp`，后台拉 |

### 7.2 快速恢复脚本

```bash
#!/bin/bash
# 保存为 ~/reconnect-3e521b.sh
ADB=$HOME/Library/Android/sdk/platform-tools/adb
DEV=101.43.92.212:6002

for i in $(seq 1 10); do
  $ADB connect $DEV >/dev/null 2>&1
  sleep 3
  R=$($ADB -s $DEV shell "echo ALIVE" 2>&1)
  if echo "$R" | grep -q ALIVE; then
    echo "✅ 已连接 (第 ${i} 次尝试)"
    $ADB devices
    exit 0
  fi
  $ADB disconnect $DEV >/dev/null 2>&1
  sleep 4
done

echo "❌ 连接失败"
echo "排查："
echo "  1. 车机是否熄火？→ 打火后等 2-3 分钟"
echo "  2. App 是否在跑？→ 车机上点开「ADB调试隧道」"
echo "  3. 7000 端口通吗？→ nc -vz 101.43.92.212 7000"
exit 1
```

---

## 八、原理速查

### 8.1 为什么是 6002 这个端口

frps 的 `allowPorts` 限定 `6000-6100`，每台设备连上来时自动分配一个空闲端口（`maxPortsPerClient = 5`）。

**端口不固定** —— 车机重启后会重新分配。所以：
- **用识别码**（`./adb-tunnel.sh list` 看当前端口）
- **不要硬编码端口**

### 8.2 设备识别码怎么来的

App 首次启动时生成，格式 `CAR-XXXXXX`，存在 App 私有目录，重装/重启不变。

frps 面板里的代理名 = 识别码，Mac 端 `list` 从这里解析。

### 8.3 为什么用 TLS + tcpMux

- **TLS**：公网传输不明文（`transport.tls.force = true`）
- **tcpMux**：多路复用，减少握手开销
- **token**：防未授权客户端连入

---

## 九、参考文件位置

| 文件 | 路径 |
|---|---|
| 完整部署文档 | `~/FRP/docs/README.md` |
| 交付清单 | `~/FRP/docs/交付清单.md` |
| 用户安装说明 | `~/FRP/docs/用户安装说明.md` |
| Mac 控制脚本 | `~/FRP/mac/adb-tunnel.sh` |
| 服务端配置 | `~/FRP/frps/frps.toml` |
| Mac 端配置 | `~/FRP/mac/frpc.toml` |
| Android 源码 | `~/FRP/android-app/` |
| APK 产物 | `~/FRP/dist/ADB调试隧道-v1.1.apk` |
| 签名证书 | `~/FRP/keystore/adbtunnel.jks`（密码 `adbtunnel2026`）|

---

## 十、一页速查

```bash
# ========== 连接 ==========
cd ~/FRP/mac && ./adb-tunnel.sh list        # 看在线车
./adb-tunnel.sh connect                      # 一键连
adb connect 101.43.92.212:6002               # 手动连
adb devices                                  # 确认

# ========== 操作 ==========
./adb-tunnel.sh run CAR-095C4C shell "echo hi"
adb -s 101.43.92.212:6002 shell "getprop ro.product.model"

# ========== 掉线恢复 ==========
for i in $(seq 1 8); do adb connect 101.43.92.212:6002 >/dev/null 2>&1; sleep 3; \
  adb -s 101.43.92.212:6002 shell "echo ALIVE" 2>&1 | grep -q ALIVE && break; \
  adb disconnect 101.43.92.212:6002 >/dev/null 2>&1; sleep 4; done

# ========== 车机不在线 ==========
# 1. 车机上点开「ADB调试隧道」
# 2. 熄火断电 30 秒再上电，等 2-3 分钟
# 3. nc -vz 101.43.92.212 7000

# ========== 服务器 ==========
ssh ubuntu@101.43.92.212 "cd /opt/frp && sudo docker compose ps"
```
