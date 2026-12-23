# PhotoSync 包依赖图与分层规范

## 分层规则

1. 每个生产包必须且只能属于一个层，层号越小越底层。
2. 跨包依赖只允许指向同层或更低层；低层依赖高层即分层倒置，禁止合入。
3. 同层内允许包之间协作。当前仅有三组同层协作：应用外壳、编辑器 UI 子包、PTP 会话与厂商包。
4. 新增包时必须同步更新 `docs/architecture/package-layers.json`，并通过校验脚本。

校验命令：

```bash
python3 tools/check-package-layers.py
```

## 层间依赖图

```mermaid
flowchart TB
  L9["L9 应用外壳"]
  L8["L8 编辑器 UI 与应用服务"]
  L7["L7 导出与数据编排"]
  L6["L6 编辑器渲染"]
  L5["L5 云端编辑"]
  L4["L4 视觉推理与 PTP 会话"]
  L3["L3 编辑器基础服务与 PTP 传输"]
  L2["L2 领域模型与诊断"]
  L1["L1 配置契约"]
  L0["L0 基础原语与协议"]
  L2 --> L0
  L2 --> L1
  L3 --> L0
  L3 --> L2
  L4 --> L0
  L4 --> L1
  L4 --> L2
  L4 --> L3
  L5 --> L2
  L5 --> L3
  L5 --> L4
  L6 --> L0
  L6 --> L1
  L6 --> L2
  L6 --> L3
  L6 --> L4
  L6 --> L5
  L7 --> L0
  L7 --> L1
  L7 --> L2
  L7 --> L3
  L7 --> L4
  L7 --> L5
  L7 --> L6
  L8 --> L0
  L8 --> L1
  L8 --> L2
  L8 --> L3
  L8 --> L4
  L8 --> L5
  L8 --> L6
  L8 --> L7
  L9 --> L0
  L9 --> L1
  L9 --> L2
  L9 --> L3
  L9 --> L4
  L9 --> L5
  L9 --> L6
  L9 --> L7
  L9 --> L8
```

> 箭头由调用方指向被依赖方，全部自上而下。

## 各层包清单

### L0 基础原语与协议

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `wrapper` | `:libraw` | LibRaw JNI 封装与线性 RAW 缓冲区（`:libraw` 模块） | — |
| `utils` | `:app` | 文件扩展名等通用工具 | — |
| `data.entity` | `:app` | Room 实体：照片、编辑记录、同步设备、用户预设 | — |
| `ptp.protocol` | `:app` | PIMA 15740 容器、数据集与协议错误类型 | — |
| `ptp.detect` | `:app` | 相机检测与 USB 设备特征识别 | — |
| `ptp.interfaces` | `:app` | 文件下载与传输监听接口 | — |

### L1 配置契约

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.settings` | `:editor` | 编辑器/AI 设置、设备内存档位与 ORT 运行时配置 | — |
| `data.settings` | `:app` | 应用设置 SharedPreferences 封装 | — |

### L2 领域模型与诊断

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.domain` | `:editor` | 编辑图、参数模型与纯数学/几何算法 | `editor.settings`, `wrapper` |
| `ptp.diagnostics` | `:app` | USB/PTP 诊断日志采集、滚动存储与脱敏 | `data.settings`, `ptp.detect`, `wrapper` |

### L3 编辑器基础服务与 PTP 传输

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.storage` | `:editor` | 编辑资产、液化网格、天空与 AI 模型文件存储 | `editor.domain` |
| `editor.lut` | `:editor` | 3D LUT 解析、缓存与文件存储 | `editor.domain` |
| `editor.contract` | `:editor` | `:app` 与 `:editor` 之间的编辑存储、相册导出与宿主契约 | `editor.domain` |
| `ptp.transport` | `:app` | USB bulk 读写、ZLP、超时与恢复控制 | `ptp.detect`, `ptp.diagnostics`, `ptp.protocol` |

### L4 视觉推理与 PTP 会话

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.vision` | `:editor` | 天空/主体/人像分割、AI 降噪与 ONNX Runtime 会话管理 | `editor.domain`, `editor.settings`, `editor.storage`, `wrapper` |
| `ptp.camera` | `:app` | PTP 会话、相机门面、同步引擎与句柄去重 | `ptp.detect`, `ptp.diagnostics`, `ptp.interfaces`, `ptp.protocol`, `ptp.transport` |
| `ptp.camera.vendor` | `:app` | Canon/Nikon/Sony 厂商配置、事件通道与 PC 传输 | `ptp.diagnostics`, `ptp.protocol` |

### L5 云端编辑

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.cloud` | `:editor` | 云端编辑提供商、上传脱敏与结果下载 | `editor.domain`, `editor.storage`, `editor.vision` |

### L6 编辑器渲染

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.render` | `:editor` | GLES 预览渲染、离屏渲染与共享 EGL 上下文 | `editor.cloud`, `editor.contract`, `editor.domain`, `editor.lut`, `editor.settings`, `editor.storage`, `editor.vision`, `wrapper` |

### L7 导出与数据编排

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.export` | `:editor` | 全分辨率分块烘焙导出与 EXIF 写回 | `editor.cloud`, `editor.contract`, `editor.domain`, `editor.lut`, `editor.render`, `editor.settings`, `editor.storage`, `editor.vision`, `wrapper` |
| `data` | `:app` | Room DAO、编辑仓库、同步与联机照片入库编排 | `data.entity`, `editor.contract`, `editor.domain`, `editor.render`, `editor.storage`, `editor.vision` |

### L8 编辑器 UI 与应用服务

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `editor.ui` | `:editor` | 编辑器 Activity、协调器与工具宿主 | `editor.cloud`, `editor.contract`, `editor.domain`, `editor.export`, `editor.lut`, `editor.render`, `editor.settings`, `editor.storage`, `editor.vision`, `wrapper` |
| `editor.ui.gesture` | `:editor` | 画布变换、手势路由与曲线/裁切数学 | `editor.domain`, `editor.render` |
| `editor.ui.panels` | `:editor` | 编辑面板控制器与面板绑定器 | `editor.cloud`, `editor.contract`, `editor.domain`, `editor.lut`, `editor.render`, `editor.settings`, `editor.storage`, `editor.vision` |
| `editor.ui.widgets` | `:editor` | 自定义编辑控件与覆盖层视图 | `editor.cloud`, `editor.contract`, `editor.domain`, `editor.lut`, `editor.render`, `editor.settings`, `editor.storage` |
| `editor.ui.workspace` | `:editor` | 编辑器工作区布局、状态与导航控制 | `editor.cloud`, `editor.domain`, `editor.render`, `editor.settings`, `editor.vision` |
| `export` | `:app` | 应用侧相册导出与 RAW 降噪导出管线 | `editor.contract`, `editor.domain`, `editor.export`, `editor.settings`, `editor.vision`, `wrapper` |
| `ptp.manager` | `:app` | USB 连接控制器、设备管理与相机网关 | `data`, `data.entity`, `ptp.camera`, `ptp.detect`, `ptp.diagnostics`, `ptp.interfaces`, `ptp.protocol` |

### L9 应用外壳

| 包 | 模块 | 职责 | 跨层依赖 |
|---|---|---|---|
| `root` | `:app` | Application 入口与全局装配 | `data`, `data.settings`, `editor.contract`, `editor.domain`, `editor.render`, `editor.settings`, `editor.storage`, `editor.vision`, `export`, `ptp.diagnostics`, `ptp.manager`, `utils`, `wrapper` |
| `activity` | `:app` | 主界面 Activity 与会话生命周期 | `data`, `data.entity`, `data.settings`, `editor.contract`, `editor.domain`, `editor.ui`, `ptp.manager`, `utils`, `wrapper` |
| `adapter` | `:app` | 照片 Pager/Filmstrip 适配器与渲染决策 | `data.entity`, `utils` |
| `gallery` | `:app` | 画廊浏览、预览缓存、删除与导出控制器 | `data`, `data.entity`, `data.settings`, `editor.contract`, `editor.domain`, `editor.export`, `editor.settings`, `editor.storage`, `editor.vision`, `export`, `ptp.detect`, `ptp.manager`, `utils`, `wrapper` |
| `receiver` | `:app` | USB 插拔与权限广播接收器 | `ptp.detect`, `ptp.diagnostics`, `ptp.manager` |
| `settings` | `:app` | 设置页 Activity 与分区渲染 | `data`, `data.settings`, `editor.cloud`, `editor.lut`, `editor.render`, `editor.settings`, `editor.storage`, `editor.ui`, `editor.vision`, `ptp.diagnostics` |
| `tethered` | `:app` | 联机拍摄暗房协调与快捷预设条 | `data`, `data.entity`, `editor.contract`, `editor.domain`, `editor.render`, `editor.storage`, `utils` |

## 包级依赖明细

下表列出每个包的直接内部依赖（同包导入已省略）。

| 包 | 层 | 直接依赖的包 |
|---|---|---|
| `data.settings` | L1 | `editor.settings` |
| `editor.domain` | L2 | `editor.settings`、`wrapper` |
| `ptp.diagnostics` | L2 | `data.settings`、`ptp.detect`、`wrapper` |
| `editor.contract` | L3 | `editor.domain` |
| `editor.lut` | L3 | `editor.domain` |
| `editor.storage` | L3 | `editor.domain` |
| `ptp.transport` | L3 | `ptp.detect`、`ptp.diagnostics`、`ptp.protocol` |
| `editor.vision` | L4 | `editor.domain`、`editor.settings`、`editor.storage`、`wrapper` |
| `ptp.camera` | L4 | `ptp.camera.vendor`、`ptp.detect`、`ptp.diagnostics`、`ptp.interfaces`、`ptp.protocol`、`ptp.transport` |
| `ptp.camera.vendor` | L4 | `ptp.camera`、`ptp.diagnostics`、`ptp.protocol` |
| `editor.cloud` | L5 | `editor.domain`、`editor.storage`、`editor.vision` |
| `editor.render` | L6 | `editor.cloud`、`editor.contract`、`editor.domain`、`editor.lut`、`editor.settings`、`editor.storage`、`editor.vision`、`wrapper` |
| `data` | L7 | `data.entity`、`editor.contract`、`editor.domain`、`editor.render`、`editor.storage`、`editor.vision` |
| `editor.export` | L7 | `editor.cloud`、`editor.contract`、`editor.domain`、`editor.lut`、`editor.render`、`editor.settings`、`editor.storage`、`editor.vision`、`wrapper` |
| `editor.ui` | L8 | `editor.cloud`、`editor.contract`、`editor.domain`、`editor.export`、`editor.lut`、`editor.render`、`editor.settings`、`editor.storage`、`editor.ui.gesture`、`editor.ui.panels`、`editor.ui.widgets`、`editor.ui.workspace`、`editor.vision`、`wrapper` |
| `editor.ui.gesture` | L8 | `editor.domain`、`editor.render` |
| `editor.ui.panels` | L8 | `editor.cloud`、`editor.contract`、`editor.domain`、`editor.lut`、`editor.render`、`editor.settings`、`editor.storage`、`editor.ui`、`editor.ui.gesture`、`editor.ui.widgets`、`editor.ui.workspace`、`editor.vision` |
| `editor.ui.widgets` | L8 | `editor.cloud`、`editor.contract`、`editor.domain`、`editor.lut`、`editor.render`、`editor.settings`、`editor.storage`、`editor.ui`、`editor.ui.gesture`、`editor.ui.panels`、`editor.ui.workspace` |
| `editor.ui.workspace` | L8 | `editor.cloud`、`editor.domain`、`editor.render`、`editor.settings`、`editor.ui`、`editor.ui.gesture`、`editor.ui.panels`、`editor.ui.widgets`、`editor.vision` |
| `export` | L8 | `editor.contract`、`editor.domain`、`editor.export`、`editor.settings`、`editor.vision`、`wrapper` |
| `ptp.manager` | L8 | `data`、`data.entity`、`ptp.camera`、`ptp.detect`、`ptp.diagnostics`、`ptp.interfaces`、`ptp.protocol` |
| `root` | L9 | `activity`、`data`、`data.settings`、`editor.contract`、`editor.domain`、`editor.render`、`editor.settings`、`editor.storage`、`editor.vision`、`export`、`gallery`、`ptp.diagnostics`、`ptp.manager`、`receiver`、`utils`、`wrapper` |
| `activity` | L9 | `root`、`adapter`、`data`、`data.entity`、`data.settings`、`editor.contract`、`editor.domain`、`editor.ui`、`gallery`、`ptp.manager`、`settings`、`tethered`、`utils`、`wrapper` |
| `adapter` | L9 | `data.entity`、`utils` |
| `gallery` | L9 | `root`、`adapter`、`data`、`data.entity`、`data.settings`、`editor.contract`、`editor.domain`、`editor.export`、`editor.settings`、`editor.storage`、`editor.vision`、`export`、`ptp.detect`、`ptp.manager`、`utils`、`wrapper` |
| `receiver` | L9 | `root`、`ptp.detect`、`ptp.diagnostics`、`ptp.manager` |
| `settings` | L9 | `root`、`data`、`data.settings`、`editor.cloud`、`editor.lut`、`editor.render`、`editor.settings`、`editor.storage`、`editor.ui`、`editor.vision`、`ptp.diagnostics` |
| `tethered` | L9 | `adapter`、`data`、`data.entity`、`editor.contract`、`editor.domain`、`editor.render`、`editor.storage`、`gallery`、`utils` |

## 同层协作说明

- **应用外壳（L9）**：`root`、`activity`、`gallery`、`receiver`、`settings`、`tethered` 共享 Application 单例、导航与生命周期回调，作为同一 Android 外壳层协作；`adapter` 仅依赖实体与工具。
- **编辑器 UI（L8）**：`editor.ui`、`ui.gesture`、`ui.panels`、`ui.widgets`、`ui.workspace` 共同组成界面层，允许控制器、面板、控件与工作区之间互相引用；它们不得反向依赖更低层。
- **PTP 会话与厂商（L4）**：`ptp.camera` 与 `ptp.camera.vendor` 通过 `PtpSession`/厂商配置双向协作，共同组成相机会话层；两者对其他层只向下依赖。

## 依赖方向摘要

- `:app` → `:editor` → `:libraw` 的模块依赖方向与分层一致。
- 配置层（L1）不依赖视觉推理；领域层（L2）只依赖配置与 `:libraw` 封装，不依赖存储或视觉包。
- 渲染层（L6）不依赖导出层（L7），导出层单向依赖渲染层。
- PTP 管理层（L8）不依赖 Application 外壳（L9），通过构造参数接收 `Context` 与共享动作常量。
- 编辑器契约（L3）只依赖领域模型，不依赖视觉推理或 UI 工作区；跨进程共享的 ORT 会话与工作区测试替身分别由所属层提供。
