# hplay 如何检测菱粉桌面（并在检测到之后才启用状态条）

> 结论：**包名/Provider 只是便宜的预筛，唯一可信的启用依据是 `getApiInfo` 的跨进程握手结果。**
> 检测是一个四层阶梯，最后一层返回 `READY` 才允许出现「状态条」开关。
>
> 相关接口文档：`菱粉接口/lingfans-cocreate-api.md`（v1，121 数据 / 26 控制）。

---

## 1. 为什么不能只靠一层

| 层 | 能证明什么 | 单独用会错在哪 |
|---|---|---|
| 包名 `getPackageInfo` | 装没装 | 装了但桌面版本太老，没有共创 Provider；或者被禁用 |
| `resolveContentProvider` | 有没有这个 authority | 返回了也不代表能调：Provider 可能 `exported=false`、可能进程已死 |
| `ContentResolver.call` 抛异常 | 调用链路断 | 一次失败可能是桌面正在冷启动，不能就此永久关闭功能 |
| `getApiInfo` 返回 `runtime` | **接口真的活着、版本对、车机就绪** | —— 这才是开关的唯一依据 |

Android 11+ 还有个前置条件：**包可见性**。不声明 `<queries>`，`getPackageInfo` 和
`resolveContentProvider` 都会返回"不存在"，看起来像没装。这是最容易踩的坑。

---

## 2. 检测阶梯

```
L0  manifest 声明 <queries>            ← 不声明，下面三层全部误判为"没装"
L1  getPackageInfo(pkg)                安装存在
L2  resolveContentProvider(authority)  Provider 存在 + exported + enabled
L3  call("getApiInfo")                 返回 ok + apiVersion + runtime  ← 唯一启用依据
```

### 2.1 manifest（automotive / mobile 两个模块都要）

```xml
<queries>
    <!-- 按包名声明：该包的所有组件都对 hplay 可见，不依赖 authority 拼写 -->
    <package android:name="com.zzh.launcher50s.alpha" />
    <package android:name="com.zzh.launcher50s" />
    <!-- 再按 authority 兜一层，桌面换 applicationId 时仍能命中 -->
    <provider android:authorities="com.zzh.launcher50s.alpha.cocreate" />
</queries>
```

`<provider>` 是 authority 精确匹配，所以**换皮桌面（其他车型定制、debug 变体）要追加条目**；
实在不确定时，给设置页留一个「高级 · 手工填写 authority」入口，比申请 `QUERY_ALL_PACKAGES` 干净。

### 2.2 状态机

```kotlin
sealed interface State {
    data object NotDetected : State                       // 未安装 / 不可见
    data object NoProvider : State                        // 装了，但没提供 cocreate（桌面版本旧）
    data object ProviderDisabled : State                  // Provider 被禁用或未导出
    data object BackendMissing : State                    // call 抛异常 / 返回 null / 超时
    data class Outdated(val apiVersion: Int) : State      // apiVersion < 1
    data class NotReady(val runtime: String) : State      // NOT_READY / UNSUPPORTED / RECOVERY
    data class Ready(val authority: String, val apiVersion: Int,
                     val runtime: String, val desktopVersion: String?) : State
}
```

只有 `Ready` 让开关可点。其余状态在设置行里给出**具体原因**，不是一句"不可用"：

| 状态 | 设置行副标题 | 开关 |
|---|---|---|
| `NotDetected` | 未检测到菱粉桌面（或本机不可见） | 禁用 |
| `NoProvider` | 桌面已安装，但版本不支持共创接口 | 禁用 |
| `ProviderDisabled` | 共创服务被系统禁用 | 禁用 |
| `BackendMissing` | 桌面接口无响应，请稍后重试 | 禁用 + 「重新检测」 |
| `Outdated(v)` | 接口版本 v$apiVersion，需要 v1 及以上 | 禁用 |
| `NotReady(runtime)` | 桌面未就绪（NOT_READY），车辆服务启动后再试 | 禁用 |
| `Ready` | 已连接菱粉桌面 · v1 · 车型 XX | **可点** |

---

## 3. 实现

已落在 `shared/src/main/java/com/hpplay/lingfans/LingFansPresence.kt`（`:shared:compileDebugKotlin` 通过）。

| 成员 | 用途 |
|---|---|
| `probe(context, useCache)` | 阻塞探测，返回 `State`；内部 800ms 超时 + 60s 缓存。**只在后台线程调** |
| `cached(now)` | 主线程安全的读缓存；设置页 `onResume` 先看它，避免每次进页面都跨进程 |
| `invalidate()` / `onPackageChanged(pkg)` | 清缓存；配合 `observePackages(context)` 在装/卸/升级时即时失效 |
| `CANDIDATES` | 已知`包名 + authority`。换皮桌面（其他车型定制、debug 变体）在这里追加 |

实现里几个刻意的选择：

- **`ok=false` 不当作失败结论**，只说明"这个候选不是我们要的接口"，继续试下一个候选；
- **`runtime` 解析不到时按 `READY` 处理**——握手成功本身已经证明接口活着，字段名以桌面实际返回为准；
- **超时不等永久禁用**：`BackendMissing` 只是"这轮没答上来"，退避后重试；
- `ContentResolver.call` 不可中断，超时后可能留下一个卡住的 daemon 线程——这是保证调用方不被拖死的代价。

## 4. 接到设置页

`buildDisplayCategory()` 里加一行，用现成的 `SettingsRows.switch(...)`：

```kotlin
private var railState: LingFansPresence.State = LingFansPresence.State.NotDetected

rows.switch(
    labelText = getString(R.string.settings_status_rail),
    // 未就绪时把原因写进副标题，别让开关"灰着不说话"
    description = when (val s = railState) {
        is LingFansPresence.State.Ready -> getString(R.string.settings_status_rail_ready, s.desktopVersion ?: "v1")
        LingFansPresence.State.NotDetected -> getString(R.string.settings_status_rail_no_desktop)
        LingFansPresence.State.NoProvider -> getString(R.string.settings_status_rail_old_desktop)
        LingFansPresence.State.ProviderDisabled -> getString(R.string.settings_status_rail_disabled)
        LingFansPresence.State.BackendMissing -> getString(R.string.settings_status_rail_no_response)
        is LingFansPresence.State.Outdated -> getString(R.string.settings_status_rail_outdated, s.apiVersion)
        is LingFansPresence.State.NotReady -> getString(R.string.settings_status_rail_not_ready, s.runtime)
    },
    checked = statusRailEnabled,
    enabled = railState.available,
    onChange = { on -> statusRailEnabled = on; markSettingsDirty() },
)
```

刷新时机（全部在后台，主线程只做 UI）：

```kotlin
override fun onResume() {
    super.onResume()
    refreshLingFansPresence()
}

private fun refreshLingFansPresence() {
    val cached = LingFansPresence.cached()
    if (cached != null) { applyPresence(cached); return }
    Thread {
        val state = LingFansPresence.probe(this, useCache = false)
        runOnUiThread { applyPresence(state) }
    }.start()
}

private fun applyPresence(state: LingFansPresence.State) {
    if (state == railState) return
    railState = state
    if (menuOpen) rebuildSettings()          // 只重建设置页，不碰正在跑的投屏会话
}
```

---

## 5. 和 `displaySize` 的先后顺序（最容易出错的地方）

状态条要占 56 / 88px，意味着 **CarPlay 的 `displaySize` 必须在握手前就确定**：

```
probe（≤ 300ms 预算）
   ├─ Ready 且用户开了状态条 → displaySize = 面板 - 条厚
   └─ 其它 / 超时            → displaySize = 全屏，不启用状态条
```

所以：

- 探测**在 `/info` 握手之前**跑，且必须有硬超时；宁可这轮不上状态条，也不能拖慢连接。
- 行驶中不允许因为一次探测失败就改尺寸（会触发 reconnect 断流）——`AirPlayWindowAdaptation` 的
  `reconnect=true` 只有用户主动在设置里改布局时才走。
- 会话中途桌面被杀了：**保持当前布局**，状态条显示缓存值 + `stale`，控制按钮全部禁用（`executeControl` 会
  `REJECTED`），等下一个 `onResume`/60s 后再探，恢复则自动继续。掉线不该把画面推倒重来。

---

## 6. 缓存、退避与误判防护

| 场景 | 行为 |
|---|---|
| 设置页反复进出 | 60s 缓存，命中直接用 |
| 连续 3 次 `BackendMissing` | 退避到 5 分钟，避免每次刷新都等 800ms 超时 |
| 装/卸/升级 | 包监听即时 `invalidate()` |
| 桌面冷启动中 | `NotReady(NOT_READY)`：开关禁用但保留上次选择；文档明确说冷启动期调用不会拉起车辆仓库，所以别去"唤醒"它 |
| 状态条曾启用、后来检测不到 | 视觉继续显示（读上次快照），但把控制项灰掉；不自动改回全屏布局 |

---

## 7. 真机验证（127.0.0.1:5557）

```bash
# 1) 桌面上是否有这个 authority
adb -s 127.0.0.1:5557 shell dumpsys package com.zzh.launcher50s.alpha | grep -i cocreate

# 2) 直接跨进程调一次（不经过 hplay），确认接口活着、版本对
adb -s 127.0.0.1:5557 shell content call \
  --uri content://com.zzh.launcher50s.alpha.cocreate \
  --method getApiInfo

# 3) 看 hplay 的探测结论（LingFansPresence 每次 probe 打一行日志）
adb -s 127.0.0.1:5557 logcat -s lingfans-probe
```

第 2 步能在 hplay 之外调通，说明剩下的只是包可见性/时序问题；第 2 步就失败，则是桌面本身没提供接口，
hplay 做什么都没用——这正是要把 `BackendMissing` 和 `NoProvider` 分开报给用户的原因。

---

## 8. 命名冲突提醒

`common/.../CarPlayDock.kt` 里的 `CarPlayDock` 指的是 **iPhone 侧 Dock 停靠边**（`dockEdge`），
和这里的「状态条」不是一回事。实现时用 `StatusRail*` 命名，别复用 `Dock`。
