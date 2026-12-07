# PhotoSync

Android 相机伴侣应用：通过 USB PTP 直连相机，把照片拉到本机后浏览、导出到系统相册。

## Language

### 设备

**Camera（相机）**:
通过 USB 插入本机、当前可以与之建立 PTP 会话的相机设备。
_Avoid_: 设备、USB 设备、MTP 设备

**Detected（检测到相机）**:
`UsbManager` 的已插入列表里存在形似相机的设备。只说明「插着」，与是否已连接无关。
_Avoid_: 已连接、可用、在线

**SyncDevice（同步设备记录）**:
按设备唯一名持久化的一条配对记录，保存该相机已同步过的照片标识与最近同步时间。换数据线、换 USB 端口不影响它。
_Avoid_: 相机、设备

### 连接

**Session（会话）**:
与一台相机建立的一次 PTP 连接，从 `openSession()` 成功开始，到显式断开、拔线或进程结束为止。会话打开期间相机不能拍照，因此释放时机属于用户可见的行为。
_Avoid_: 连接器、连接对象、Socket

**Connected（已连接）**:
会话已建立，可以浏览与传输照片。一个进程同时最多一个已连接会话。
_Avoid_: 在线、配对完成

**USB 授权（USB permission）**:
系统授予本应用访问某一台 USB 设备的许可，拔线即失效，需重新授权。与 Android 运行时权限（存储权限）是两套机制。
_Avoid_: 权限、USB 权限

### 照片

**Sync（同步）**:
把相机上的照片下载到应用缓存目录，并写入本地照片库记录。
_Avoid_: 导出、下载（指代整条链路时）

**Export（导出）**:
把已下载的照片写入系统相册：JPEG 直接拷贝，RAW 解码后保存。
_Avoid_: 同步、保存（指代从相机拉取时）

**AutoFollow（自动跟随）**:
新照片同步完成时是否自动切换画面至最新一张；默认开启，但用户正在放大检视或回看历史照片时不抢焦点。
_Avoid_: 强制跳页、自动切图

### 删除

**Delete（删除）**:
把已导入的照片从应用里移除：缓存、本地文件和照片库记录。不触碰相机。
_Avoid_: 清空、移除（指代相机侧动作时）

**DeleteOnCamera（连带删除相机原件）**:
删除时顺带用 PTP `DeleteObject` 把相机存储卡上的那张原件也删掉。默认不做，每次由用户勾选；相机拒绝时本机副本也不删。
_Avoid_: 清卡、同步删除、双向删除

### 编辑

**EditGraph（编辑图）**:
针对单张已同步照片的一份非破坏性参数化编辑记录，描述从原图到成片的全部几何、影调、色彩、细节、效果与人像调节参数，独立持久化且永不改写原始照片文件。
_Avoid_: 修图历史、滤镜配置、图层文件

**Preset（参数预设）**:
一组预定义的可复用的 EditGraph 参数组合，应用后用户仍可继续微调各项滑杆，区别于固态的 3D LUT 查找表文件。
_Avoid_: 滤镜包、样式模板

**LiveTetherPreset（联机自动预设）**:
在 USB 同步期间激活的一份参数预设；每张新照片从相机同步入库时自动绑定该预设并生成编辑预览，实现联机拍摄边拍边看成片观感。激活状态持久化于 `SharedPreferences` 键 `pref_live_tether_preset_id`，`PhotoEntity` 与绑定后的 `PhotoEditEntity` 在同一 Room 事务内提交。预设携带主体/换天参数时，低端档（≤4 GB RAM）或模型未下载会在入库串行队列中静默降级为仅套传统调色，不阻塞 USB 同步。
_Avoid_: 默认滤镜、相机机内风格

**BaseLook（RAW 基准观感）**:
RAW 照片在所有编辑滑杆为 0 时的起始影调基底，支持在对齐浏览页默认曲线的 `camera_default` 与纯平直的 `linear_neutral` 之间切换。
_Avoid_: 相机配置文件、原始模式

**Bake（烘焙导出）**:
以原始照片文件和当前 EditGraph 为输入，经全分辨率分块渲染与拍摄 EXIF 写回，在系统相册中生成全新成片文件的过程。去背模式（`subject.bgMode = TRANSPARENT`）输出保留 Alpha 的流式 PNG，其余路径输出 Baseline JPEG。
_Avoid_: 覆盖保存、另存为

**RawDenoiseOps（RAW 降噪参数）**:
`EditGraph` 里的纯参数组：`enabled`、`strength(0..100)`、`isoOverride(Int?)`、`modelId`。它不引用任何像素资产，因此可安全序列化、复制、撤销；启用与否不代表结果已计算，每次打开照片仍按参数重新推理。
_Avoid_: 降噪图层、AI 降噪结果

**CopyMask（复制参数掩码）**:
跨照片搬运参数时的子集选择器；默认只携带观感轴（`baseLook`、影调、色彩、细节、效果、人像美肤）而排除单图构图（`geometry.*`、`portrait.reshape`、`portrait.body`），确保连拍逐张套色时不会连带套上别的画幅裁切与关键点位移。
_Avoid_: 全量复制、参数模板

**Before / After（原图对比）**:
在主界面大图上单指长按超过 250ms（或在编辑器顶栏按住「对比」按钮）时，临时切换显示未应用任何 `EditGraph` 调整的原始画面与「未编辑原图 (Before)」状态胶囊，松手即恢复编辑后成片（After）。
_Avoid_: 撤销编辑、重置参数

**Liquify（液化）**:
在图像原始空间（pre-crop）上通过 128×128 归一化半精度浮点位移网格实现的局部推拉与恢复形变。
_Avoid_: 局部拉伸、涂抹变形

**Curve（曲线）**:
4 通道（RGB 复合、R、G、B）Fritsch–Carlson 单调三次 Hermite 曲线（2–16 控制点，最小间距 1/256），预烘焙为 1024×1 `GL_RGBA16F` 1D LUT 在 Pass B2 采样。
_Avoid_: 贝塞尔曲线、样条滤镜

**HSL（8 色带混色器）**:
在 OKLCH 空间对红、橙、黄、绿、青、蓝、紫、洋红 8 个色相带的色相、饱和度、明度分别调节，色相与明度偏移受 `smoothstep(0.01, 0.05, C)` 低色度门控。
_Avoid_: RGB 通道混合、色相环滤镜

**SplitToning（色调分离）**:
在笛卡尔 OKLab `(a, b)` 平面上按 `balance` 权重叠加高光与阴影目标色度向量，使零色度中性灰像素也能精准着色的调色阶段。
_Avoid_: 双色滤镜、画面分割（split-screen）

**Fade（褪色）**:
在显示域 sRGB 上执行纯黑端点抬升 `y(1 - 0.15f) + 0.12f` 与轻度降饱和的胶片哑光效果。
_Avoid_: 暗角、灰度滤镜

**Defringe（去紫边）**:
在 Pass B2 显示域检测高梯度边缘上的紫色/绿色纵向色散相带并做局部降饱和。区别于 Pass A 几何重采样阶段的横向 **Dispersion（色散 R/C、B/Y 径向缩放）**。
_Avoid_: 横向色散、色差缩放

**Pass B2（显示域色彩管线）**:
融合物理 Pass B 下半段的处理链：1D 曲线 LUT → 软色域压缩 → OKLCH 饱和度/自然饱和度/HSL/去紫边 → 笛卡尔 OKLab 色调分离 → 褪色。
_Avoid_: 影调曲线（Pass B1）、空间细节（Pass C）

**3D LUT（外部查找表）**:
用户经系统文件选择器导入的 `.cube` 三维查找表；导入时一次性校验并预烘焙为固定 `33×33×33 RGBA16F` 的
`.lut16f` 二进制缓存（8B 魔数 + 287,496B），渲染时在 `sampler3D` 上做四面体插值并按强度与原图混合。
_Avoid_: 滤镜、预设（Preset 是可继续微调的参数组合）

**Grain（胶片颗粒）**:
在 Post-crop 成片全局坐标上叠加的确定性双八度值噪声，带持久化 `seed` 与中间调包络 `sqrt(4Y(1-Y))`，保证预览与分块导出的统计观感一致，并在不同 tile 边界处使用同一整图全局坐标系连续评估。
_Avoid_: 噪点、降噪（Noise Reduction 是反向过程）

**Vignette（Post-crop 晕影）**:
以裁切后画幅为坐标系、按 `[mid - 0.5*feather, mid + 0.5*feather]` 平滑过渡的角部明暗调节；`roundness` 在椭圆、矩形与归一化圆之间连续插值。
_Avoid_: 暗角（Fade 的纯黑端点抬升）、镜头暗角（光学属性）

**Pass D（效果与输出量化）**:
融合逻辑阶段 ⑤ 与 ⑥ 的物理 Pass：3D LUT 四面体插值 → 全局颗粒 → Post-crop 晕影 → `1/255` 三角抖动量化；输入是 Pass B（或 Pass C）已编码的显示域 sRGB。
_Avoid_: 调色 Pass（Pass B）、空间细节 Pass（Pass C）

**Pre-pass（1024px 全图预分析）**:
在 1024px 代理分辨率上一次性提取去雾全局大气光 $A$、粗透射率 $t_{\text{low}}$ 与 `0.3%`/`2.0%` 低频亮度引导金字塔（打包为 `uPrepassTex`）的步骤，避免分块导出产生块状拼缝。
_Avoid_: 实时缩略图、逐块局部统计

**Clarity（清晰度） / Texture（纹理）**:
基于 Pre-pass `2.0%` 与 `0.3%` 短边低频引导层的高通限幅（`±0.08`）细节增强；其中清晰度额外叠加 `0.20 * glow` 的光感联动项。
_Avoid_: 锐化（全分辨率小半径反锐化掩模）

**Dehaze（去雾）**:
利用 Pre-pass 全局大气光 $A$ 与下限为 `0.1` 的引导平滑透射率 $t_{\text{low}}$（$\omega \le 0.95$）恢复雾霾画面反差（负值则模拟大气雾效）。
_Avoid_: 对比度、曝光

**Noise Reduction（降噪）**:
Pass C 开头的 `3×3` 单窗口引导滤波亮度平滑（按 `detail` 回混）与 `5×5` 边缘引导 CbCr 色度平滑。
_Avoid_: 磨皮（Portrait 人像频率分离）、加噪（Grain）

**Sharpen（Y 通道锐化）**:
作用于亮度通道、按全清像素定义半径（`0.5..3.0px`）、带阈值门控与梯度边缘蒙版且预留 `(1 - skinMask)` 皮肤区抑制的反锐化掩模。
_Avoid_: 清晰度、纹理

**Pass C（空间细节管线）**:
融合逻辑阶段 ④ 的多级空间处理链（降噪 → 去雾 → 清晰度/纹理 → Y 锐化）；当细节参数与 `glow` 全为 0 时以 0 次 FBO Draw Call 彻底短路。
_Avoid_: 点运算色彩（Pass B）、效果输出（Pass D）

**Skin Smoothing（美肤）**:
Pass C 开头的频率分离阶段：按 `skinMask` 加权压暗高频细节（`smooth`）、保留可调比例的皮肤纹理（`texture`）并把中频 CbCr 拉向其低频均值（`evenTone`）。
_Avoid_: 降噪（Noise Reduction 作用于全图亮度与色度）、滤镜磨皮

**SkinMask（皮肤遮罩）**:
`256×256` 的皮肤权重图；模型就绪时由 6 类分割的 `body-skin ∪ face-skin − hair` 合成，未就绪时退化为 1 类人像前景 + 更严格的 OKLCH 肤色门控，两者都扣除眼、眉、外唇保护多边形。
_Avoid_: 人脸框、蒙版图层

**Face Reshape（面部重塑）**:
在每张人脸的旋转不变局部坐标系上，用 Schaefer MLS 相似变换把瘦脸/大眼/缩鼻/下巴/额头/微笑六个滑杆转成 `128×128` 位移网格（最多 5 张脸，含图像边框与脸周 1.8× 不动的锚点）。
_Avoid_: 人脸变形滤镜、2D 贴纸

**Body Reshape（美体）**:
按人像掩码与画布腰部/髋部引导横线执行的「瘦腰 + 拉腿」位移场；拉腿在髋线以下应用 `C¹` 连续纵向逆映射，画幅比例保持不变。
_Avoid_: 拉长腿滤镜、人体变形

**uWarpTex（统一形变纹理）**:
把面部重塑、美体与液化三份 `128×128` 位移网格逐格相加后上传的单张 `GL_RG16F` 纹理，Pass A 几何阶段只采样一次。
_Avoid_: 液化纹理、位移贴图（指代单项而非合成结果）

**PortraitModel（人像模型包）**:
随 APK 内置的 `face_landmarker.task` 与 `selfie_segmenter.tflite`，加上首次进入人像面板时按需下载并经 SHA-256 校验的 `selfie_multiclass_256x256.tflite`。
_Avoid_: 插件、模型文件（指代整套分发方案时）

### AI 工具

**RawDenoiseSpec（降噪分块规格）**:
线性降噪引擎的几何参数三元组 `tile / overlap / step`，只有 `STANDARD 448/64/384` 与 `LOW 256/64/192` 两档；三者都是 16 的倍数，避免触发模型内部的补边节点，tile 原点在源坐标上全局锚定。
_Avoid_: 分辨率档、tileSize 设置

**HighlightHeadroomGuard（高光余量保护）**:
逐像素的源域保护权重 `w_hl = 1 - smoothstep(0.92, 1.0, peak)`（`peak = max(r,g,b)`，线性且已乘 `autoBrightGain`）。`peak ≥ 1.0` 时 `w_hl = 0`，让模型无法把大于 1.0 的高光余量压成 1.0；深阴影用对称的 `w_lo` 地板避免被"编"出灰雾。
_Avoid_: 高光恢复、HDR 合成、色调映射

**AutoHighIsoGate（高感自动门槛）**:
主界面 RAW 直出的分流判据：`AUTO_HIGH_ISO` 模式下仅当 `effectiveIso ≥ threshold` 才启用 AI 降噪；低于门槛直接跳过推理，因为模型没有"关闭"模式，`cond ≈ 0` 仍会改动画面。
_Avoid_: ISO 阈值、噪声门限

**AiModel（按需 AI 模型）**:
经多镜像下载器或 SAF 本地导入、按字节数与 SHA-256 校验后落盘于 `<filesDir>/models/` 的端侧推理权重包，绝不随安装包内置，只在用户进入对应工具并触发操作时创建会话。
_Avoid_: 内置插件、缓存文件、随包模型

**MirrorSource（镜像源）**:
一个可提供**字节与摘要可校验**模型文件的具体 URL；只有通过字节数 + SHA-256 双校验后才算"可用源"，列表非空不代表可下载。
_Avoid_: 备用下载、任意链接、镜像列表

**SourceGone（源已下线）**:
镜像返回 404/410 等永久性缺失状态；与网络故障区分，用户动作是"换镜像或本地导入"，不是"重试"。
_Avoid_: 网络错误、下载失败

**InpaintVariant（消除模型变体）**:
由 ONNX 输入签名决定的执行形态：`GENERATOR_FIXED_512`（float32 `input` `[1,4,512,512]`，旧 generator 导出）或 `PIPELINE_UINT8`（uint8 动态 `image` + `mask`，上游 pipeline 导出）。判定只看文件签名，不看目录条目或文件名。
_Avoid_: 模型版本、模型格式、模型大小

**PaintBudget（涂抹预算）**:
由设备档位与精细/快速档推导的单次运行上限——单 tile 裁切边长（`STANDARD` 1024 / `LOW` 768）与单批 tile 数（`STANDARD` 96 / `LOW` 24）。超过预算即自动切批，**永不作为拒绝理由**；大面积涂抹只会让批数与耗时增加。
_Avoid_: 涂抹上限、大小限制、消除范围过大

**ProgressiveCommit（渐进提交）**:
每完成一批 tile 即把该批 patch 追加进 `EditGraph.inpaint` 并提交一次独立撤销事务（**一批 = 一个撤销步**）。取消或后续批次失败时保留已完成批次，画布只保留覆盖未完成 tile 的笔迹，用户重跑时无需补涂已修复区域。
_Avoid_: 增量保存、自动保存、全局一次性提交

**SubjectMask（主体蒙版）**:
单张照片的主体前景概率图及其关联参数：原背景 / 透明去背 / 纯色换底 / 背景虚化 / 前后景独立调色；端侧 v1 由 MODNet + 分块 GuidedFilter + FMGE 驱动。
_Avoid_: 人物贴纸、皮肤遮罩（`SkinMask` 专指美肤区域）

**InpaintPatch（消除补丁）**:
记录于原始图像空间（pre-crop）的有序局部涂抹修复资产：归一化外接框 + 无损局部 RGB 补丁 + 羽化掩码，独立于后续几何与调色，绝不进入 `Preset` 或 `CopyMask`。模型变体由运行时签名探测决定，并按 **单 tile 粒度**产出一个 patch（单 patch ≤ 单 tile 裁切边长），不再按连通域合并成大补丁。
_Avoid_: 破坏性涂改、液化网格

**SkyLayer（换天空层）**:
天空区域概率图、天空素材引用（程序化基准 / 用户 SAF 导入 / CC0 下载包，对应 `SkyAssetType` 的 `PROCEDURAL` / `CUSTOM` / `PACK`）以及前景色彩协调与地平线融合参数的组合。程序化基准由 `ProceduralSkyPreset` 的四个解析式预设（`clear_blue`、`sunset_glow`、`blue_hour`、`warm_dusk`）提供，占 0 KB；重光照按 Pre-pass 一次性统计的 OKLab 均值差在 Pass B 执行。
_Avoid_: 天空滤镜

**CloudEditLayer（云端编辑层）**:
由 P4 BYOK 云端端点返回的非破坏性像素结果层，挂载于 Post-Pass A / Pre-Pass B 空间并绑定 `geometryDigest`，支持不透明度与局部掩码羽化，绝不进入 `Preset` 或 `CopyMask`。
_Avoid_: 云端原图、派生副本

**CloudModel（云端模型条目）**:
某个 Provider 下的一个模型条目，独立声明自己的能力集合；同一 Provider 共享端点与凭据，条目本身不持有任何密钥。计入 `CloudEditLayer` 的来源标注，但不参与分层与合成规则。
_Avoid_: Provider 能力、模型硬编码清单、模型即 Provider

**ModelCapability（模型能力声明）**:
挂在某个 Provider 模型条目下的能力集合：可执行任务（整图 / 涂抹 / 换背景）、掩码语义（硬蒙版 / 软语义 / 无蒙版）、输入输出形态与上限、安全要求与工作流要求。路由按任务与能力筛选候选，不按品牌或模型名硬编码。能力未声明（`capability` 为空）时该条目可以保存与手动选中，但在确认支持该任务前不得实际使用，也不进入自动候选。
_Avoid_: 品牌能力、猜测能力、服务端承诺、Provider 套餐、模型列表

**CloudModelTarget（请求模型）**:
一次请求解析出的 Provider + 模型组合，包含仅对本次生效的跨 Provider 手动选择；它不改变已保存的默认模型，也不改变活动 Provider。
_Avoid_: 默认模型、当前 Provider、全局选择

**LayerSplit（主体/背景双层）**:
一张静态照片的分层编辑口径：主体（整体，不拆人/物/多对象）与背景各为一层，两层各自保存独立的改图结果；用户可单独选中一层改图，另一层保持不变，重开照片后两层结果仍在。仅支持这两层。
_Avoid_: 多图层、PSD 图层、对象级分割、视频分层

**LayerTarget（改图层）**:
被选中、将承接下一次分层改图的目标层（主体或背景）。它是当前选择状态而非编辑参数，切换它不改变任何已生成的像素结果。
_Avoid_: 图层、活动图层、蒙版选区

**RelightProposal（补光提案）**:
换背景之后可选的「人物补光」所产出的**纯光照参数**：整体曝光、相对白平衡偏移与受光方向梯度，取值有固定上界。它由额外一次云端补光请求的返回值按**固定蒙版内**的区域统计估计而来，绝不携带模型像素；最终主体像素由本地 `RelightComposer` 从**用户即将接受的背景候选合成**中的主体像素乘上有界增益得到，因此身份、形体、衣物与皮肤纹理不被重绘。补光与主请求共用同一套安全预检（确认的 profile / model / endpoint 变化、任务能力、真实尺寸 / 格式 / 字节上限），上传、统计与预览回贴共用同一个经 Pass A 映射的固定蒙版与源方向；补光层的固定蒙版绑定写在独立的 `fixedMaskRef` 字段，`maskRelPath` 只表示厂商混合蒙版。
_Avoid_: 重绘人脸、模型补光结果、风格化光照、复用 maskRelPath 承载固定蒙版

**RelightPreview（补光预览）**:
补光请求完成后的候选状态：背景结果与补光主体层同时以预览呈现、均未写入编辑记录。接受 → 背景 + 补光作为**一步撤销**提交；拒绝 → 仅提交背景；失败或取消 → 不提交任何层，已有主体与背景保持原样。未开启补光时换背景仍是原来的立即提交路径。
_Avoid_: 自动应用补光、半套光效、两步撤销

### 设置

**SettingsCategory（设置分类）**:
一级设置页的一行目标，也是二级详情页的渲染单位，取值为 `TETHER` / `EDITOR` / `AI` / `STORAGE` / `ABOUT` 五个（云端不在此枚举，一级行直达既有的 `CloudSettingsActivity`）。每行只带"图标 + 标题 + 一行只读摘要 + 箭头"，摘要不得触发磁盘 I/O 或推理。
_Avoid_: 设置分组、标签页、Tab

**DiagnosticReport（诊断报告）**:
面向机型排障的离线 `.zip` 产物，包含显式白名单环境头与实时全量 USB 拓扑（`environment.txt`）以及写盘前已脱敏的常驻双文件滚动 USB/PTP 协议轨迹（`ptp-log.txt`，上限 512 KB）。通过设置页「关于与诊断」中的「另存为」或「分享」零权限产出，区别于把照片写入系统相册的 `Export（导出）`。
_Avoid_: 照片导出、应用全量日志、遥测上报
