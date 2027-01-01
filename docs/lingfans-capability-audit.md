# 菱粉共创接口 · 本车实测能力清单

> 采集时间 2026-10-31 14:xx · 车机 CAR-3E521B（spm8666p2_64_car，Android 9 · V4.1.39）· 桌面 3.4.0test4
> 方法：`readData` 取全部 121 项 + 对每个控制发一条中性参数 `executeControl` 并查 `getControlResult`

## 1. 数据（121 项）

| 结果 | 数量 |
|---|---|
| ok | 51 |
| unverified | 27 |
| no_data | 41 |
| stale | 2 |

### 可用（ok）

- **电池**：`battery.soc` 94.5%、`battery.capacity`、`battery.lowVoltage` 13.2V
- **车况**：`vehicle.gear`10 / `vehicle.gearName`P / `vehicle.parking`true / `vehicle.speed`0 / `vehicle.ready`false / `vehicle.remainingRange`0（raw）
- **行程**：trip 距离 1.73km、能耗 0.2kWh、时长 600s、峰值功率 33.8kW、峰值车速 58.85km/h；daily 22.98km / 3.9kWh / 3.27h / 52.6kW / 84.2km/h
- **音频**：`volume.media/navigation/voice/tts/system` = 6/13/12/15/10
- **屏幕**：`display.nightMode` false、`display.screenBrightness` 77/255
- **系统**：CPU 40%、8 核、2.2GHz；内存 5.9GB（用 3.2GB）；存储 22.3GB（用 12.7GB）；温度 55.9℃；运行 6.8h
- **设备**：型号 / 系统版本 / IP 10.0.0.66
- **网络**：WiFi true、蓝牙 true、蓝牙支持 true、热点 false
- **定位**：34.99, 118.47，精度 0.8m，provider gps
- **应用**：`app.launchablePackages` 28 个
- **空调（仅两项）**：`hvac.frontDefrost` false、`hvac.rearDefrost` false

### 不可用

| 域 | 状态 | 说明 |
|---|---|---|
| hvac.* 其余 7 项 | unverified | 温度/电源/AC/AUTO/风速/循环/风向全 null |
| seat.* 6 项 | unverified | 值为 0 但未确认，不能当“关”用 |
| body.* 9 项 | no_data | 车门/车窗/门锁无快照 |
| light.* 5 项 | no_data | 灯光原始值不可用 |
| media.* 6 项 | no_data | 当前无媒体会话 |
| tire.* 4 项 | no_data | 胎压不可用 |
| scene.* 6 项 | no_data | 场景模式无数据 |
| charging.* | stale/unverified | `state` stale 0，`active`/`stateName`/`remaining` 全未确认 |
| battery.power/voltage/current/availableEnergy | unverified | 功率/电压/电流无回传 |
| vehicle.odometer / seatBelt | unverified | 里程/安全带无回传 |
| drive.* 4 项 | unverified | 驾驶模式无回传 |

## 2. 控制（26 项）

已实测（中性参数）：

| 结果 | capabilityId |
|---|---|
| SENT | ui.toast、hvac.power.set、hvac.ac.set、hvac.fanSpeed.set、hvac.temperature.set、hvac.recirculation.set、seat.heat.set、seat.vent.set、drive.mode.set、volume.set、display.brightness.set |
| REJECTED | media.playback.set（无活跃会话）、screen.wake（当前没有熄屏） |
| UNSUPPORTED | light.fog.set（当前车型没有该控制能力） |

未实测（会改车/有前置条件）：body.tailgate.set、body.rearDoor.unlock、scene.mode.set、app.launch、wifi.set、bluetooth.set、display.nightMode.set、screen.blackout、hvac.auto.enable、hvac.fanDirection.set、hvac.frontDefrost.set、hvac.rearDefrost.set。

## 3. 结论

- 能可靠展示：电量、档位、车速、行程统计、音量、亮度、夜间模式、系统资源、网络、定位、应用列表。
- 能被受理的写操作：空调 5 项、座椅加热/通风、驾驶模式、音量、亮度、桌面提示。
- **写操作没有回读**：被受理后 `getControlResult` 只到 `SENT`，`vehicleExecutionConfirmed=false`，数据域仍是 unverified，所以 UI 必须用乐观状态。
- 明确不可用：雾灯控制（UNSUPPORTED）、媒体控制（需要会话）、场景模式/胎压/灯光/车门（no_data）、充电状态（不可靠）。
