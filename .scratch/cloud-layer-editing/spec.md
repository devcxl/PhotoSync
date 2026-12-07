# 分层改图实施规范（主体 / 背景双层，BYOK 云端）

> 实施工单：[BYOK 云端分层改图（主体 / 背景两层）功能规格](issues/05-byok-layer-editing-feature-spec.md)

> **状态**：规划完成，可交接实施。本文件是实施入口，只给落点、顺序与门禁；每条决策的完整理由见下方四张工单，不在此复述。

## 1. 目标

在既有纯 BYOK 云端编辑能力之上，让**静态照片**支持「主体整体」与「背景」两层各自的改图：可独立选中改图，另一层保持不变，重开照片仍保留；相册只导出合成单图。

## 2. 决策来源（四张工单）

| 工单 | 锁定的内容 |
| --- | --- |
| [豆包 Seedream/Seedance、OpenAI 与 Google 官方静态图编辑与分层能力边界调研](issues/01-seedream-seedance-openai-google-static-edit-capability-research.md) | 三家均无「mask + 未选层逐像素不变」的硬保证；原生透明/拆图输出也替代不了客户端回贴；Seedance 为纯视频模型 |
| [两层遮挡与「未选层逐像素不变」契约](issues/02-two-layer-occlusion-and-untouched-layer-contract.md) | 轮廓固定；硬保护区合成阶段像素一致 + 半透明固定 alpha；缺蒙版/失配拒绝；联动光照需预览确认；两层确认原子一步撤销 |
| [按 Provider 能力路由与降级](issues/03-capability-routing-and-degradation.md) | Provider→多模型→能力集合；按任务筛选、能力未知不可用；确认后才发照片并列端点/模型/费用；不重试不绕审核 |
| [分层改图的重开保留与导出验收](issues/04-reopen-and-export-acceptance.md) | Schema v3 + Room v4 不迁移；GC 引用集扩展；残缺资产按层降级；离线 0 网络；JVM/真机验收矩阵与门禁 |

## 3. 范围

- **做**：静态照片两层、云端改图（BYOK）、重开/导出、离线可用。
- **不做**：分层交付（PSD / 压缩包 / 多文件）、多对象拆分、视频、官方后端与账号计费。

## 4. 术语

以 `CONTEXT.md` 为准：`LayerSplit`、`LayerTarget`、`ModelCapability`、`CloudEditLayer`、`SubjectMask`、`Bake`。新增术语先进 `CONTEXT.md`，再进代码。

## 5. 代码落点

| 职责 | 落点 |
| --- | --- |
| 图模型（Schema v3、`cloudLayers`） | `editor/.../domain/EditGraph.kt`（`cloudLayer` → `cloudLayers: List<CloudEditLayerRef>`） |
| 编解码与兼容 | `EditGraphJsonCodec.kt`、`EditGraphJsonDecoder.kt`（缺失回落默认；旧 `cloudLayer` 映射为单元素） |
| 持久化 | `RoomEditStore.kt`、`PhotoEditEntity.kt`；`AppDatabase` **保持 v4** |
| 资产 | `AiAssetStore.kt`：`CLOUD_LAYER` / `CLOUD_MASK` 已存在，**必须扩展 `referencedRelativePaths()` 遍历全部层** |
| 渲染挂载 | `EditorRenderCoordinator.syncCloudLayer()`、`CloudLayerBlender`、Post-Pass A / Pre-Pass B |
| 烘焙 | `BakeExporter.stageCloudLayer()` → `BakePassChain.setCloudLayer()`；单图输出经 `MediaStoreGallerySink` |
| 几何守卫 | `CloudGeometryDigest`、`EditorUndoController.parameterGuard` |
| 路由与配置 | `CloudProviderConfigStore`（多模型）、`CloudEditService`、`CloudNetworkPolicy` |
| 层资产清理 | `AiAssetStore.deletePhotoAssets()` / `collectOrphanAssets()` + `ActivePhotoEditRegistry` |

## 6. 实施切片

- **S1 持久化与渲染**：Schema v3 + 兼容解码 + 双层渲染与烘焙跳过逻辑；GC 引用集扩展先于入口开放。
  - 完成判据：04 矩阵 JVM 1–6、9、10 绿。
- **S2 路由接入**：层选择 → 任务/能力筛选 → 确认单（端点/模型/输入/费用）→ 请求 → 回贴落层。
  - 完成判据：JVM 8 绿；跨家仅本次生效；不重试不绕审核有测试。
- **S3 交互与验收**：联动光照预览确认、原子撤销、几何失配逐层确认单。
  - 完成判据：JVM 7 绿 + 真机 1、2、6 通过。

## 7. 兼容与迁移

- Room **不升版**：两层只进 `graph_json`；`schema_version` 列由 `RoomEditStore` 跟随 `EditGraph.schema` 写入。
- v2 → v3：无 `cloudLayers` 但有 `cloudLayer` 时映射为唯一元素；两者皆无则为空列表。
- 高版本防护：读到高于当前 `CURRENT_SCHEMA_VERSION` 的图，提示「该照片含新版本编辑」，不静默回写覆盖。
- 不使用 `fallbackToDestructiveMigration()` 作为迁移手段。

## 8. 门禁与校准

- **G1**：04 的 JVM 1–10 全绿 → 允许合并。
- **G2**：真机 1（硬保护区 0 差异）、2（飞行模式 0 外发）、6（逐层几何确认单）通过，且真机 3（24MP/60MP 内存与耗时）有实测数据 → 才允许分层入口默认可见。
- **阈值**：由 3 台设备（低/中/高档各一）实测后回写 04 再冻结；在此之前任何文档不得出现具体毫秒/内存/PSNR 通过线，也不得宣称已通过。
- 若硬保护区无法 0 差异：回 02 改度量口径，不放宽验收文案。

## 9. 风险与回归点

- **GC 删层**：`referencedRelativePaths()` 未扩展就开放双层 → 第二层资产被当孤儿删除。S1 必须先修。
- **旧版 App 回写**：v3 图被旧版保存会丢层字段；依赖 `schema` 判定做防护。
- **几何改动**：层与 framing 强绑定，任何 Pass A 参数写入必须过 `parameterGuard`。
- **降级不可见**：残缺资产、失配、能力缺失都必须对用户可见，禁止静默整图重绘。
- **导出一致性**：预览与烘焙共用同一融合接缝；列带边界需真机差分验证。

## 10. 不做

分层交付格式、多对象分层、视频、官方推理后端、端侧新增分层模型、内置分层 workflow。
