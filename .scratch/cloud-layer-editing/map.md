# PhotoSync 静态照片主体/背景两层云端改图路线地图

Labels: wayfinder:map

## Destination

在既有纯 BYOK 云端编辑能力之上，为 **静态照片** 锁定「主体整体 + 背景」两层、可独立选中改图、且重开照片后仍保留的分层编辑口径：查清豆包 Seedream / Seedance、OpenAI、Google 三家官方静态图编辑与分层能力的真实边界，敲定两层遮挡与「未选层不变」契约、按 Provider 能力的路由与降级规则、以及重开与导出的验收标准，收敛为一份零待决、可直接交接实施的分层改图技术规范。已产出 [分层改图实施规范](spec.md)（实施入口，细节引用四张工单）。

## Notes

- **领域**：Android 相机伴侣与非破坏性图像编辑器（`app` + `editor` + `libraw`，`minSdk 24` / `compileSdk 36`，GLES Pass A–D + `BakeExporter` 列带烘焙，XML + ViewBinding，无 Jetpack Compose）。分层改图最终要挂在 `EditGraph` 的 Post-Pass A `CloudEditLayer` 挂载点与全分辨率烘焙链路上。
- **必读材料与 Skill**：
  - 领域词汇表：`CONTEXT.md`（本轮新增 `LayerSplit` / `LayerTarget` 两条术语）
  - 既有云端契约与安全边界：[P4 云端生成式能力（BYOK / ComfyUI）接口契约、安全存储与隐私边界规范](../ai-tools/wayfinder/07-byok-cloud-provider-contract-and-privacy-boundary.md)、[P4 编辑器云端生成闭环（CloudEditLayer、首次隐私告知与几何冲突守卫）](../ai-tools/issues/09-p4-editor-cloud-layer-and-geometry-guard.md)
  - 主体蒙版与资产层：[P1 主体蒙版（MODNet + 分块 GuidedFilter + FMGE）与去背/换底垂直切片](../ai-tools/issues/05-p1-subject-mask-modnet-cutout-and-backdrop.md)、[非破坏性 AI 资产层、EditGraph 扩展与渲染/导出管线挂载点规范](../ai-tools/wayfinder/05-non-destructive-ai-assets-and-editgraph-v2-spec.md)
  - 协议事实底稿：[BYOK 云端生成式图像编辑协议、ComfyUI 接入与客户端安全事实调研](../ai-tools/wayfinder/03-byok-cloud-edit-protocols-and-security-research.md)
  - 推进工单时按类型查阅 Skill：`research`（官方能力边界事实调研）、`grilling` + `domain-modeling`（契约与路由决策）。
- **已确认的范围约束**：
  - **只做静态照片的两层**：主体（整体，不拆人/物/多对象）与背景各为一层；用户可独立选中任一层改图，另一层必须保持不变；重开照片后两层结果与选中状态仍保留。
  - **不做多对象拆分，不做视频**（含 Seedance 一类视频模型）。
  - **不变性口径（已由 [两层遮挡与「未选层逐像素不变」契约](issues/02-two-layer-occlusion-and-untouched-layer-contract.md) 锁定）**：轮廓固定（不移动人物、不改长发、不补洞）；「未选层不变」= 本地合成阶段硬保护区相同输入像素一致 + 半透明区固定 alpha 混合，**不承诺 JPEG 逐字节或跨设备一致**；唯一例外是换背景时**经单独预览确认**联动人物光照（仅光照，不含身份/形体/纹理）。缺失或不可用蒙版、比例失配一律拒绝，绝不暗中整图重绘。
  - **沿用既有纯 BYOK 与零后端**：默认关闭、用户自带 API Key 或自建端点，PhotoSync 不新增任何官方推理中转；复用既有 `CloudEditProvider` 抽象以及凭据加密、EXIF 清洗管线，不重新设计协议引擎。
  - **非破坏性**：原始照片永不改写，分层结果作为外置资产纳入 `EditGraph` 生命周期。
  - **纯规划模式**：本图只做决策与规范，不写生产代码；四张工单关闭后由 [分层改图实施规范](spec.md) 交接实施。
  - **用名字引用**：叙述与索引中始终用「工单标题 + 相对链接」引用工单，绝不使用裸编号。
- **外部前置（不在本图内关闭）**：BYOK 协议引擎、密钥存储、EXIF 清洗、`CloudEditLayer`、`SubjectMask` 的落地实现均来自 `ai-tools` 地图；本图只在其上追加分层口径。

## Decisions so far

<!-- 索引：每个已关闭工单一行，足以判断相关性，然后顺着链接放大看工单保存的细节 -->

- [豆包 Seedream/Seedance、OpenAI 与 Google 官方静态图编辑与分层能力边界调研](issues/01-seedream-seedance-openai-google-static-edit-capability-research.md): 三家均无「给 mask、未选层逐像素不变」的硬保证，唯二的原生透明/分层输出（火山拆图、OpenAI 透明整图）也替代不了客户端回贴合成，Seedance 已否证为纯视频模型。证据（分支 `research/cloud-layer-capabilities`）：`git show a94cd1f:docs/research/2026-12-07-cloud-layer-capabilities.md`。
- [两层遮挡与「未选层逐像素不变」契约](issues/02-two-layer-occlusion-and-untouched-layer-contract.md): 轮廓固定（不移动人物/不改长发/不补洞），主体层取 `SubjectMask` 前景、背景层取补集；选中层基于当前合成，未选层用改图前当前合成回填；「不变」正式化在本地合成阶段——硬保护区相同输入像素一致、半透明按固定 alpha 混合，不承诺 JPEG 逐字节一致；缺失/不可用蒙版或比例失配一律拒绝、绝不暗中整图；换背景可**单独预览确认**后联动人物光照（仅光照，不含身份/形体/纹理），联动被拒或失败不动已有主体；背景+联动两层一起确认时原子一步撤销，额外请求须先告知费用。
- [按 Provider 能力路由与降级](issues/03-capability-routing-and-degradation.md): 多 Provider / 每家多模型 / 每模型多能力且可手动换模型；候选按任务与能力筛选，能力未知可配置但不得实际用于该任务，`NONE` 按任务判断，确认后才发照片。
- [分层改图的重开保留与导出验收](issues/04-reopen-and-export-acceptance.md): 应用内保留两层、相册只出合成单图；`EditGraph` 升 Schema v3（`cloudLayers` 列表）且 **Room 仍为 v4 无需迁移**，旧 `cloudLayer` 映射为唯一元素；GC 的 `referencedRelativePaths()` 必须先遍历全部层，残缺资产按层降级不阻断；几何失配逐层移除、一步撤销；离线重开与导出 0 网络；JVM 10 项 + 真机 6 项为门禁，阈值待真机校准、不预设通过线。

## Not yet specified

<!-- 在范围内但暂时还无法成工单的迷雾；随前沿推进而毕业 -->

无。四张工单全部关闭，原「分层质量阈值」迷雾已毕业为 [分层改图的重开保留与导出验收](issues/04-reopen-and-export-acceptance.md) 的门禁 G2 与真机校准路径；未决只剩阈值数值本身，等真机数据，不构成待决策设计。

## Out of scope

<!-- 被判定在目的地之外的工作；关闭，永不毕业 -->

- **多对象 / 多主体独立分层（人、车、天空、地面各自成层）**：范围锁定为主体整体与背景两层，对象级分割不在本次目的地内。
- **视频与动态素材编辑**：本图只处理静态照片；把 Seedance 一类视频生成模型纳入静态图分层路径同样排除。
- **官方托管云端推理后端、账号体系与计费/配额**：延续纯 BYOK 与零服务端原则。
- **端侧重训或新增分层分割模型**：复用现有 `SubjectMask`（MODNet + 分块 GuidedFilter），不在本图内引入新权重。
- **在地图阶段直接落地生产代码**：本图只消除设计迷雾并收敛分层口径，实施在交接后进行。
