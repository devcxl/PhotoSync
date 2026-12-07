# 豆包 Seedream/Seedance、OpenAI 与 Google 官方静态图编辑与分层能力边界调研

Type: research
Status: resolved
Assignee: subagent/research-cloud-layer-capabilities
Claimed: 2026-12-07 (research worktree `research/cloud-layer-capabilities`, 不推送)
Verified: 2026-12-07 — 仅核查一手官方文档，未调用任何付费 API
Research branch: `research/cloud-layer-capabilities` (`a94cd1f`) → `docs/research/2026-12-07-cloud-layer-capabilities.md`
Parent: [PhotoSync 静态照片主体/背景两层云端改图路线地图](../map.md)
Blocked by: none (可立即开始)
Blocks:
- [两层遮挡与「未选层逐像素不变」契约](02-two-layer-occlusion-and-untouched-layer-contract.md)
- [按 Provider 能力路由与降级](03-capability-routing-and-degradation.md)

## Question

围绕「静态照片只有主体整体与背景两层、可独立选中改图、未选层保持不变、重开保留」这一目标口径，需要用一手官方来源（文档、API reference、模型卡、更新日志）查清以下事实，并明确标注核实日期与文档版本：

1. **豆包 / 火山方舟（Seedream vs Seedance 的边界）**：
   - Seedream 当前在售版本的图像编辑接口形态（指令编辑 / 图生图 / 局部重绘），是否接受二值 mask？mask 的语义是「可编辑区」还是「保留区」？
   - **Seedance 是否为纯视频生成模型**，是否存在任何静态图编辑能力？它能否被误当作静态图分层编辑路径使用（需要明确否证或确认）。
   - 官方文档给出的输入分辨率区间、输出尺寸、参考图数量上限、单次请求是否只返回整图，是否提供 alpha/透明通道或图层化输出。
   - 是否官方承诺「未编辑区域保持不变」，或只能通过提示词约束；有无官方推荐的分层/合成工作流。
   - BYOK 可用性（个人 API Key 能否直连）、计费单位、内容审核拒绝的返回形态、模型名与版本退役节奏（结论必须支持「不硬编码模型名」）。
2. **OpenAI**：
   - `POST /v1/images/edits` 当前在售模型与 mask 语义（沿用 `alpha = 0` 为可编辑区还是已变更），是否保证未编辑区域像素不变。
   - 输出尺寸/格式、是否支持透明背景、组织验证或额度门槛、审核拒绝与超时的错误形态。
3. **Google**：
   - Gemini 原生图像编辑（Interactions / 图像输出模型）与 Imagen 编辑接口各自的能力：是否支持 mask、多轮编辑的跨轮一致性、输出分辨率上限、是否返回 alpha。
   - 是否存在「只改指定区域、其余保持不变」的官方保证，还是仅语义约束（对应既有 `SOFT` 结论是否仍成立）。
4. **三家共性结论（供后续契约复用）**：
   - 单次请求能承载「只改主体」或「只改背景」到什么程度；返回整图时客户端必须回贴的必然性。
   - 区域外漂移（未选层被重绘/改色/轻微位移）的公开证据或实测数据；若只能实测，给出可复现的最小请求样例。
   - 各家的上传体积/长边上限，与既有 `≤ 2048 px` 清洗口径是否冲突。

## 交付物

- 结论写入本工单 `## Answer`，并注明每条事实的官方来源链接与核实日期；无法从一手来源确证的点必须显式标为「未知」，不得用推测填充。
- 输出一张「Provider × 能力」矩阵草稿（mask 模式、是否保证未选层不变、透明度、分辨率/体积上限、异步、BYOK 门槛），作为 [按 Provider 能力路由与降级](03-capability-routing-and-degradation.md) 的输入。

## Answer

完整一手取证（含原文引用、逐条问题回答、可复现最小请求样例、未知项清单、来源表）见调研分支 `research/cloud-layer-capabilities` 的 `docs/research/2026-12-07-cloud-layer-capabilities.md`（commit `a94cd1f`；读取：`git show a94cd1f:docs/research/2026-12-07-cloud-layer-capabilities.md`）。核实日期 **2026-12-07**，全部结论来自厂商一手文档，**未发起任何付费 API 调用**（实测漂移类判断一律标为未实测）。

### 关键结论

1. **没有任何一家提供「给 mask、返回整图、未选区域像素不变」的硬保证**；OpenAI 与 Google 的官方文档都**明确把合成责任交给客户端**：
   - OpenAI：「Masking with GPT Image is entirely prompt-based. The model uses the mask as guidance, but may not follow its exact shape with complete precision.」+「**If part of an image must remain pixel-identical, composite the approved edit into the original.**」
   - Google（Imagen 编辑 Limitations）：「The model generates pixels at its own resolution … might have small changes that weren't in the original image. **To perfectly preserve the image, we recommend blending the generated image with the input image using the mask.** Typically, if the input image resolution is 2K or higher, blending … is required.」
2. **火山 Seedream 没有 mask 入参**。`POST /images/generations` 全量 Body 参数中不存在 `mask`；局部编辑只能靠 prompt 内 `<point>`/`<bbox>`（0–999 归一化）或图上手绘标记，属语义定位（SOFT）。「保持不变」只能用 prompt 声明。
3. **火山是唯一提供原生分层输出的 provider，但语义是「拆图」而非「改一层」**：`layer_decomposition=true` → 1 张底图 + 最多 99 层（Seedream-5.5）/ 16 层（5.0-pro/flash），每层透明 PNG，带 `z_index`、`bounding_box.absolute|normalized`、`name`/`description`（5.5 另有富文本 OCR）。但底图按 `size` 档位重新生成，官方示例提示词要求「自然补全移除动物后的区域」→ **底图 ≠ 原图像素子集**，不能用来绕过「未选层逐像素不变」。
4. **Seedance 是纯视频模型，可明确否证**：任务类型只有文生视频/首帧/首尾帧/参考生视频/视频编辑/视频延长，入口 `POST /contents/generations/tasks`（异步 + 轮询），产物 mp4/mov；唯一静态产物是可选尾帧 jpeg。任何配置下都不能作为静态图分层路径。
5. **「不硬编码模型名」得到支持**：OpenAI `gpt-image-1` 已于 2026-10-23 关停（当前默认 `gpt-image-2.6-sunburst`）；Google `gemini-2.5-flash-image` 已标 legacy、推荐迁往 `gemini-nano-banana-2.1`，且 **Imagen 全线「shut down」/ 进入 Vertex 下线迁移表**（建议 2026-06-30 前迁移）；火山图像模型**不在 LTS 名单**（LTS 仅覆盖两个文本模型），按 EOM→EOS 下线，模型列表已出现「即将下线 / 已停止新购」标记。
6. **透明度与分辨率**：原生 alpha 输出——火山 Seedream-5.5 支持（文生图 + 图生图，输入无需 alpha）、OpenAI 支持（`background: transparent` + png/webp）、Google **未知**（文档无 alpha 参数，未能抓到原文断言）。分辨率：火山档位 1K/1.5K/2K（像素上限 8294400，16:9 可达 3840×2160）；OpenAI ≤3840×2160（宽高 16 整除、比例 1:3–3:1）；Google 1K/2K/4K。既有 `≤2048px` 清洗口径与三家输入上限兼容，唯一新增约束是火山要求**最小总像素 921600**（512×512 会被拒）。
7. **风控风险（非必拒）**：火山为输入图定义了审核错误码 `InputImageSensitiveContentDetected.PrivacyInformation`（400，含义「输入图片可能包含真人」）等，含人像的请求**存在被判拒的可能**（触发条件、命中率与阈值均未公开，不能按「真人必拒」设计）；因此「人像换背景」主用例必须显式设计拒绝/降级与重试引导路径。OpenAI 为 `image_generation_user_error` + `moderation_blocked` + `moderation_details{moderation_stage,categories}`。

### Provider × 能力矩阵（草稿，供 [按 Provider 能力路由与降级](03-capability-routing-and-degradation.md) 引用）

| 维度 | 火山 Seedream 5.5 / 5.0 系列 | OpenAI GPT Image 2.x | Google Gemini（Nano Banana） | 火山 Seedance |
| --- | --- | --- | --- | --- |
| mask 入参 | 无（坐标/框选 prompt） | 有（PNG、同尺寸、含 alpha；**alpha=0 = 可编辑区**） | 无（仅语义遮罩） | 不适用 |
| 官方保证未选层不变 | 否（自述「像素一致性」，教程口径为「增强一致性 + prompt 约束」，无容差） | **明确否**（prompt-based，建议 composite 回原图） | 否（语义编辑；Imagen mask 端点已下线） | 不适用 |
| 原生透明输出 | 是（5.5：文生 + 图生；5.0：图生仅 1 张带 alpha 输入） | 是（受支持模型 + png/webp） | 未知 | 否 |
| 原生分层输出 | 是（1 底图 + ≤99 / ≤16 透明层，含 bbox/z_index；底图重绘补洞） | 否（整图） | 否（整图） | 否 |
| 分辨率 / 体积上限 | ≤30MB、≤36M px；档位至 2K（像素上限 8294400） | png/webp/jpg <50MB；≤3840×2160 | inline ≈20MB body；1K/2K/4K | ≤30MB、请求体 ≤64MB |
| 异步 | 同步 | 同步（可 stream + partial） | 同步 | **异步任务 + 轮询/回调** |
| BYOK 门槛 | 个人 API Key + 控制台开通模型；5.5 IPM 50 | 个人可用；可能需 Organization Verification | 个人 API Key 可用 | 需开通且**余额 >200 元**或资源包 |

### 未知 / 未验证项（不得用推测填充）

- Google Gemini 是否支持透明背景/alpha 输出：**未知**（当前文档无相关参数，未抓到否定断言）。
- Google 审核拒绝的错误码与响应形态：**未取证**。
- 火山图层拆分的质量下限（最小层数、bbox 精度、层间重叠处理）：**未知**。
- 火山「保持未编辑区域像素一致性」的达成率与容差（sRGB/线性域、量化漂移阈值）：**无文档、未实测**——需按报告 §1.9 的请求样例与度量口径实测。
- OpenAI mask 体积上限在同一站点存在 4MB 与 50MB 两种表述、格式要求（仅 PNG vs 同格式）亦不一致：**未知哪处权威**，工程上按最严实现。
- 三家对「人像换背景」的实际审核通过率：**未知**，实测必需。

### 验证状态

- 已完成：一手文档核查（火山方舟 8 篇、OpenAI 3 篇、Google 4 篇，均于 2026-12-07 抓取）+ 交叉比对既有 `docs/research/2026-11-26-byok-cloud-edit-protocols-and-security.md` 的旧结论（本次更新了三处：Imagen 已下线、OpenAI mask 体积/格式冲突、火山原生分层能力）。
- 未做：任何 API 实测（付费调用被禁止）、真机/客户端合成验证。
