# 云端改图（BYOK）使用与边界说明

> **状态：仅 PR 分支，未发布。** 本文对应提交 `49a62c6`（`v0.4.0` 之后 19 个提交，未被任何 tag 包含）。
> 其中火山方舟适配器只做过代码级核验，**未用真实账户、真实密钥、真实照片跑过**。请勿据此对外宣称"已支持"。

---

## 1. 这是什么

PhotoSync 的云端改图是纯 BYOK：没有官方后端，请求从手机直连你自己配置的端点，结果回写为可继续调色的"云端层"，不覆盖原图。

- 外发前会自动**剥离 EXIF/GPS** 并把长边缩到 **≤ 2048 px**（`CloudUploadSanitizer`）。
- 上传文件名固定为 `upload.jpg` / `mask.png`，不含本地路径或相机原始文件名。
- 生成结果只是编辑器里的一个图层，可再调色、可撤销。

## 2. 入口与总开关

| 位置 | 说明 |
| --- | --- |
| 设置 → 云端增强 | 进入"云端生成式增强（BYOK）" |
| 页首开关 | **默认关闭**；关闭时连"连通性测试"都会被拦下 |
| 编辑器 → AI → 云端 | 真正发起改图；首次会弹隐私与费用告知 |

## 3. 配置单位是"服务 + 模型清单"

同一个服务（一个 Base URL + 一份凭据）下可以保存**多个模型**，每个模型**单独声明能力**；换模型不必重填地址或密钥（`CloudModelCatalog`、`CloudModelConfigCodec`）。

每个模型要声明：

- **任务**：整图 / 涂抹 / 换背景（可多选）
- **掩码语义**：硬蒙版 / 软语义 / 无
- **长边上限、字节上限、输入/输出格式**，以及"输出可带透明通道"等可选声明

### 未知能力一律不发送

这是本版的硬规则，不是提示：

- 没声明能力的模型**可以保存、可以显示**，但**不参与自动选择**；手动选中也**不会发出请求**。
- 界面原文：`能力未知（可保存，不参与自动选择；手动选中时不会发送）`
- 代码：`CloudModelPreflight.blockersOf(capability == null) → CAPABILITY_UNKNOWN`；服务层在**构建命令前、上传暂存前、拿到真实暂存字节后**各校验一次（`CloudRequestPreflight`），任何一项不过都在发包前拒绝。

## 4. 四类服务怎么填

| 服务（界面名称） | Base URL | 模型名 | 真实请求 | 连通性测试 |
| --- | --- | --- | --- | --- |
| `OpenAI 兼容` | `https://api.openai.com`（或同形状网关） | 你账号可用的图像模型 | `POST {base}/v1/images/edits`，multipart：`model`/`prompt`/`n=1`/`image`＋可选 `size`/`mask`；`Authorization: Bearer`（填了自定义认证头则只用它） | `GET {base}/v1/models` |
| `Gemini Interactions` | `https://generativelanguage.googleapis.com`（**不是** `aiplatform.googleapis.com`） | AI Studio 里可用的图像模型 | `POST {base}/v1beta/interactions`，头 `x-goog-api-key` + `Api-Revision: 2026-05-20`，body 含 `store:false`、`response_format`、可选 `background:true` | `GET {base}/v1beta/models` |
| `火山方舟（Seedream）` | `https://ark.cn-beijing.volces.com`（**不含 `/api/v3`**） | 方舟控制台复制的模型 ID | `POST {base}/api/v3/images/generations`，JSON：`model`/`prompt`/`image`(base64 data URL)/`response_format:"b64_json"`＋可选 `size` | `GET {base}/api/v3/models` |
| `ComfyUI（自建）` | 反代地址或 `http://192.168.x.x:8188` | 不需要（模型在工作流里） | `/upload/image` → `/upload/mask` → 按节点 ID 注入 → `/prompt` → `/history/{id}` → `/view` | `GET {base}/system_stats` |

既有 ComfyUI 字段（工作流 JSON、图像/提示词/掩码/负向/种子节点 ID、局域网明文开关）保持不变。

### 掩码的真实语义

- **OpenAI**：硬蒙版。同尺寸 PNG，透明像素为可编辑区（≤4 MB）。
- **Gemini**：无二值蒙版。涂抹只会变成一句"其余部分保持不变"的提示词约束，界面会提示不保证严格像素边界。
- **火山方舟**：无 mask 参数。涂抹区域被**在本地**换算成提示词里的 `<bbox>x1 y1 x2 y2</bbox>`（0–999 归一化），**蒙版图片本身不上传**（`ArkRegionMarker`）。这仍然是语义定位，不是像素契约。
- **ComfyUI**：由你的工作流决定。

## 5. "连通性测试"不是真实改图

测试只发一个**只读**请求（上表最后一列），只判断能否拿到 2xx。它**不能**证明：

- 这个模型名在你的账号下是否存在/已开通；
- 账号是否有该图像接口的权限、是否还有额度；
- ComfyUI 的工作流与节点 ID 是否正确、显存是否够。

真正的编辑请求只在你点"生成"时发出。

## 6. 方舟：能做什么，不能宣称什么

**已实现（代码级）**：Seedream 的**普通整图/带坐标提示的改图**——即 `POST /api/v3/images/generations` 这一条路径。

**未验证**：真实账户是否开通、模型 ID 是否可用、30 MB 输入上限之外的账号限制、审核拒绝的实际命中率、`/api/v3/models` 探测端点是否真实存在（代码里只把它当作"host + key 可达"的探测）。

**未集成，勿宣称**：

- 方舟的**原生图层拆分**（`layer_decomposition`，1 张底图 + 多张透明层）**没有接入**，应用里没有对应字段、没有 UI、也没有消费图层的逻辑。
- **主体/背景两层编辑**的发布门槛**未满足**：相关工单（能力调研、两层不变契约、按能力路由、重开/导出验收）**全部仍是 open**；代码里 `LayerSplit` 只出现在注释中，没有实现。
- 因此：可以描述"方舟已支持普通改图（未测试）"，**不能**描述"已支持分层改图"。

## 7. 补光是另一次请求

换背景后可选择"预览补光"，它是**独立的一次额外请求**：

- 会**再次上传**当前画面与主体蒙版；
- 有**单独的确认弹窗**（"补光是独立于换背景的额外一次请求……可能产生额外费用"）；
- 只接受背景、或放弃本次背景，都是合法路径；
- 补光单独走同一套 preflight：模型必须声明支持"涂抹"任务、有掩码通道、输出格式可解码（`CloudModelPreflight.relightIssueFor`）。

## 8. 水印

- 本版**没有主动禁用任何水印**：方舟请求体不传 `watermark` 字段，按官方默认（右下角"AI 生成"）保留。
- Gemini 生成物一律带 SynthID，无法通过参数移除。
- 若将来要关闭方舟水印，属于产品/合规决策，需要单独确认，不要在文档里预先承诺。

## 9. 测试纪律（请务必遵守）

- **禁止**用真实凭据、真实照片做验证：任何"跑通验证"请用假 Key + 本地假端点或本地 ComfyUI stub。
- 需要核对线上行为时，只核对**请求形状**（路径、头部、body 字段），不要提交真实图像内容。
- 凭据只存本机（AndroidKeyStore AES-256-GCM，密文在 `noBackupFilesDir/byok/credentials.bin`）；日志只输出 `scheme://host:port`。

## 10. 常见错误（发包前就该被拦下）

| 提示 | 原因 | 处置 |
| --- | --- | --- |
| 能力未知（…手动选中时不会发送） | 模型没声明能力 | 在模型清单里补声明任务/掩码/上限 |
| 模型不支持该任务 / 无掩码通道 | 声明与请求形态不匹配 | 换模型，或改用整图模式 |
| 上传超过声明的长边/字节上限 | 声明上限低于 2048 px 清洗结果 | 调高声明或换模型（清洗上限不可绕过） |
| 提供方配置已变更 | 确认单之后改了端点/模型/提供商 | 重新确认后再发 |
| 401/403 | Key 错、未开通、Gemini 旧 Key 未加限制 | 换 Key；Gemini 旧 Key 去 AI Studio 加 `Restrict to Gemini API only` |
| 429 | 限流/额度 | 按 `Retry-After` 等待，不要连点（会重复计费） |
| 超时 | 生成慢 | 不会自动重试；Gemini 可开 background 轮询 |

## 11. 官方链接（2026-12-08 校验可访问）

- OpenAI 密钥：<https://platform.openai.com/api-keys> ｜ 图像编辑端点：<https://platform.openai.com/docs/api-reference/images/createEdit> ｜ 图像指南：<https://platform.openai.com/docs/guides/image-generation>
- Gemini API Key：<https://ai.google.dev/gemini-api/docs/api-key> ｜ 创建入口：<https://aistudio.google.com/apikey> ｜ 图像生成/编辑：<https://ai.google.dev/gemini-api/docs/image-generation>
- 火山方舟 API Key：<https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey> ｜ Base URL 与鉴权：<https://ark.volcengine.com/region:cn-beijing/docs/base-url-and-authentication> ｜ 图片生成 API：<https://www.volcengine.com/docs/82379/1541523> ｜ 模型列表：<https://www.volcengine.com/docs/82379/1330310>
- ComfyUI 服务端路由：<https://docs.comfy.org/development/comfyui-server/comms_routes>

## 12. 代码指针

`editor/src/main/java/cn/devcxl/photosync/editor/cloud/` 下：`CloudProviderKind`（四类）、`CloudModelCatalog`/`CloudModelConfigCodec`/`CloudModelPreflight`（模型清单与能力门禁）、`CloudRequestPreflight`/`CloudEditConfirmation`（确认与二次校验）、`OpenAiEditProvider`、`GeminiEditProvider`、`ArkEditProvider`、`ArkRegionMarker`、`ComfyUiEditProvider`/`ComfyUiHttpClient`、`CloudRelightService`（补光）、`CloudNetworkPolicy`（HTTPS/私网/拒重定向）、`ByokSecretStore`（密钥）。
界面文案：`app/src/main/res/values/strings_cloud_settings.xml`、`editor/src/main/res/values/strings_ai_cloud.xml`。

## 13. 未验证清单

1. 方舟真实账户的模型开通、可用模型 ID、限流与审核结果——**未测**。
2. `/api/v3/models` 探针端点是否真实存在——**未取证**。
3. 各模型在 OpenAiEditProvider / GeminiEditProvider 上的真实可用性、价格、配额——**未测**。
4. 分层（主体/背景两层）能力——**未实现、未集成**，发布门槛未满足。
5. 补光在真实端点上的效果与额外费用——**未测**。
