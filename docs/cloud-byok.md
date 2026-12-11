# 云端改图（BYOK）使用与边界说明

> **状态：PR 中的实验功能，未发布。** 本文对应提交 `89301db`。
> 其中主体/背景两角色云端编辑已经接入 `EditGraph`、合成器、预览与导出链路，**已有部分设备验证（见 §13），但云端主路径（真实 Key / 真实端点）与若干关键项仍未验证**；火山方舟适配器也只做过代码级核验，**未用真实账户跑过**。在拿到完整证据前，不要对外宣称"已支持/已发布"。
>
> 分层入口由独立开关 `cloud_layered_editing` 控制：**默认关闭**，且与 BYOK 总开关 `cloud_enabled` **互相独立**。打开 BYOK 不会自动打开分层入口；关闭 BYOK 也不会改掉分层开关已存的值。

---

## 1. 这是什么

PhotoSync 的云端改图是纯 BYOK：没有官方后端，请求从手机直连你自己配置的端点，结果回写为可继续调色的"云端层"，不覆盖原图。

- 外发前会自动**剥离 EXIF/GPS** 并把长边缩到 **≤ 2048 px**（`CloudUploadSanitizer`）。
- 上传文件名固定为 `upload.jpg` / `mask.png`，不含本地路径或相机原始文件名。
- 生成结果回写为云端层（可指定为主体层或背景层），可再调色、可撤销，不覆盖原图。

## 2. 入口与总开关

| 位置 | 说明 |
| --- | --- |
| 设置 → 云端增强 | 进入"云端生成式增强（BYOK）" |
| 页首开关 | **默认关闭**；关闭时连"连通性测试"都会被拦下 |
| 设置 → 云端增强 → 实验功能：分层改图（默认关闭） | 独立开关 `cloud_layered_editing`。开启后编辑器才会出现主体/背景目标、方舟原生拆图与补光入口；关闭后已保存的分层结果仍可重开、离线预览、导出，旧的单层编辑不受影响 |
| 编辑器 → AI → 云端 | 真正发起改图；首次会弹隐私与费用告知 |

## 3. 配置单位是"服务 + 模型清单"

同一个服务（一个 Base URL + 一份凭据）下可以保存**多个模型**，每个模型**单独声明能力**；换模型不必重填地址或密钥（`CloudModelCatalog`、`CloudModelConfigCodec`）。

每个模型要声明：

- **任务**：整图 / 涂抹 / 换背景（可多选）
- **掩码语义**：硬蒙版 / 软语义 / 无
- **长边上限、字节上限、输入/输出格式**，以及"输出可带透明通道"等可选声明
- **最大拆分图层数**：只对"拆图"任务生效（未勾选拆图时即使填了也按空处理）；留空表示由服务商默认；勾选拆图后填非正整数会被表单校验直接拦下（`CloudModelForm`）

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

- **OpenAI**：应用侧把该适配器标为 `硬蒙版`，但这只是**应用自己的能力分类，不是厂商的硬保证**。`mask` 是输入提示：OpenAI 官方文档仍写明蒙版引导是 prompt-based、不保证精确贴合形状；要求"未选区域像素不变"必须在客户端合成。
- **Gemini**：无二值蒙版。涂抹只会变成一句"其余部分保持不变"的提示词约束，界面会提示不保证严格像素边界。
- **火山方舟**：无 mask 参数。涂抹区域被**在本地**换算成提示词里的 `<bbox>x1 y1 x2 y2</bbox>`（0–999 归一化），**蒙版图片本身不上传**（`ArkRegionMarker`）。这仍然是语义定位，不是像素契约。
- **ComfyUI**：由你的工作流决定；没有接蒙版节点时只能整图改。

> 局域网明文：应用内有"允许局域网明文 HTTP"开关 + 私网校验，但那只是应用自己的策略判断。`targetSdk 36` 且应用清单未声明 `usesCleartextTraffic` / `networkSecurityConfig`，Android 平台对明文 HTTP 一律拒绝，所以 `http://私有IP:8188` **会被平台策略拦下，应用内开关不能绕过平台策略**。当前可行的做法是在前面放一个 HTTPS 反代（自签证书还需在设备上信任），或者等后续版本在平台层显式放行明文流量。

### 两角色（主体 / 背景）编辑：同一 PR 的实验功能

- 数据模型：`EditGraph` 的 `cloudLayers` 保存层集合，每层带 `LayerRole`（`SUBJECT` / `BACKGROUND`）；旧版本留下的层是 `UNSPECIFIED`，渲染器**不会**从"有层"推断成前景。编辑器里有「主体层 / 背景层」目标选择（`editor_cloud_target_*`）。
- 合成：`CloudLayerSetCompositor` 用同一份固定 `SubjectMask` 把两角色融回一个 Post-Pass A 层；拿不到固定蒙版、蒙版被换、几何帧不一致或资产校验失败时**不合成**（`NO_FIXED_MASK` / `MASK_CHANGED` / `GEOMETRY_MISMATCH` / `ASSET_INVALID`）。
- 链路：预览（`PostPassAFrameRenderer` / `EditorPreviewSession`）与导出（`BakeExporter` / `BakeFrameFactory`）都已接这条合成结果。
- 仍然只是实验：功能未发布；设备证据目前只覆盖 UI 门控、模型声明显示与 20 MP 导出链路（见 §13），云端生成，以及发丝、半透明、大幅位移、主体占满画面仍未验证。"能选两层"不等于"未选层像素不变"。

### 分层结果的边界

- **几何冲突（裁剪 / 旋转 / 透视 / 液化）**：每层都绑定在生成时的画幅上，改动几何时先逐层校验。若有层不匹配，对话框会**列出具体会被移除的层**（主体层 / 背景层 / 旧单层），只有两个选择：**移除这些层并应用新几何**，或**取消几何改动**。这里**没有**"只保留某一层"的选项 —— 两层同时失配时，被保留下来的那层同样已经错位，保留它只会误导用户。
- **原子撤销**：接受补光时，背景与补光作为**一步撤销**写入（撤销一次即回到换背景之前的图）；拒绝补光只保留背景，同样只产生一步。两条路径都不会留下半应用的补光。
- **透明导出**：透明 PNG 只属于既有的"主体抠图"路径 —— 只有 `subject.bgMode = TRANSPARENT` 时导出才选 PNG（`BakeOutputNaming`），云层结果默认走 JPEG。**云层叠加 + 透明去背的组合未验证**，本文不把它算作已支持。
- **更高版本的编辑图**：若某张照片的编辑由更新版本的 App 保存（`schema_version` 列或 JSON 里的 `schema` 高于当前 `CURRENT_SCHEMA_VERSION`），编辑器会提示"该照片含新版本编辑"并退出，既不加载也不写回；保存层（`RoomEditStore`）同样拒绝覆盖这种行；冷启动的 AI 资产 GC 会**整目录跳过**该照片，避免删掉新版本仍引用的资产。

## 5. "连通性测试"不是真实改图

测试只发一个**只读**请求（上表最后一列），只判断能否拿到 2xx。它**不能**证明：

- 这个模型名在你的账号下是否存在/已开通；
- 账号是否有该图像接口的权限、是否还有额度；
- ComfyUI 的工作流与节点 ID 是否正确、显存是否够。

真正的编辑请求只在你点"生成"并确认发送后发出。

## 6. 方舟：能做什么，不能宣称什么

**已接入（本 PR；真实账户与真实端点未验证）**：Seedream 的**普通整图改图**，以及带坐标提示的局部改图——即 `POST /api/v3/images/generations` 这一条路径。

**未验证**：真实账户是否开通、模型 ID 是否可用、30 MB 输入上限之外的账号限制、审核拒绝的实际命中率、`/api/v3/models` 探测端点是否真实存在（代码里只把它当作"host + key 可达"的探测）。

**原生拆图是另一项独立能力，别混为一谈**：

- 方舟的**原生图层拆分**（`layer_decomposition`，1 张底图 + 多张透明层）与上面的普通改图是两回事。它只有在**该版本提供拆图入口**、并且**所选模型具备对应的拆图能力声明**时才可能可用；是否可用以所选模型的能力声明与该版本开关为准，不要假定它可用，也不要把普通改图当成分层结果。
- **普通改图 ≠ 拆图**：整图改图返回的是一张图，不会给你可独立编辑的层。
- 拆图能力目前只依据模型的能力声明与版本开关门槛判断，**真实账号下的实际效果尚未验证**。

## 7. 补光是另一次请求

换背景后可选择"预览补光"，它是**独立的一次额外请求**：

- 会**再次上传一次完整图片**（当前候选画面）；**是否同时上传蒙版取决于所选服务**：OpenAI 传同尺寸 PNG 蒙版，Gemini 不传（软语义），火山方舟不传（只把选区写成提示词里的 `<bbox>`），ComfyUI 取决于工作流里有没有蒙版节点。
- 有**单独的确认弹窗**（"补光是独立于换背景的额外一次请求……可能产生额外费用"）；
- 只接受背景、或放弃本次背景，都是合法路径；
- 补光单独走同一套 preflight：模型必须声明支持"涂抹"任务、有掩码通道、输出格式可解码（`CloudModelPreflight.relightIssueFor`）；
- 补光结果按固定 `SubjectMask` 从**本地原图**回贴，不使用模型重绘的人脸。

## 8. 水印

- 本版**没有主动禁用任何水印**：方舟请求体不传 `watermark` 字段，按官方默认（右下角"AI 生成"）保留。
- Gemini 生成物一律带 SynthID，无法通过参数移除。
- 若将来要关闭方舟水印，属于产品/合规决策，需要单独确认，不要在文档里预先承诺。

## 9. 关于测试与费用

- 维护者这边的验证**不使用真实 Key、不使用真实照片**：一律用假 Key + 本地假端点 / 本地 ComfyUI stub，并只核对请求形状（路径、头部、body 字段）。
- 你自己用真 Key 实调**可能产生费用**（按各厂商当期计费），建议在控制台先设额度上限与告警；超时与失败不会自动重试，但重试由你决定，重复点击会重复计费。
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
两角色链路：`editor/src/main/java/cn/devcxl/photosync/editor/domain/EditGraph.kt`（`cloudLayers` / `LayerRole` / `LayerTarget`）、`editor/src/main/java/cn/devcxl/photosync/editor/render/CloudLayerSetCompositor.kt`（合成与失败状态；`BASE_ONLY` 为角色层集被拒但健康旧单层仍渲染，逐角色降级见 `inspectDetailed().problems`）、`render/PostPassAFrameRenderer.kt`、`render/EditorPreviewSession.kt`、`export/BakeExporter.kt`。
版本与保护：`editor/src/main/java/cn/devcxl/photosync/editor/domain/EditGraphVersionGate.kt`（高版本闸门，读路径与写路径共用同一判定）、`app/src/main/java/cn/devcxl/photosync/data/NewerSchemaPhotoIds.kt`（冷启动资产 GC 的跳过名单）、`editor/src/main/java/cn/devcxl/photosync/editor/ui/CloudGeometryGuard.kt`（几何冲突检测，只移除失配层）、`ui/CloudDialogs.kt`（列出被移除层名的冲突弹窗）、`ui/EditorRelightFlow.kt`（`acceptRelight`：背景 + 补光一步撤销）。
界面文案：`app/src/main/res/values/strings_cloud_settings.xml`、`editor/src/main/res/values/strings_ai_cloud.xml`。

## 13. 验证状态

### 已取得设备证据

设备：Redmi Note 11T Pro（型号 22041216C），Android 14，debug APK，App 版本 v0.4.0，WiFi adb。

1. 覆盖安装成功、启动正常；`mobile_list_crashes` 无记录；前台稳定在 `MainActivity`。
2. 分层开关 `cloud_layered_editing` 默认关闭；先开分层、后开 BYOK 后，分层仍保持开启、BYOK 独立开启，两者互不联动。
3. 分层开启后云端面板出现「单层 / 主体层 / 背景层」；选「背景层」出现「换背景后预览补光」，选「主体层」该入口消失。
4. 未配置 Provider 时云端面板内容不显示；保存一个测试模型后，模型名与能力摘要（整图 / 涂抹 / 换背景、硬蒙版）显示正确。
5. 20 MP 导出：`BakeExporter FULL_RESIDENCY 6000×3368`，28 个列带，本次实测约 5.4 秒；相册只新增 1 条 `Pictures/PhotoSync/IMG_0779_edited.jpg`（3,260,692 字节），无 `.pending-*`、无第二份副本；原片 `IMG_0779.JPG` 4,536,061 字节，mtime/ctime 仍为 2026-11-30，本次导出未写入；导出窗口 app 进程无 E 级日志。
6. `photos.uri_string` 指向导出件的 MediaStore id 是既有「导出后回链」行为（`MainActivity` 在导出成功后更新），不是原片文件被改写；原片路径在 `photos.path`。

### 仍未验证

1. 列带接缝的目视检查——只确认了 28 个列带，**未看放大图**。
2. 透明去背 PNG 的 Alpha 正确性（含云层叠加 + 透明去背的组合）——**未验证**。
3. 飞行模式 0 外发——**未抓包**。
4. 60 MP 与 24 MP 的内存峰值 / 耗时——本次只有 6000×3368 的耗时（约 5.4 秒），其余**未测**。
5. 真实 Key / 真实端点的云端生成（确认单之后的路径）：OpenAI / Gemini / 方舟三家账号都**未跑过**，方舟 `/api/v3/models` 探针也**未取证**。
6. 方舟原生拆图的真实效果——**未测**。
7. 补光的真实效果——**未测**。
8. 高版本编辑图防护的跨版本实测——**未测**（目前只有 JVM 单元测试）。
9. 真实 Activity / MediaStore 重开的端到端验证——本次只确认了导出后 `photos.uri_string` 回链，**没有杀进程后从相册/编辑器重开验证两层与选中状态**，**未测**。
