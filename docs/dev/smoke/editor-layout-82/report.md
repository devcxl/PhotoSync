# 编辑器横屏工作区手工冒烟验收报告（#82）

- 日期：2026-12-17
- 工单：#82
- 基线：`master` / `72fdacffdf6167d0732073b20b3914c93d27e1aa`
- 修复提交：`22a6043 fix(editor): bind workspace after action hosts initialize`
- 结论日期环境：debug 构建，真机手工冒烟

## 测试对象与构建

| 项目 | 内容 |
| --- | --- |
| 设备 | Redmi K20 Pro Premium Edition |
| 系统 | Android 11（API 30） |
| 屏幕 | 1080×2340 @ 440dpi |
| 前摄与挖孔 | 升降式前置摄像头，无物理挖孔；挖孔适配通过系统 overlay `com.android.internal.display.cutout.emulation.tall` 模拟验证，测后恢复 |
| 系统导航模式 | 手势导航（`navigation_mode=2`） |
| 连接方式 | 无线 ADB |
| 应用 | `cn.devcxl.photosync` |
| 版本 | 0.4.0（versionCode 8） |
| 修复后 debug APK SHA256 | `d073e175575115c3aa37cef9ddc4aceb01d93db392842a8b7ba09e53128401ce` |

## 测试素材与准备

- 仅在调试包通过 `run-as` 注入非隐私测试素材：libjpeg-turbo `testorig.jpg`（5770B）、`monkey12.jpg`（32831B），以及合成 6000×4000 棋盘格/蓝天测试 JPEG。
- 通过临时 Room 表 `photos` 行进入主界面（测试后同一数据库保持原状，不要求清理）。
- 无真实用户照片或隐私内容进入截图。
- 本轮无 USB PTP 相机、无 RAW 素材、无联网模型文件，因此相关条件项仅验证入口/界面或标注未执行。

## 发现并修复的阻塞缺陷

首次在真机打开 `EditorActivity` 时发生启动崩溃：

```text
UninitializedPropertyAccessException: lateinit property gestureHost has not been initialized
at EditorActivity.onCompareChanged(EditorActivity.kt:705)
```

根因是 `EditorActivity.onCreate` 先调用 `workspaceController.bind()`，其首次布局回调 `refreshFromView → updateWindowMetrics → recomputeLayout → host.onCanvasRectChangeStarted → onCompareChanged(false)` 早于后面的 `initActionHosts()`，导致访问尚未初始化的 `gestureHost`（随后还会访问未初始化的 `renderCoordinator`）。

修复：先构造 `workspaceController`，完成 `initActionHosts()` 初始化所有 action hosts 后再调用 `workspaceController.bind()`。新增 `EditorActivityInitOrderTest` 使用 Robolectric 启动真实 `EditorActivity` 回归该真实初始化顺序，修复前可复现同一 lateinit 崩溃，修复后通过。修复后真机多次进入/退出编辑器正常。对应提交 `22a6043`。

## 验收清单结果

| 检查项 | 结果 | 实测摘要 |
| --- | --- | --- |
| 真机主界面/真实照片加载 | 通过 | 3 张测试图，1/3 可见；主界面与编辑器正常；截图 01/02。 |
| 挖孔模拟/手势 insets 与正常横屏 | 通过 | 系统 overlay `com.android.internal.display.cutout.emulation.tall` 模拟挖孔生效时，`dumpsys window displays` 报 `insets=Rect(132, 0 - 0, 0)`、`mFrameSize=2340x1080`；`action_bar_root/editorRoot at=132,0 size=2208x1080`，顶栏/画布/Rail 均在安全区无裁切重叠，无崩溃/ANR；手势导航 insets 按系统栏避让；正常横屏 topbar 避让状态栏（y=96..217，1080×2340@440dpi 横屏），内容无裁切/重叠；截图 02/03/19。 |
| 正反横屏 | 通过 | 强制 `rotation=3` 验证反向横屏，仍为 2340×1080 横屏布局、无崩溃，随后恢复自动旋转；截图 14。 |
| 七类全部入口 | 通过 | 预设/几何/影调/色彩/细节/人像/AI 均可从 Rail 打开抽屉；逐类检查子工具 chips 横向滚动首尾可达；实际交互抽样：影调曝光滑杆 +5EV、Undo/Redo 正常；几何裁切/液化等面板可开；色彩色温/HSL、细节清晰度、人像美肤、AI 主体/天空/RAW 降噪面板可达；自动矩阵 #81 覆盖全部子工具/尺寸。抽屉无裁切越界；截图 03/15/16/17。 |
| 抽屉滚动/固定头/横向 chips | 通过 | Rail 与 chip 行可滚动到首尾（预设末项银盐黑白/用户预设，天空末项导入自拍天空；小窗 Rail 可滚动到 AI）；抽屉滚动正常；截图 03/16/17。 |
| 预设保存与重命名（横屏软键盘） | 通过 | 编辑后点保存为预设，横屏输入对话框弹出输入框/取消/确定；输入 `SmokeTest` 保存成功；长按预设出现行内操作行（设为联机预设/重命名/删除），重命名 `SmokeRenamed` 成功；无 Toast，无 AlertDialog 样式 PopupMenu/旧模态；截图 04/05。 |
| 预设行内删除确认 | 通过 | 点删除出现行内确认「删除预设「SmokeRenamed」？」取消/删除，确认后预设移除并回落无预设；截图 06。 |
| 天空行内导入与删除确认 | 通过 | 从下载 SAF 选择测试 JPEG 导入为「自拍 1」，长按出现行内删除确认「删除自定义天空/目标：自拍 1/删除后引用.../取消/删除」；取消返回；截图 18。天空预设选择触发 AI 推理，状态槽抽屉头显示「正在分析天空区域...」+进度条+取消按钮；大图天空替换成功；取消/收起抓帧尝试无异常；截图 12（收起态抓帧 11 在推理完成瞬间，仅显示正常 Rail 状态，说明原因）。 |
| 模型安装确认 | 通过 | AI 主体→透明去背弹出「下载端侧 AI 模型」`modnet_portrait_512_v1.onnx` 约 25.9MB、2 镜像/SHA-256 校验、本地导入/取消/下载；点取消关闭且未开始下载；截图 08。 |
| RAW ISO 行 | 不适用（条件未具备） | JPEG 源不适用；未提供 RAW 素材；RAW 降噪子工具入口可达（仅验证入口/自动矩阵覆盖），未执行 RAW 专属行。 |
| 对比状态 | 通过 | ADB motionevent 按住对比按钮，状态槽显示「未编辑原图 (Before)」，画布切换原图；释放恢复；截图 09。 |
| 状态槽与内联反馈/新照片 chip | 通过（新照片 chip 条件未触发） | 状态槽已观察提示（导出、模型取消、预设保存错误分支、删除等），无 Toast/Snackbar；新照片 chip 依赖 USB PTP 相机本轮条件不具备未触发。 |
| 导出（非阻塞/交互约束/反馈） | 通过 | 6000×4000 图导出时状态槽「正在烘焙导出」+Export spinner+Done/Undo/Redo/Export 禁用，画布可见、Compare 可用；导出中打开抽屉正常且参数拨盘 disabled（非模态遮罩不存在）；完成后导出文件写入 `/storage/emulated/0/Pictures/PhotoSync` 并登记 MediaStore（`smoke_large_edited.jpg` 2,118,961B、`smoke_testorig_edited.jpg` 11,319B），无 Toast、无未发布临时残留；截图 10。 |
| 尺寸/密度抽检 | 通过 | `wm size 1280x2048` + `wm density 320` => 1024×640dp 平板布局：顶栏 44dp（88px），Rail 104px，抽屉 544px，画布 1400×1090，无裁切；截图 15。`wm size 640x1280` + density 320 => 640×320dp 单窗降级：抽屉全宽 1280×450 位于顶栏下，关闭后画布 1184×450 + Rail 96×450 可滚动到 AI，无重叠；截图 16/17。测试后 `wm size reset`/`wm density reset` 恢复 1080×2340@440dpi。无崩溃/ANR。 |
| 退出清理 | 通过 | 返回键先关抽屉再退出到 MainActivity；logcat 多次记录 `Editor destroyed for photoId=999003`，进程存活、无 FATAL/ANR；导出缓存临时文件无残留；自定义天空目录仅 1 个持久文件；截图/日志检查。 |

## 未执行 / 限制

- RAW/RAW ISO 行与 new photo chip 因无 RAW 素材、无 USB PTP 相机而未执行，仅验证入口/自动矩阵覆盖或记录条件限制。
- 云生成/BYOK 未覆盖：云端开关默认关闭且无 API Key，工单为条件/非本轮核心。
- AI 主体/消除/RAW 模型实际下载未执行：网络/模型文件条件不具备，仅验证确认弹窗与取消。
- Gboard 横屏输入法在本机呈现悬浮候选条；收起键盘后对话框按钮可正常操作（非应用布局裁剪）。

## 脱敏截图清单

所有截图（共 17 张）均已缩放到最大宽度 1280 并剥离元数据，另存为 JPEG（质量 85），仅包含合成/开源测试素材与编辑器界面。

| 文件 | 用途 |
| --- | --- |
| [01-main.jpg](01-main.jpg) | 主界面与测试图列表 |
| [02-editor.jpg](02-editor.jpg) | 首次进入编辑器正常布局 |
| [03-drawer-open.jpg](03-drawer-open.jpg) | 抽屉展开、Rail 与 insets 避让 |
| [04-naming-keyboard.jpg](04-naming-keyboard.jpg) | 预设命名横屏软键盘输入对话框 |
| [05-preset-action.jpg](05-preset-action.jpg) | 预设长按行内操作行 |
| [06-preset-delete-confirm.jpg](06-preset-delete-confirm.jpg) | 预设行内删除确认 |
| [08-model-install-dialog.jpg](08-model-install-dialog.jpg) | 端侧 AI 模型下载确认弹窗 |
| [09-compare-held.jpg](09-compare-held.jpg) | 长按对比 Before 状态与状态槽 |
| [10-exporting.jpg](10-exporting.jpg) | 导出中状态槽、spinner 与交互禁用 |
| [11-rail-progress.jpg](11-rail-progress.jpg) | 推理完成瞬间的 Rail 状态抓帧 |
| [12-ai-inference.jpg](12-ai-inference.jpg) | 天空分析推理状态槽与进度 |
| [14-reverse-landscape.jpg](14-reverse-landscape.jpg) | 反向横屏布局 |
| [15-tablet-1024x640.jpg](15-tablet-1024x640.jpg) | 1024×640dp 平板尺寸布局 |
| [16-small-640x320.jpg](16-small-640x320.jpg) | 640×320dp 单窗降级抽屉 |
| [17-small-canvas.jpg](17-small-canvas.jpg) | 640×320dp 单窗降级画布与 Rail |
| [18-sky-delete-confirm.jpg](18-sky-delete-confirm.jpg) | 自定义天空行内删除确认 |
| [19-cutout-insets.jpg](19-cutout-insets.jpg) | 模拟挖孔 cutout insets 避让（editorRoot 从 x=132 起） |

## 结论

发现并修复 1 个阻塞启动崩溃后，核心手工冒烟项通过，无剩余阻塞缺陷；RAW、USB PTP 新照片 chip、云生成/BYOK 与实际模型下载等条件项按上述限制未执行。
