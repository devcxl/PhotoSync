# 分层改图的重开保留与导出验收

Type: grilling
Status: resolved
Assignee: orchestrator
Claimed: 2026-12-07 (orchestrator，用户确认口径)
Parent: [PhotoSync 静态照片主体/背景两层云端改图路线地图](../map.md)
Blocked by:
- [两层遮挡与「未选层逐像素不变」契约](02-two-layer-occlusion-and-untouched-layer-contract.md)
- [按 Provider 能力路由与降级](03-capability-routing-and-degradation.md)
Blocks: none

## Question

把「重开保留」与「导出」变成可验收的定义，避免只停留在主观观感（须覆盖 [02](02-two-layer-occlusion-and-untouched-layer-contract.md) 的原子一步撤销、硬保护区「相同输入像素一致而非逐字节」与拒绝条件；质量阈值由本工单的真机验收给出，不沿用虚构数值）：

1. **持久化模型**：两层的像素结果、选区、Provider/模型标识、`geometryDigest`、不透明度与羽化如何进入 `EditGraph`？是新增两级 `CloudEditLayer`、还是引入 `LayerSplit` 容器？是否需要 Schema 版本升级，旧版（单层 `CloudEditLayer`）照片如何读取而不丢编辑？
2. **重开一致性**：重开后预览像素、选中层状态、长按 Before/After（相机原片 vs 两层合成）是否与关闭前一致？允许的重开前后像素差异容差是多少，用什么度量（显示域 PSNR/最大绝对差）？
3. **几何冲突**：Pass A 几何改动（裁剪/旋转/透视/液化）使 `geometryDigest` 失配时，沿用既有确认单是「整体移除两层」还是「逐层询问」？取消几何改动后两层必须完整保留。
4. **导出**：全分辨率列带烘焙如何逐层合成？JPEG 与保留 Alpha 的 PNG（透明去背）分别如何处理两层？EXIF 写回沿用既有 `Bake` 规则；导出结果与预览的一致性用什么金标用例锁定。
5. **失败与半完成态**：请求失败、取消、仅一层完成时，重开与导出分别应呈现什么；撤销栈粒度与既有 `ProgressiveCommit` 是否一致。
6. **资产回收**：层资产沿用内容寻址与离线 GC；删除照片、撤销或替换某层后，孤儿资产何时可回收。

## 交付物

- 验收清单，明确区分「JVM 可测」与「必须真机复验」两类条目，每条给出可判定的通过条件（数值容差、断言对象）。
- 持久化字段清单与迁移/兼容结论；若判定需要 Schema 升级，说明对既有 Room v4 表结构的影响面（不写实现）。
- 指出哪些条目依赖 [两层遮挡与「未选层逐像素不变」契约](02-two-layer-occlusion-and-untouched-layer-contract.md) 的最终数值，避免重复定义。

## Answer

标注：**[用户]** 用户确认；**[继承]** 沿用既有实现或规范（附核查依据）；**[默认]** 本轮定的可推翻默认。核查基于当前代码（HEAD `6814a14`）。

### 1. 交付形态
- **[用户]** 应用内保留两层（主体 / 背景）结果；相册只导出**合成单图**，不做分层交付（无 PSD、压缩包或多文件）。
- **[用户]** 断网重开后仍可查看并导出**已确认**的结果。
- **[用户]** 原片永不改写。
- **[继承]** 合成与烘焙沿用 `BakeExporter` + 列带管线；`subject.bgMode = TRANSPARENT` 输出透明 PNG，其余输出 Baseline JPEG；相册写入由 app 侧 `MediaStoreGallerySink` 完成。
- **[默认]** 两层同时存在时「背景层在下、主体层在上」合成；单层结果互不覆盖。

### 2. 序列化与 Room 向后兼容（核查结论）
- 事实：`photo_edits` 只有 `graph_json TEXT` + `schema_version INTEGER`（Room v4、`exportSchema = false`）；JSON 由 `EditGraphJsonCodec` 手写编码、`EditGraphJsonDecoder` 解码，**缺失字段一律回落中性默认**，未知键被忽略。
- 结论：承载两层只需把 `EditGraph` 升到 **Schema v3**（`CURRENT_SCHEMA_VERSION` 2 → 3），**不需要 Room 迁移**；`RoomEditStore` 会把新 `schema` 写回 `schema_version` 列。
- **[默认]** v3 用 `cloudLayers: List<CloudEditLayerRef>` 承载；解码时若 `cloudLayers` 缺失但旧 `cloudLayer` 存在，映射为该列表的唯一元素，旧单层结果不丢失。
- **[默认]** 旧版本 App 读到 v3 JSON 会忽略 `cloudLayers` 并在再保存时丢掉两层字段：以 `schema` 判定，遇到高版本图时提示「该照片含新版本编辑」，不静默回写。
- 不做：不改 `AppDatabase.version`（仍 4）。注意既有 `fallbackToDestructiveMigration()` 仍在，本轮不触发，也不得借此绕过迁移。

### 3. 资产、残缺与 GC
- 事实：`AiAssetStore` 已内容寻址（`filesDir/edits/<photoId>/<kind>_<sha256>.png`，已有 `CLOUD_LAYER` / `CLOUD_MASK` 类型）；但 `referencedRelativePaths()` **目前只收集单个 `cloudLayer`**。
- **[默认]** 先扩展 `referencedRelativePaths()` 遍历全部层——否则离线 GC 会把第二层文件当孤儿删除。这是启用双层的前置条件，不是优化项。
- **[默认]** 残缺资产（缺失 / SHA-256 不符 / 超 64 MiB）→ 该层不参与渲染与导出，其余层与基础编辑照常（沿用 `CloudLayerLoad.NotApplied` 的降级语义），不阻断打开与导出。
- **[默认]** 打开时发现层资产不可用：保留图记录并在层条目标记「资产缺失，可重新生成」，不自动删除记录。
- **[继承]** `Delete` 走 `deletePhotoAssets(photoId)` 整目录删除；离线 GC 跳过 `ActivePhotoEditRegistry` 中的照片与正在烘焙的照片。

### 4. 几何冲突
- 事实：`CloudGeometryDigest` 覆盖 Pass A 全部几何输入；`BakeExporter.stageCloudLayer` 与预览在摘要不符时跳过该层；`EditorUndoController.parameterGuard` 在几何写入前拦截。
- **[默认]** 两层共用同一几何摘要（同一 framing）；失配时沿用既有确认单，粒度改为**逐层**：取消 → 几何改动不生效；移除 → 只移除失配层、保留未失配层，且移除为一步撤销。
- 不做：不自动把层像素重投影到新几何。

### 5. 离线（0 网络）与确认
- 事实：预览与烘焙都在本地（GL + `filesDir`），`BakeExporter` 不发起网络请求；重开只读 `graph_json` 与本地资产。
- **[用户]** 断网重开可查看并导出已确认结果。
- **[默认]** 验收要求：飞行模式冷启动 → 打开照片 → 两层合成渲染 → 长按对比原片 → 导出，全程 0 次外发。断言方式用测试替身（fake provider / `CloudEditService` 桩）计数，或抓包；`CloudNetworkPolicy` 只是守卫，不自带计数。
- **[默认]** 未确认或半完成的请求结果不落盘为层，重开只呈现已确认状态。

### 6. 撤销与确认粒度
- **[继承]** `EditorUndoController` 一次参数写入 = 一步撤销；`parameterGuard` 负责几何拦截。
- **[用户]** 两层一起确认（背景 + 联动光照）→ **原子一步撤销**。
- **[默认]** 单层改图各自一步撤销；撤销恢复到该次确认前的层状态（含被替换的旧层）。

### 7. 验收矩阵（门禁，不是结论）
每条给判定对象与通过条件；**没有真机数据前一律记 `pending`，不得写成通过**。

JVM（CI 可跑）：
1. v2 → v3 解码：旧 `cloudLayer` 迁移为单元素 `cloudLayers`，其余中性，`isIdentity()` 行为不变。
2. v3 往返：编码→解码逐字段相等；缺字段回落默认。
3. 未知字段容错：注入未知键不抛异常、不改已知字段。
4. GC 引用集：两层资产都在 `referencedRelativePaths()`；移除一层后其资产变孤儿、另一层保留。
5. 残缺资产：篡改字节使 SHA 不符 → 该层 `NotApplied`，其余层仍 Ready。
6. 几何失配：改 crop/rotate 后 `CloudGeometryDigest.matches == false`，烘焙跳过该层而导出仍成功。
7. 原子撤销：一次两层确认只产生一条 undo 记录，撤销后回到确认前状态。
8. 离线守卫：打开与导出路径的 provider 调用计数恒为 0。
9. 合成顺序：两层同时存在时结果 = 背景层 + 主体层覆盖。
10. 导出单图：一次 `Bake` 只产出 1 个相册条目，无附加文件。

真机（必须实测）：
1. 像素一致性（依 [02](02-two-layer-occlusion-and-untouched-layer-contract.md)）：相同输入两次合成，硬保护区最大绝对差 = 0；**不做 JPEG 逐字节断言**。
2. 断网重开导出：飞行模式全流程 0 外发（抓包或代理日志为空）。
3. 24MP / 60MP 峰值内存与耗时：只记录实测值，不设通过线直到数据齐。
4. 列带接缝：两层融合在 band 边界无可见接缝（目视 + 差分图留证）。
5. 透明 PNG（`bgMode = TRANSPARENT`）与两层共存时的 alpha 正确性。
6. 几何失配确认单：逐层移除与取消两条路径的真实交互。

门禁与校准（不伪造阈值）：
- **[默认]** G1：JVM 1–10 全绿，才允许合并实现。
- **[默认]** G2：真机 1、2、6 通过且 3 有实测数据，才允许把分层入口对用户默认可见。
- **[默认]** 校准：真机 3/4 的阈值由首批 3 台设备（低/中/高档各一）实测决定，回写本工单后再冻结；在此之前任何文档不得写具体毫秒、内存或 PSNR 通过线。
- **[默认]** 若实测做不到硬保护区 0 差异，回到 02 改「不变」的度量口径，而不是放宽验收文案。

### 8. 未决
- 无阻塞性设计未决。唯一开放项是**质量阈值本身**，由 G2 与校准路径承接，不作为待决策项。
- 范围外：分层交付格式、多对象、视频、官方后端，见地图 Out of scope。

