# 五菱仪表主题与渲染逻辑说明（Hplay · CarPlay Ultra）

本文档描述 Hplay 在五菱车机上实现 CarPlay Ultra 仪表所需的**屏幕划分、主题协议、布局样式、DCA 分页、本地渲染、原生车况数据与稳定性逻辑**。实现代码位于 `xcertplay` 仓库：

| 模块 | 关键文件 |
| --- | --- |
| 主题目录与布局 UUID | `shared/src/main/java/com/hpplay/ultra/UltraThemeCatalog.kt` |
| uiSync 主题同步协议 | `shared/src/main/java/com/hpplay/ultra/UltraUiSync.kt` |
| vehicleState 原生车况协议 | `shared/src/main/java/com/hpplay/ultra/UltraVehicleState.kt` |
| 主题运行时 | `shared/src/main/java/com/hpplay/ultra/UltraThemeRuntime.kt` |
| 仪表画布渲染 | `shared/src/main/java/com/hpplay/cluster/ClusterHudOverlayRenderer.kt` |
| 基座车况和分页 | `common/src/main/java/com/hpplay/cluster/WulingHubPageKeyClient.kt`、`WulingHubClusterTelemetrySource.kt` |
| 采集与编码输出 | `shared/src/main/java/com/hpplay/cluster/ClusterHudCapture.kt` |
| 启动看门狗 | `shared/src/main/java/com/hpplay/cluster/UltraClusterWatchdog.kt` |
| 主界面与设置 | `common/src/main/java/com/hpplay/CarPlayHostActivity.kt` |
| 车机遥测（基座/菱粉） | `common/src/main/java/com/hpplay/cluster/WulingHubClusterTelemetrySource.kt`、`LingFansClusterTelemetrySource.kt` |

---

## 1. 双屏分工

CarPlay Ultra 主题包（asset `44C9FA31EC:985:19.0`）同时声明两块显示：

| 屏幕 | 协议 UUID | 尺寸策略 | 内容来源 |
| --- | --- | --- | --- |
| 娱乐主屏 | 面板 `Center_Display`，普通主屏视频与 HID 使用 `MAIN_UUID` | 默认按 `videoPane` 请求普通 CarPlay，视频与触摸共用等比矩形，兼容重试使用 1920×720 | iPhone 渲染；1920×1080 编码不等于内容已重排 |
| 仪表屏 | `Cluster_Display` | 物理输出 **1280×480**；主题设计画布 **1920×720** | iPhone 提供 `type 111` 地图、原生内容及主题选择；Hplay 按主题区域适配车况 |

兼容模式与原自适应实验：面板名始终为 `Center_Display` / `Cluster_Display`，仅仪表带插件。普通主屏候选例外，见启动检查。旧实验把主面板名和流 UUID 一起更换，出现 110 黑屏或 111 停流。新实验只分离主屏视频标识，`initialVideoStreams` 与主屏 HID 指向同一视频 UUID。是否重排取决于手机，需另验。

仪表投屏方式由设置项 `ClusterCastMode` 控制：

- `OFF`：不声明仪表屏。
- `MAPCAST`：经典地图投屏。声明 1280×480 面板、iPhone 推 `type 111` 导航画面、Hplay 全屏转发并在顶部叠加 HUD；**不**协商 Ultra 主题协议，需要手机支持副屏投送。
- `ULTRA`：启用 `uiSync` 和 `vehicleStateProtocol`。默认以完整布局 UUID 匹配 985 的六套场景，保留手机地图和分页。车端绘制的是适配后的五菱车况，不是 iPhone 输出的完整表盘。未协商 uiSync 时不转发普通 111，也不自动切换投屏模式。

---

## 2. 主题包布局与调色板

### 2.1 六种布局

`UltraThemeCatalog` 登记了主题包 985 中的全部 `Cluster_Display` 布局及其 `DCA_Map` 区域（Zone1）UUID：

| 布局 | 布局 UUID | 本地样式 `ClusterSceneStyle` | 说明 |
| --- | --- | --- | --- |
| Cobranded | `6C45CC47-EC01-527A-B40D-1316AA9C936F` | `COBRANDED` | 粗标签环带，品牌经典双环 |
| DigiRing | `8BC9ABB1-CB20-595E-92BF-D8F099BF3515` | `DIGI_RING` | 细刻度环 + 强调色扫弧 |
| Modular | `0D38B526-1271-575D-8A92-393A86B718F9` | `MODULAR` | 左右圆角卡片 + 横向进度条 |
| DigiBandWithTicks | `1B0484EC-1933-524D-80F8-2FC1FC7B4B2D` | `DIGI_BAND_TICKS` | 粗圆角弧带 + 外圈刻度 |
| DigiBand | `1B54747B-5609-52E0-A1DD-9CC8EF0B11BE` | `DIGI_BAND` | 粗圆角弧带，无刻度 |
| MapsMedia | `DB7C6944-5DFF-58DF-94E9-91006781FA93` | `MAPS_MEDIA` | 全屏地图（首次默认布局），无整宽底板 |

`AirPlayThemeConfig.activeComponents` 默认只向手机请求对应的 `DCA_Map`。布局以 `UltraThemeCatalog.Layout` 的完整 ID 为准，不凭 UUID 前缀猜测。没有已知布局或关闭表盘适配时，仅保留左侧安全读数和顶部警示。

### 2.2 主题切换链路

1. Hplay 在 SETUP 阶段声明 `uiSync` 与 `vehicleStateProtocol` 插件，并在 `/info` 提供对应 DataStream UUID。
2. 手机打开 `uiSync` 加密 DataStream，执行 `RESET → RESET_COMPLETE` 握手。
3. Hplay 通过 `requestLayout` 下发上次选中的布局、配色及对应的 `DCA_Map`。首次使用 MapsMedia 和 `vibrant`。
4. 用户在 iPhone 的 Ultra 主题选择器切换主题或配色时，手机会发 `START_LAYOUT_TRANSITION`（`0x03`）或 `PALETTE_CHANGE`（`0x10`）；`UltraUiSync` 回调更新 `UltraThemeRuntime.scene`。默认跟随手机已识别的完整仪表布局 UUID 和配色，保存上次选择及其对应地图组件，重绑时不强制恢复 MapsMedia。仅用户开启「固定当前仪表布局」时锁定当前选择。首次无记录以 MapsMedia 启动，`filesDir/ultra_ui.txt` 仍可覆盖启动配置。`0x06` 只接受与当前布局匹配的活动主组件，不把区域报告当成布局切换。每帧按同一份布局及配色快照渲染；本地车况叠加不等于 iPhone 原生完整表盘。
5. `sceneProvider` 一次读取同一帧的布局与配色。切布局时不沿用上一布局的默认色；只改单项配色不重置分页。切换后重绘最近的有效帧，无需重连。

### 2.3 配色

`Cluster_Display` 要求深色外观。`paletteFor()` 优先使用手机明确下发的调色板；未提供颜色且布局改变时使用 `theme.json` 的 `defaultPaletteIDs`。以下是车端采用的强调色，不代表整套苹果素材。

| 色名 | 强调色 | 说明 |
| --- | --- | --- |
| orange | `#EC5B36` | DigiBandWithTicks 默认 |
| yellow | `#EDED63` | |
| green / racinggreen | `#C0EA67` | DigiRing 默认 |
| blue | `#63D2FF` | Modular 默认 |
| midnight | `#7C88A2` | |
| red | `#F0250E` | |
| rose | `#FFBDCD` | |
| starlight | `#CFC5BD` | DigiBand 默认 |
| multicolor | `#FFC15C` + 多色渐变扫弧 | 文本/细强调用暖色高光 |
| custom / vibrant | `#FFFFFF` | Cobranded / MapsMedia 默认 |

未知色名采用中性白；再生制动能量回收时使用 `REGEN #4FD8C8`。

---

## 3. 画布与渲染流程

### 3.1 画布规格

- 物理输出：`1280×480`（由基座 `/state` 的 `screenWidth/screenHeight` 动态校正，默认 1280×480）。
- 主题设计参考画布：`1920×720`，本地渲染按 `width/1280 × height/480` 缩放（参考坐标整体 ×2/3）。
- 关键几何常量：
  - 左表盘圆心 `(220, 220)`，右表盘圆心 `(1060, 220)`
  - Zone1 DCA 卡片框 `RectF(440, 80, 840, 400)`（对应 1920×720 下 `(660, 120, 600×480)`）
  - Modular 左右卡片 `(20, 31, 420, 400)`、`(860, 31, 1260, 400)`
  - MapsMedia 底栏上沿 `y=343`（`514 × 2/3`）
  - 圆弧 135° 起、顺时针 270°；速度量程 0–220 km/h，功率量程 0–150%，红线 120%
  - 默认卡片圆角半径 37

### 3.2 数据流

```
基座 ws://127.0.0.1:10021/telemetry
  ├─ page_key → 仪表旋钮 HID → iPhone 控制动态内容区
  └─ vehicle_state.data → 最新车况快照（同基座 HTTP /state 备用）
        ├─ UltraTelemetryBus → UltraVehicleState → 手机订阅的特征
        └─ 车端表盘与必要告警，独立于 DCA
iPhone 111 → GL 合成车端读数 → WCV1 → 基座 10020
```

WS 与 HTTP 共享同一个仪表时间戳。正常流只有一个 WS 客户端；无新 WS 帧时按限频策略回读 `/state`。按 32 位时间戳处理回绕、重复和倒序，超时不重复使用旧读数。Ultra 不把菱粉驾驶数据混入基座快照；独立的 HVAC 服务和导航直投的旧备用来源不变。

### 3.3 缓存与重绘

手机视频帧与车端叠层分别刷新。只在布局、配色、安全读数或表盘可见字段变化时重绘叠层；切页不重建左右表盘。无新 111 帧时不合成替代页。调试重绘不计入解码心跳。

### 3.4 场景绘制

`drawScene()` 按布局分派；圆表显示页脚，Modular 的里程已经在卡内显示，不重复叠加。

- **Cobranded / DigiRing / DigiBand / DigiBandWithTicks**：左表盘显示车速（km/h、剩余续航+电量图标、SOC 等级弧）；右表盘显示挡位、功率百分比、功率 kW、功率圆弧（负值回收色）；再叠加页眉与页脚。
- **Modular**：左卡片显示速度大字+速度条+续航/SOC+挡位与驾驶模式；右卡片显示功率/能量信息、充电状态。
- **MapsMedia**：地图覆盖整个 1920×720。仅这一主题定义了 `BottomBar` 内的 `[[0,514],[1920,206]]` 读数区域，按 2/3 等比换算。车端仅补充透明读数、图标及局部阴影，不画整宽黑底，不裁剪地图。左侧为续航和油电量，中间为实际挡位、车速和灯语，右侧为驾驶模式、功率和里程。
- **纯电与混动区分**：`powertrain` 为 `EV` 时显示「纯电」，只展示纯电续航/SOC；为 `PHEV` 时显示「混动」及当前 `hybridLabel`（EV/HEV），并同时展示纯电续航、燃油续航与油量条。油量按基座最新 `FuelGauge` 刻度换算 `fuelBars`（pkt10[0x3A] 原始值 0..100：8..50 除以 100、51..90 除以 91、91..100 满表，0..14 低油红色），MapsMedia 混动底栏分两行（上行电池+纯电续航+SOC 条，下行油泵+燃油续航（km）+油量条），脚注显示「电量 x% · 油量 y%」；Modular 右卡、能量页同步显示燃油续航（km）与油量百分比，其余主题页脚显示「混动 HEV · 油量 y%」。

### 3.5 本地 tell-tales（图标式，无背景条）

原生 LIVI `indicators` 不含大灯/雾灯/刹车/HDC，胎温也不在 `tires` 中。因此以下项目由 Hplay 在主题顶部以紧凑图标绘制（`TellTale` 枚举，不使用整条背景）：

- READY、HV、CHARGE
- 示宽灯（MARKER）
- 近光、远光、自动远光
- 前雾灯、后雾灯
- 双闪（HAZARD）
- 刹车（BRAKE）
- HDC（`hdcState` 1–3；3 用红色，其余琥珀色）

OEM 多图标不做；本地层只画协议不支持、但基座有真实数据的项目。

### 3.6 告警

- `ULTRA` 模式只保留 **非 INFO** 的前 3 条告警，以紧凑圆角徽标（`!` + 文本）叠加在顶部，不重复显示信息条。续航告警仅在剩余续航 `< 30 km` 时触发（CRITICAL「续航低 xxkm」），不再在 30–79 km 常驻「续航偏低」提示。
- `NAVCAST` 模式显示最多 3 条告警 + 遥测条。
- `NATIVE` / `FALLBACK` 无 Hplay 叠加。

---

## 4. Apple 原生动态内容区

- 方向来自基座 `page_key`，不是 Apple 的页码。仅在 Ultra 会话启用且 uiSync 握手就绪时转发一次有效的 ±1 转动并归零。不把按键入队或网络写入当作手机已切换的证据。
- 五套中央内容区布局有独立的地图和 `adasView` 组件 ID。只有当前布局的匹配回报才更新主组件；忽略旧包、其他布局、只有 regions 的消息以及临时弹窗。仅换色保留选择；重新协商、切布局清除旧选择。若旋钮动作已入队但手机未确认，昼夜切换不强制指定旧地图。
- MapsMedia 的地图铺满整屏，不按其他布局的双页列表模拟翻页。地图和正在播放由手机提供，基座不提供歌曲或地图素材。`adasView` 需要车端画面，不能仅凭 ACC 数值合成苹果原生辅助驾驶页。
- 支持的车辆特征在协商后由手机订阅，注册时返回当前值，后续只推送已订阅的变化。燃油与电续航分别保留；PHEV 综合续航要求两值有效，EV 只使用电续航。现有行程服务没有已核实的单次行程、胎温特征，不复用总里程或其他字段冒充。
- 轮位固定为左前、右前、左后、右后。无效压力撤回并标记传感器等待；实际告警通过原生 RequestContent 请求提示。原厂告警码不是 Apple 压力状态枚举，不直接透传。车辆告警请求不能证明常驻分页可用。

## 5. 原生 vehicleState（手机原生表盘数据）

`UltraVehicleState` 向 iPhone 暴露 `vehicleStateProtocol` 附件目录，手机按 `/info` 订阅 iid 并接收 `updateNotify`。所有值仅来自新鲜遥测，未知字段保持中性初值。

### 5.1 附件清单

| iid | 名称 | 主要数据 |
| --- | --- | --- |
| 512 | climate | 菱粉桌面真实空调：开关、A/C、目标温度、风量、自动风量、内循环、自动空调 |
| 768 | vehicle resources | 内饰风格（5Seater，固定） |
| 1536 | fuel | 燃油续航 km / mi（基座 `fuelRangeKm`，0 为有效值） |
| 1792 | trip computer | 综合续航、总里程 |
| 2048 | tires | 四轮胎压 kPa、告警 |
| 2816 | electric engine | 驱动功率 kW、功率百分比、驾驶模式 |
| 3072 | cluster content | 请求手机在 Zone1 显示原生小组件（胎压/车身/充电 popover） |
| 3328 | cluster notifications | 动态内容元素 + notice 服务（3361–3368） |
| 3840 | vehicle motion | 车速 km/h / mph / 最大值、次要速度 |
| 4608 | indicators | 左右转向灯（4610/4611）、后侧接近（4613/4614）、车道保持（4616/4617） |
| 4864 | closures | 车门/尾门锁止状态 |
| 5120 | driver assistance | ACC 目标车速/状态（5122/5124） |
| 5376 | drive state | 挡位、换挡建议、驾驶模式 |
| 5632 | environmental conditions | 外部温度等 |
| 5888 | vehicle units | 显示单位/温度单位 |
| 6144 | ui control | 主/副表强调配置 |
| 6400 | high voltage battery | SOC、电池温度、纯电续航、充电口、充电功率 |
| 6656 | charging | 充电状态 |

### 5.2 写入控制

- 手机写 `climate` 特征（514/515/519/520/524/525/526/528/530）时，Hplay 将变更转发到 `LingFansClient.execute`，操作菱粉桌面真实空调。
- 温度范围 17–33 ℃；写入目标温度时同时打开 `DRIVER_TEMPERATURE_ON`（519）并写 `DRIVER_TARGET_TEMP`（520）。
- 内循环只接受布尔类型，类型非法时安全拒绝，不会默认成外循环。
- 不暴露副驾温度、除霜等菱粉桌面没有的能力，避免假数据。

### 5.3 原生弹窗（notice）

- 故障/ADAS 文本来自基座 `faultPopupText` / `adasPopupText`，ADAS 优先。
- 使用原生 temporary-content notice：`minimalRemoteNotification://`（3361–3368），设置 label / description / identifier / symbol 后打开；源文本消失时关闭。
- 与旧的全屏着色器 popover 规则相互独立。

### 5.4 原生与本地边界

| 能力 | 归属 |
| --- | --- |
| 转向灯、油/电双续航、四轮胎压、车门、驾驶辅助、空调、故障/ADAS 弹窗 | 原生 vehicleState |
| 近/远光、前后雾灯、双闪、刹车、HDC、自动远光、示宽、READY/HV/充电 | Hplay 本地 tell-tales |
| 胎温、单次行程、车道与目标信息 | 解析基座数据，未确认的 Apple 特征不模拟 |
| DCA 页面、媒体、菜单和临时内容 | 由手机管理，不叠加 Hplay 本地卡片 |
| 地图导航画面 | iPhone `type 111` |

---

## 6. 稳定性与诊断

### 6.1 Ultra 启动看门狗

`UltraClusterWatchdog` 只处理「链路活着但 Ultra 仪表没起来」的会话，与原有视频看门狗（链路死亡）分离：

- 仅自适应实验启用且「Ultra 主屏兼容回退」打开时，前台每秒检查一次。观察满 10 秒后，同时满足 uiSync 就绪、110 和 111 最近 3 秒都有解码输出且仪表采集有新帧，才认定启动通过并停止轮询，避免首帧后约 5 秒停流被漏判。
- 开启回退时，观察满 15 秒仍未通过，当前 Activity 仅重试一次原版双屏几何，期间两屏会短暂中断。按控制消息和 UDP 心跳中更新的一项判断链路；两路近期真实解码、uiSync 就绪且已识别固定主题时，控制静默不掩盖布局失败。保持 `ULTRA`，不写入 `MAPCAST`。已通过检查的会话不会因为后续静态画面反复重连。
- `f3251ea2` 实测：主屏 1920×1080 编码内仅顶部 1920×720 有 UI，仪表完整 1920×720。下轮「Ultra 主屏二次布局（实验）」默认关闭；只在自适应模式、无自定义安全区且窗口可容纳全宽主题区时，追加同 Dock 边缘的启动区。手机提出 viewAreas、完成 Ultra 双协议协商和布局同步、双路有近期输出且返回预期启动区后，每会话只请求一次主屏原全窗索引。按 CSeq 记录响应，必须另看新的有效区和解码尺寸。关闭回退仍可试验，不自动重连。2026-12-29 实车 `445a48f6`（445 项测试通过）已写入 cseq=12，未见匹配响应，约 16 秒后仍只有顶部 720 行，回退约 10 秒后双屏恢复。
- 「普通 CarPlay 主屏 + Ultra 仪表」默认开启，保留用户明确关闭的偏好。开启后优先于两项主屏实验，不追加 720 行预设。保留签名物理主面板，普通主视频使用独立插件，仪表插件不变。强制检查双协议和两路有效区，未通过时只重试一次兼容尺寸，不把仪表切到 MAPCAST。只有手机实际返回的 `viewArea` 和画面才能证明全幅，主机声明不等于手机接受。
- 读取 110 的 VideoConfig 包头，分别记录编码尺寸和手机报告的有效区。当目标窗口与 8:3 主题等比适配后相差至少 16 像素，若手机仍返回整帧、全宽顶部或居中的 8:3 主题区（含同比缩小），启动不判通过；缺少有效区时只检查真实解码尺寸，不以请求尺寸代替。满 15 秒仍如此时按兼容设置回退。忽略缺失、非整数、非有限或越界字段，绝不据此裁切。手机报告全幅仍可能有内嵌黑带，需要真机目视确认。握手未进入活动会话时不触发这一保护。
- 仅仪表出流、110 仅完成 SETUP 或新 Surface 尚无 110 解码输出时，主屏保持等待界面。分屏失焦不等于不可见；窗口隐藏时暂停未完成的启动检查。固定画布只改变显示矩形，窗口变化不必重建双流。实验模式下，已有双流且主屏比例匹配时，缩小为等比悬浮窗、再恢复到原协商窗口以内，复用两路流；比例变化或超出原协商窗口仍重新协商。两路解码器的尺寸兜底分别来自 110 和 111 声明；实际解码仍按视频参数集。

### 6.2 心跳与空闲区分

- AirPlay 低功耗 UDP 保活（约 5 秒）收到数据时更新 `lastKeepAliveNs`，通过 `keepAliveIdleMillis()` 暴露。
- 会话控制入站空闲由 `inboundIdleMillis()` 单独统计；看门狗优先使用保活空闲，避免把正常的心跳/静态画面误判为断链。

### 6.3 诊断面板

设置页诊断对话框展示：

- 主屏/仪表声明与当前模式
- 真实解码帧计数、最近帧时间
- `uiSync` 状态（ready、layout、palette）
- `vehicleState` 订阅/推送概要
- `phoneComponent`、`awaitingPage` 与 `subscribedIds`；打开设置前保留最近的组件及订阅编号
- `inboundIdleMs` 与 `keepAliveIdleMs`
- 最近一次 Ultra 自动回退原因

---

## 7. 配置入口

- 设置 → 五菱仪表投屏方式：`关闭 / 地图投屏（MAPCAST） / CarPlay Ultra（ULTRA）`。
- 设置 → 显示与视频 → 普通 CarPlay 主屏 + Ultra 仪表：默认开启，覆盖主屏自适应和二次布局实验。固定当前仪表布局：默认关闭。
- 设置 → 显示与视频 → 跟随 Ultra 主题适配车况：默认开启。Apple 原生动态内容区：没有本地分页或排序开关。
- 设置 → Ultra 诊断：查看上述诊断信息。

相关测试：`WulingHubDcaStreamTest`、`UltraProtocolTest`、`UltraClusterWatchdogTest`、`WulingHubClusterTelemetryTest`、`LingFansClusterTelemetryTest`，以及 `:shared:testDebugUnitTest` / `:common:testDebugUnitTest` 与 `:automotive:assembleDebug`。

---

## 8. 已知边界

1. 985 的主组件列表不等同于手机可选页面清单。可用页面、排序和实际出图需连接 iPhone 确认。
2. 本地表盘样式按主题布局 UUID 映射并跟随 iPhone 主题/配色切换，但不等于逐像素复刻主题包签名场景（手机无法单独合成表盘）。
3. 本地 tell-tales、弹窗、空调等原生交互仍需真机 iPhone 验收；当前仅完成单测与构建验证。
4. 只有 MapsMedia 在地图下部叠透明读数，其他布局不使用该底部信息区。手机视频自带的黑色不裁切、不拉伸。
5. 菱粉桌面空调状态必须新鲜且非模拟数据，否则不推送、不显示，避免假数据。
