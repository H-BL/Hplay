# 状态条让位：CarPlay / CarLink / CarLife 的投影区域自动避让

> 原则：状态条**不画在画面上**。开了状态条，就把「通告给手机的显示尺寸」改成 `面板 − 条`，
> 视频层只占这块区域。这样既不遮挡内容，也不抢触摸。
>
> 三条协议的实现方式并不相同，其中 **CarLife 做不到让位**（见第 4 节），必须在 UI 上如实处理。

---

## 0. 统一的尺寸算术

已实现：`shared/src/main/java/com/hpplay/rail/StatusRailSpec.kt`，7 个单测通过
（`:shared:testDebugUnitTest --tests "com.hpplay.rail.*"`）。

```kotlin
StatusRailSpec(edge = RailEdge.BOTTOM, thicknessPx = 56).contentArea(1280, 480)
// = ContentArea(left=0, top=0, right=1280, bottom=424)  → 1280 × 424
```

- `thicknessPx = 0`（`StatusRailSpec.OFF`）= 现状全屏，行为不变；
- 厚度会被夹到 `面板 − 1`，配置写错也不会让手机协商出 0 像素；
- 所有协议共用这一个函数，保证三条链路的预留矩形完全一致。

---

## 1. CarPlay（AirPlay）— 可以完美让位

### 现状链路

| 环节 | 代码 |
|---|---|
| 面板尺寸 | `CarPlayHostActivity.panelSize()`（`maximumWindowMetrics` / `getRealMetrics`） |
| 通告尺寸 | `createAirPlayConfig(size)` → `AirPlayDisplayConfig(widthPixels, heightPixels)` → `/info` |
| 小窗判定 | `displaySizeForWindow()` → `isMultiWindowWindow()` → `reconcileWindowSize()` |
| 触摸 | `CarPlayTouchMapper.contacts(event, view.width, view.height)` 归一化 → `AirPlaySession.sendTouch()` 乘 `config.main.widthPixels/heightPixels` |

### 改动

1. `panelSize()` 之后先算 `area = rail.contentArea(panel.width, panel.height)`；
2. 视频层（全屏 SurfaceView 容器）的 `LayoutParams` 从 `MATCH_PARENT` 改成
   `area.width × area.height`，并按 `area.left/top` 偏移；
3. `createAirPlayConfig` 用 `area.width/area.height` 而不是面板尺寸；
4. **把多窗口判定的基线从「面板」改成「内容区」**：

```kotlin
private fun isMultiWindowWindow(size: DisplaySize): Boolean {
    val panel = panelSize() ?: return false
    val content = railSpec().contentArea(panel.width, panel.height)   // ← 新增
    return AirPlayWindowAdaptation.decide(
        panel = windowSize(DisplaySize(content.width, content.height)),
        window = windowSize(size),
        adaptive = true,
        reconnectOnResize = false,
    ).multiWindow
}
```

`reconcileWindowSize()` 里的面板基线同样要换成 content area。

> **这是最容易踩的坑**：`isMultiWindowWindow()` 拿窗口和面板比，2% 容差。底部让出 56/480 ≈ 11.7%，
> 一旦不改基线，每次尺寸更新都会被判成「画中画 / 分屏」，走 `reconcileWindowSize()` → 学习尺寸 →
> 重建会话，表现为**连接后反复重连或尺寸被写成上次的小窗值**。

### 触摸

`CarPlayTouchMapper` 归一化的分母是 **view 自身尺寸**，`sendTouch` 再乘 **通告尺寸**。
让位后 view == content area == displaySize，两者一致，**不需要改任何映射**；
让位前是 view 全屏 + display 全屏，同样一致。唯一要避免的是「view 是内容区、display 仍是面板」，
那会让触摸整体偏移。

### 重连语义

`displaySize` 变化必须重新握手（`AirPlayWindowAdaptation` 的 `reconnect=true` 路径），所以：

- 只在**连接前**或**用户主动改布局**时应用；
- 行驶中不要因为别的原因改尺寸，否则会断流。

---

## 2. CarLink（ICCOA）— 可以让位

| 环节 | 代码 |
|---|---|
| 通告尺寸 | `CarlinkHostActivity` 构造 `CarConfig(screenWidth = dm.widthPixels, screenHeight = dm.heightPixels, ...)` |
| 下发 | `CarlinkControl.buildConfig()` → `GetUCarConfigResponse.setScreenWidth/Height` |
| 视频 | `TextureView`，`MATCH_PARENT` |

### 改动

1. `screenWidth/screenHeight` 改成 `contentArea` 的宽高；
2. `TextureView` 的 `LayoutParams` 改成 `area.width × area.height` 并偏移；
3. 触摸：模块里没有转发代码，落点由 native sink 按 Surface 处理 ——
   **需要真机点一次右下角验证**（`127.0.0.1:5557`）。如果 native 用 `screenWidth` 做归一化，
   和 CarPlay 一样天然正确；如果按 Surface 尺寸归一化，因为 TextureView 已经缩到内容区，也正确。
   只有在「native 用面板尺寸、却渲染到内容区」时才会偏，那时要包一层做坐标重映射。

---

## 3. CarLife — 做不到让位（必须如实处理）

CarLife 引擎是**独立 APK**：`carlife-engine.apk` 从 assets 装成 `com.muyetuge.carlifevehicle`，
由它自己的全屏 Activity 呈现（`CarlifeEngine.install/launch`）。hplay 只是拉起它，拿不到它的窗口，
更没法把它缩小到内容区。

结论：

- 协议为 CarLife 时**不启用状态条**；
- 设置里该开关置灰，副标题写明原因（「CarLife 由独立引擎呈现，暂不支持状态条」）；
- 不要退化成「叠在上面」——那就是最初被否掉的遮挡方案。

---

## 4. 落地状态（已实现）

| # | 改动 | 位置 | 状态 |
|---|---|---|---|
| 1 | 持久化 `status_rail_edge` | `AirPlayPersistence` + `StatusRailSettings` | ✅ |
| 2 | 设置页：关闭/上/下/左/右 | `CarPlayHostActivity.buildStatusRailRows()` | ✅ |
| 3 | 状态条 View（电量含充电/档位/车速/车门/空调/媒体） | `rail/StatusRailView.kt` | ✅ |
| 4 | CarPlay 让位 + 多窗口基线 | `applyStatusRail()` / `statusContentSize()` | ✅ |
| 5 | CarLink 让位 | `CarlinkHostActivity.applyStatusRail()` | ✅ |
| 6 | CarLife 不渲染状态条 | 设计如此（外部引擎） | ✅ |

实测（模拟器 1280×480 / 1280×800，mdpi）：

- 底部条 → 日志 `Starting CarPlay controller at 1280x428`（480−52）✅
- 左侧条 → `rail: left 84 x 800, display 1196x800`，`CarPlay controller at 1196x800` ✅
- 状态条横/竖两种布局都能渲染；没有菱粉桌面时全部显示 `—` ✅
- CarPlay 会话尺寸随条厚度变化，说明**让位确实发生在协商层**，不是黑边假象 ✅
- 悬浮控件（设置齿轮 / 切换协议 / 日志 / 阶段提示）跟着内容区让位，不再被条压住：
  底条时齿轮上移，右条时齿轮左移，实测见 `design/shots/12-gear-*.png` ✅

---

## 5. 验证清单

- [ ] 关掉状态条 → CarPlay 仍是 1280×480，行为与现在完全一致（回归）
- [ ] 底部 56px → CarPlay 通告 1280×424，iPhone 按 424 排版，画面无黑边、无缩放
- [ ] 左侧 88px → 1208×480，点 CarPlay 左上角第一个图标，落点准确
- [ ] 真 PiP（小窗）仍然被识别为多窗口（基线改完后不能把 PiP 吞掉）
- [ ] CarLink 连接后点右下角，落点准确
- [ ] CarLife 下状态条开关置灰并给出原因
