# 0014 — 设置页二级分类导航：一级 Hub + 运行时注入的分类详情页

- 状态：已采纳
- 日期：2026-11-29
- 影响范围：`:app/activity`（`SettingsActivity`、`SettingsCategory`、`SettingsCategoryActivity`、`SettingsSection` 及 5 个 section、`SettingsStorageSection`、`SettingsDiagnosticsSection`）、`:app/res/layout`（`activity_settings`、`item_settings_category`、`activity_settings_category`、`settings_group_{tether,editor,ai,storage,about}`）、`:app/res/values{,-en}/strings_settings.xml`、`AndroidManifest.xml`
- 上位规范：`docs/dev/plans/archive/settings-nav-and-raw-denoise/spec.md` §1.1、§5、§10.1 N1、§11.1 #1–#4
- 前序决策：`docs/adr/0010-unified-settings-store-and-entry.md`（6 个用户意图分组、键互斥、统一入口）

## 背景

S1 把设置归并成 6 个**用户意图分组**，分组建模没有问题，问题全在呈现层：

1. `activity_settings.xml` 实测 1522 行 / 176 个视图 / 69 个 id / 0 个 `<include>`，6 张卡片纵向平铺在一个
   `ScrollView` 里，lint 常驻两条结构告警（`activity_settings.xml:670 TooManyViews`、
   `activity_settings.xml:7 Overdraw`）。
2. `onCreate` 里 `SettingsStorageSection.bind()` 末行即 `refresh()`，在 `Dispatchers.IO` 上遍历 5 个目录；
   同一个 `onCreate` 还同步跑 7 段 `renderStaticFacts()` 并异步拉模型用途快照。只想改一个开关，先付出一次
   全盘测量 + 全量诊断。
3. 刷新契约有缺口：`onResume()` 只重绑联机与 AI 两组，`bindEditorGroup()` 仅在 `onCreate` 调一次。从编辑器
   改完预览分辨率/导出质量/撤销深度再回来，编辑器分组显示旧值（真实缺陷，非推测）。
4. `lutImportLauncher` / `skyImportLauncher` 挂在唯一页面上，但该页终将不再持有任何分组控件；留在原处只会变成
   "永远不可能被触发的注册"。

## 关键决策

### #1 一级分类 + 二级详情，不做标签页/抽屉

一级 `SettingsActivity` 只渲染 6 个**同构行**（图标 / 标题 / 一行摘要 / 箭头），点击后：

- 「云端增强」**直达**既有 `CloudSettingsActivity`；
- 其余 5 行进入非导出的 `SettingsCategoryActivity`，由 `SettingsCategory.name` 唯一定位。

5 个分类的内容量差异极大（云端 102 行 vs AI 402 行），标签页会把 176 个视图塞回同一个 Activity；二级
Activity 天然隔离生命周期与 I/O，并让每页的 section 只持有自己那一个 binding。

**结果**：`activity_settings.xml` 80 行 / 44 视图（含 6 × 6 个行内视图），`activity_settings_category.xml`
62 行 / 6 视图，五个分组布局 21 / 24 / 46 / 26 / 35 视图、161 / 218 / 402 / 264 / 298 行；`TooManyViews`
与 `Overdraw` 在本规范涉及的 7 个布局中全部清零。

### #2 一级行摘要**永不**展示需要 I/O 的数字

摘要只读"prefs + 常量 + `PackageInfo`"：

| 行 | 摘要来源 |
|---|---|
| 联机与相册 | 3 个 `AppSettings` 布尔（开/关） |
| 编辑器 | `EditorSettings` 的 2048 px / Q95 / 撤销 50（现读现算，不缓存） |
| AI 工具 | 档位、线程数、闲置释放标签 |
| 云端增强 | `CloudProviderConfigStore.isCloudEnabled()` 只读镜像 |
| 存储与缓存 | **固定文案**「进入后统计占用」 |
| 关于与诊断 | `versionName` + `OnnxRuntimeInfo.VERSION` |

`TooManyViews` 只是表象，真正拖慢首帧的是 5 目录测量；因此存储行不做"占位后异步补字"，实时数值只在二级页
出现，`StorageUsageReporter.snapshot()` 在一级页调用次数恒为 0。

### #3 分组布局用运行时注入，不用 5 个 `<include>`

`activity_settings_category.xml` 只有顶栏 + `FrameLayout(settingsCategoryContainer)`；
`SettingsCategoryActivity` 用 `LayoutInflater.inflate(layout, container, false)` + `addView` 注入**恰好一个**
分组，再用对应 `SettingsGroup*Binding.bind(view)` 收窄 section 的视图范围。

若照旧用 5 个 `<include>`，176 个视图仍会被一次性 inflate，等于把告警从一个文件搬到另一个文件。

### #4 `CLOUD` 不进 `SettingsCategory` 枚举

云端密钥、启用状态与连接测试必须与云页同源；多包一层详情页只会制造"两个页面都能改同一个键"的双真相
（沿用 `ai-usability` §8.3 的迁移结论）。因此：

- 枚举只有 `TETHER / EDITOR / AI / STORAGE / ABOUT`；
- 一级行用 `SettingsHubEntry.CLOUD`（`category = null`）表达"直达"；
- `SettingsCategory.fromExtra()` 对缺失、未知、已退役（含 `CLOUD`）的名字统一返回 `null`，
  `SettingsCategoryActivity` 随之抛 `IllegalArgumentException`，绝不"猜"一个调用方没要求的页面。

### #5 刷新契约：详情页 `onResume` 统一 `refresh()`，`onDestroy` 显式 `release()`

`SettingsSection` 只有两个方法：

```kotlin
internal interface SettingsSection {
    fun refresh()   // 重读偏好/重启测量
    fun release()   // 取消页面级任务、关闭对话框
}
```

- `SettingsCategoryActivity.onResume()` 对**所有**分类调用 `section.refresh()`——这就是对编辑器分组缺失刷新的
  结构性修正；一级页 `onResume` 只重算 6 行摘要。
- `onDestroy()` 调用 `section.release()`：`SettingsStorageSection` 取消耗时测量、`SettingsDiagnosticsSection`
  取消模型快照、`SettingsAssetLibrary` 关闭库对话框。显式化以免未来把 scope 换成 `applicationScope` 时泄漏。
- 一级页不再持有 `EditorSettings` / `AppSettings` 的任何写操作，也不再注册 SAF 导入 launcher；每个键只有
  一页能改。

### #6 LUT / 天空素材 launcher 迁移到详情页

`lutImportLauncher` / `skyImportLauncher`（`ActivityResultContracts.OpenDocument()`）改在
`SettingsCategoryActivity` 注册；编辑器页的「LUT 库管理」与 AI 页的「天空素材管理」通过共享的
`SettingsAssetLibrary` 打开库对话框，"导入"按钮只回调宿主 Activity 的 launcher。`STORAGE` 分类不使用它们，
存储页因此不再枚举资产目录。

### #7 binding 收窄，存储与诊断只看得见自己那一组

- `SettingsStorageSection(activity, binding: SettingsGroupStorageBinding)`：5 个分类值、5 个清理按钮、合计与
  一键清理；
- `SettingsDiagnosticsSection(activity, binding: SettingsGroupAboutBinding, editorSettings, appSettings)`：
  版本 / RAM / GLES / ORT / GPU 回退 / 模型用途 + 生效设置汇总；
- 其余：`SettingsTetherSection(AppSettings)`、`SettingsEditorSection(EditorSettings + 资产库)`、
  `SettingsAiSection(EditorSettings + AppSettings + 资产库)`。

**prefs 之外不动存储**：本决策不新增/迁移任何 `SharedPreferences` 键，不触碰 `:editor` 的设置键集合，
删除语义（`confirmClear*` → `StorageUsageReporter`）原样保留。

### #8 控件 id 与文案原样保留

所有 `settingsXxx` 控件 id 未改名，`SettingsControlDialogs`、`SettingsAssetImporter`、`StorageUsageReporter`、
`SettingsLibraryDialogView` 的既有断言只需改 binding 类型。中英 `strings_settings.xml` 同步：

- 新增 5 条一级摘要格式串（`settings_hub_*`）；
- 删除只被旧整页使用的 4 条云端文案（`settings_cloud_status{,_hint}`、`settings_cloud_entry{,_hint}`），
  云端行标题复用 `settings_group_cloud`、状态复用 `settings_cloud_enabled/disabled`；
- `settings_intro` 保留为一级页顶部说明。

图标复用既有 drawable（`ic_camera_24` / `ic_edit_24` / `ic_ai_models_24` / `ic_export_24` /
`ic_settings_24` / `ic_info_24`），本决策不新增图标资产。

## 理由

一级页摘要"自解释" + 云端直达，把导航深度控制在一层；二级 Activity 让每个分组的 I/O、对话框与刷新都成为
页面私有状态，`TooManyViews` 与"打开即全盘 I/O"同时根治。运行时注入是唯一能真正降低视图数的实现方式。

## 风险与缓解

- **多一层导航深度** → 一级行摘要足够自解释；云端仍直达；返回键即一级页。
- **用户看不到"还剩多少空间"** → 存储行副标题写明"进入后统计占用"，进入即得实时值。
- **每页一次 `LayoutInflater.inflate`** → 成本低于一次性全量 inflate；单页视图数 ≤ 46。
- **两个页面可能改同一个键** → 枚举不含 `CLOUD`；一级页不持有任何写操作与 launcher；每个键只有一页可写。
- **AI 分组后续要加 RAW 降噪 3 键** → `settings_group_ai.xml` 由 R2 追加，`SettingsAiSection.refresh()`
  只重绘自己那一组，与一级摘要无耦合（一级摘要由 R2 追加一段，不读模型文件）。

## 迁移

- `SettingsActivity` 从"设置页"降级为"索引页"：删除 10 个分组绑定方法与 5 个选择器，改为 6 行摘要 + 路由。
- `bindEditorGroup()` 缺失 `onResume` 的缺陷由 #5 结构性修复，不需要额外的"补一次刷新"补丁。
- `SettingsStorageSection` 去掉 `importLut` / `importSky` / 库对话框 / `SHA_PREFIX_LENGTH`，这些职责移到
  `SettingsAssetLibrary`（`SettingsSection.kt` 内的共享协作者，编辑器页只装 LUT、AI 页只装 SKY）。
- `SettingsActivityTest`（336 行 / 10 用例）拆成一级 Hub 6 例 + `SettingsCategoryActivityTest` 13 例；
  存储测量与库对话框断言全部迁到二级页。

## 验收覆盖

- `SettingsActivityTest`（Robolectric）：6 行渲染与图标、默认摘要逐项断言、外部改值后 `pause().resume()`
  摘要重算、云端行直达 `CloudSettingsActivity`（且不带 `EXTRA_CATEGORY`）、5 行跳转携带正确
  `EXTRA_CATEGORY`、"无测量/无分组控件/无资产库协作者 + 摘要固定文案 + 无字节数文本"。
- `SettingsCategoryActivityTest`（Robolectric）：5 个分类各 `settingsCategoryContainer.childCount == 1` 且不含
  其他分类控件；`EDITOR` 外部写入 `previewMaxEdge = EDGE_1024` 后 `pause().resume()` 文案变 `1024 px`；
  联机开关默认值与写回；AI 6 个数值与模型页跳转；LUT / 天空库对话框与 `ACTION_OPEN_DOCUMENT` 的
  `EXTRA_MIME_TYPES`（`*/*` vs `image/*`）；`release()` 在 `destroy()` 时关闭库对话框；存储 5 目录实测与清理；
  关于页 7 段静态事实 + 模型列表；缺失 / `CLOUD` / 未知枚举抛 `IllegalArgumentException`；
  `SettingsCategoryActivity` 在 manifest 中 `exported = false`。
- lint：`./gradlew :app:lintDebug` 全项目 0 error；`activity_settings.xml`、`activity_settings_category.xml`、
  `item_settings_category.xml` 与 5 个 `settings_group_*.xml` 均无 `TooManyViews`、`Overdraw`、`UselessParent`
  告警（全项目 warning 由 68 降到 65）。

## 参考

- `docs/dev/plans/archive/settings-nav-and-raw-denoise/spec.md` §1.1、§4（`SettingsCategory` 词条）、§5、§11.1 #1–#4、§12
- `docs/dev/plans/archive/settings-nav-and-raw-denoise/issues/01-n1-settings-two-level-navigation.md`
- `docs/adr/0010-unified-settings-store-and-entry.md`

## 修订（2026-12-26）

一级设置页由 6 行调整为 7 行：新增独立「诊断」分类 `SettingsCategory.DIAGNOSTICS`（顺序位于存储与缓存之后、关于之前），原「关于与诊断」收敛为纯「关于」（`ABOUT`）。诊断页承接全部技术环境事实、当前生效设置、按需 AI 模型、联网权限与 USB/PTP 诊断日志（纯搬迁，不新增采集）；关于页只保留应用名称与版本、应用内查看开源许可（`THIRD_PARTY_NOTICES.md` 与 `LICENSE`，构建期从仓库根注入 assets）及 GitHub 项目主页链接。一级摘要约束不变：关于仅显示 `v<versionName>`，诊断显示固定文案「设备环境 · 生效设置 · 连接日志」，仍为零磁盘 I/O、不探模型。
