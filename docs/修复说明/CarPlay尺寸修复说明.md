# CarPlay「大/中/小 + 底部滑块」失效 → 已修复（画面缩放 + 图标大小 双效）

## 一、为什么会「完全失效」（根因）
我在 **2026-10-19** 把「投屏画面缩放」这个功能误删了。
`project-memory/2026-10-19.md` 记录：*"彻底移除错误的 Matrix 本地缩放(applyCarPlayRenderScale)，恢复改上报物理mm→关闭设置重新握手生效的老逻辑"*。

删掉之后，大/中/小 和底部滑块只剩一条通路：

```
widthPhysicalMm + sizePercent → scalePhysicalSizeMm() → /info 的 widthPhysical/heightPhysical
```

它只改**图标/文字密度**（面板报得越大、图标越小），而且要**重连**才生效，肉眼几乎看不出变化 —— 于是表现为"大中小和滑块完全失效"。

其实这两件事本来是分开的：
1. **投屏后画面缩放** = 对 `videoView`(TextureView) 做本地 `Matrix` 缩放 → 拖滑块/切预设**当场**放大缩小整幅画面。
2. **CarPlay 图标大小** = 改上报物理毫米 → 重连后调图标/文字疏密。

## 二、本次修复（按你的确认：双效 + 即时预览）
- 新增 `shared/.../airplay/CarPlayRenderScale.kt`：
  `factor = presetFactor(大0.86 / 中1.0 / 小1.12) × sizePercent/100`，clamp 到 `0.3–1.6`。
- `CarPlayHostActivity.applyCarPlayRenderScale()`：用 `Matrix.setScale` 以画面中心缩放 `videoView`。
  - 拖动滑块、切换大/中/小时**即时调用** → 立即预览。
  - 新 Surface 建立时（重连后）**自动重放**，保持缩放。
  - 物理毫米通路**照旧并存** → 重连后同时调图标大小（双效）。
- **修掉旧的触摸错位 bug**：`CarPlayTouchMapper.contacts(..., contentScale)` 按中心枢轴反算坐标，缩放后点击不再偏移。
- 预览区新增「画面缩放 x.xx（即时）」，设置项提示文案中英双语更新。
- 新增单测 `CarPlayRenderScaleTest`（预设/百分比/组合/clamp 全覆盖）。

## 三、验证结果
| 场景 | 结果 |
|---|---|
| 模拟器 中@160% | 日志 `Picture scale 1.60x` ✔ |
| 模拟器 大@160% | 日志 `Picture scale 1.38x`（=0.86×1.6）✔ |
| 真车机 大(250)+160% | 日志 `Picture scale 1.38x` ✔ |
| 真车机 中@100% | 日志 `Picture scale 1.00x` ✔ |
| 拖动/切换 | 无崩溃，逐次触发缩放日志 ✔ |
| 质量门 | `:shared:testDebugUnitTest` + `:common:lintDebug` + `:mobile:lintDebug` 全绿 ✔ |

产物：`mobile/build/outputs/apk/debug/Hplay-1.9.4-debug.apk`（已装到模拟器 emulator-5554 与真车机 127.0.0.1:5557）。

## 四、说明 / 待你确认
- 车机目前**没有接 iPhone**，所以我只能证明「缩放系数在真机正确生效、物理mm正确上报」，**无法目视实时画面**。等你接上 iPhone 播一次 CarPlay，拖动滑块应能当场看到整幅画面放大/缩小。
- 缩放映射沿用 1.4.8 的 **大=0.86、小=1.12**（配合"面板越大图标越小"的语义，整幅画面在大预设时略缩）。如果你希望「大 = 画面更大」的反向映射，我可以一键对调。
