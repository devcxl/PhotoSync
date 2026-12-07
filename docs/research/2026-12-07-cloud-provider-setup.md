# PhotoSync 云端生成式增强（BYOK）用户配置指南

- 适用版本：当前主工作树（`master`）内置的 `CloudSettingsActivity` / `editor/cloud` 实现
- 撰写日期：**2026-12-07**（代码指针与官方链接均于该日核对）
- 适用读者：想用自己的账号把「编辑器 → AI → 云端」跑通的用户
- 本文不提供任何凭据、不代替官方计费/合规文档，也**不承诺**任何模型在你的账号下可用

> **先说结论**：PhotoSync 当前只内置三类适配器——`OpenAI 兼容`、`Gemini Interactions`、`自建 ComfyUI`。
> **火山方舟（豆包 Seedream / Seedance）目前不能通过「OpenAI 兼容」配置接入**（原因见 §6），也没有独立适配器；
> Gemini 必须填 **Google AI Studio 的 Gemini API Key** 与 `generativelanguage.googleapis.com`，**不是** Vertex / `aiplatform.googleapis.com`。

---

## 1. 配置入口与总开关

| 位置 | 说明 |
| --- | --- |
| 设置 → 云端增强 | 进入「云端生成式增强（BYOK）」页（`SettingsActivity` → `CloudSettingsActivity`） |
| AI 模型设置页内的云端入口 | 同一页面（`AiModelSettingsActivity` 的「云端生成式增强（BYOK）」入口） |
| 页首总开关 | `cloud_master_title`「启用云端生成式增强（BYOK）」，**默认关闭**；关闭时下发任何请求都会先被拦截（`CloudSettingsActivity.testConnection()` 先判 `store.isCloudEnabled()`） |
| 编辑器内的使用入口 | 编辑器 AI 组 → `AI → 云端`（`AiCloudSpecs.cloudSpecs()`）；首次发起请求会弹隐私与费用告知（`editor/src/main/res/values/strings_ai_cloud.xml` 的 `editor_cloud_consent_*`） |

代码指针：
- 配置读取/写入与「默认关闭」：`editor/src/main/java/cn/devcxl/photosync/editor/cloud/CloudProviderConfigStore.kt`（`isCloudEnabled()` / `setCloudEnabled()`，偏好文件名 `photosync_cloud_providers`）
- 配置表单字段与校验：`app/src/main/java/cn/devcxl/photosync/activity/CloudSettingsFormBinder.kt`
- 三类适配器的构造与必填校验：`editor/src/main/java/cn/devcxl/photosync/editor/cloud/CloudEditProviderFactory.kt`

### 表单字段

| 字段 | 是否必填 | 说明 |
| --- | --- | --- |
| 名称 | 必填 | 仅用于本机显示 |
| 提供商 | 必填 | `OpenAI 兼容` / `Gemini Interactions` / `ComfyUI（自建）` |
| Base URL | 必填 | **只填到 host 根**（不含 `/v1`、`/v1beta`）；应用会自己拼版本路径。界面上限：`cloud_base_url_hint` 已写明「不含 /v1」 |
| 模型名 | ComfyUI 之外必填 | **不会硬编码**，必须填你的账号/网关真实支持的模型名 |
| API Key / 令牌 | 二选一 | 与「自定义认证头」至少给一个；留空表示「保持已保存的值」 |
| 自定义认证头（名称/值） | 可选 | 给自建反代用（如 `Authorization: Basic …` 或 `X-API-Key`）；填了名称就必须填值 |
| ComfyUI 工作流 JSON / 节点 ID | ComfyUI 必填 | 图像节点与提示词节点必填，蒙版/负向/种子节点可选；JSON 上限 512 KB |
| 允许局域网明文 HTTP | 可选 | 仅对**字面量私有 IPv4**生效（见 §8） |
| 使用 background 异步轮询 | 仅 Gemini | 默认开启；提交超时不会自动重试 |

---

## 2. 通用前提：应用会把这些图片发出去

- 上传前会**剥离全部 EXIF/GPS**，并把长边缩到 **≤ 2048 px**（`editor/.../cloud/CloudUploadSanitizer.kt`；面板标题即「BYOK 云端生成（自动剥离 EXIF）」）。
- 上传文件名为固定的无意义名（OpenAI 路径为 `upload.jpg` / `mask.png`），不携带本地路径或原始文件名。
- 应用**没有后端**：请求从手机直连你填的地址；PhotoSync 不经手、不存储你的照片与 Key。
- 结果回写为可继续调色的「云端层」（`CloudEditLayer`），不覆盖原图。

---

## 3. OpenAI 兼容

### 3.1 控制台步骤（OpenAI 官方）

1. 登录 <https://platform.openai.com/api-keys>（组织级密钥页在 <https://platform.openai.com/settings/organization/api-keys>）。
2. 在 Dashboard 选中/创建你的 **Project**；API Key 与用量都归属到具体组织 + 项目（官方文档：请求可用 `OpenAI-Organization` / `OpenAI-Project` 头指定归属，ID 见 <https://platform.openai.com/settings/organization/general>）。
3. 在该项目下创建 **Secret key** 并立即复制（只显示一次）。
4. 配置计费/额度上限（Billing），避免误跑大图把额度打穿。
5. 若控制台提示需要验证：按 <https://help.openai.com/en/articles/10910291-api-organization-verification> 完成 **组织/身份验证**。部分图像模型可能要求先完成验证（官方图像生成指南原文：「you may need to complete the API Organization Verification … before using GPT Image models」）。

### 3.2 App 里填什么

| 字段 | 值 |
| --- | --- |
| 提供商 | `OpenAI 兼容` |
| Base URL | `https://api.openai.com` |
| 模型名 | 从你的账号可用模型里选。文档确证存在的示例：`gpt-image-2.6-flare`、`gpt-image-2.6-sunburst`（默认模型为 `gpt-image-2.6-sunburst`）；`gpt-image-1` **已于 2026-10-23 关停**，不要填。**你账号是否已开通某个具体版本，本文无法确认** |
| API Key | 第 3.1 步生成的 Key |
| 自定义认证头 | 一般留空；只有走自建反代时才填 |

### 3.3 应用真实发出的请求

来自 `editor/src/main/java/cn/devcxl/photosync/editor/cloud/OpenAiEditProvider.kt`：

```
POST {BaseURL}/v1/images/edits          ← EDITS_PATH
Authorization: Bearer <API Key>         ← 若有自定义认证头，则改用它，不再发 Authorization
Accept: application/json
Content-Type: multipart/form-data

字段：model、prompt、n=1、image=upload.jpg(image/jpeg)
可选：size、mask=mask.png(image/png)
```

- 图片上限 **50 MB**；mask 上限 **4 MB**，且必须与上传图**同尺寸**、透明像素为「可编辑区」（`MAX_IMAGE_BYTES` / `MAX_MASK_BYTES` / `MASK_SIZE_MISMATCH`）。
- 读超时 **120 s**，**超时不会自动重试**（避免重复计费）。
- 响应优先读 `data[0].b64_json`；若只给 `url`，仅允许 HTTPS 下载，且响应体硬上限 32 MB。

### 3.4 兼容网关

适配器只认「OpenAI 形状」的网关：`{BaseURL}/v1/images/edits` + `Authorization: Bearer`。
- 可以：自建/第三方 **OpenAI-compatible** 网关（路径与 multipart 字段与 OpenAI 一致）。
- **不建议/未验证**：Azure OpenAI（其路径是 `/openai/deployments/{deployment}/images/edits?api-version=…`，与上面的拼接方式不一致，本适配器无法表达）。

---

## 4. Gemini（Google AI Studio Key，**不是** Vertex）

### 4.1 控制台步骤（Google 官方）

1. 打开 <https://aistudio.google.com/apikey>（文档页：<https://ai.google.dev/gemini-api/docs/api-key>）。
2. 需要时先 **Import projects**（AI Studio 默认不显示你所有 Cloud 项目；Dashboard → Projects → Import projects）。
3. **Create API key**。注意官方当前策略：
   - **2026-05-28 起，AI Studio 新建的 Key 默认是 `auth key`**（绑定服务账号）；
   - Gemini API 会**拒绝「未加限制的 standard key」**，请在 AI Studio 里对旧 Key 点 **Add restrictions → Restrict to Gemini API only**。
4. 需要付费层就配 Billing（<https://ai.google.dev/gemini-api/docs/billing>）；免费层/付费层与配额都由项目决定。

### 4.2 App 里填什么

| 字段 | 值 |
| --- | --- |
| 提供商 | `Gemini Interactions` |
| Base URL | `https://generativelanguage.googleapis.com` |
| 模型名 | 从 AI Studio / 官方图像生成文档选。文档确证存在的示例：`gemini-nano-banana-2.1`、`gemini-3.1-flash-image`、`gemini-3-pro-image`；`gemini-2.5-flash-image` 已被官方标为 legacy。**是否对你的 Key 开放、限额多少，本文无法确认** |
| API Key | AI Studio 生成的 Gemini API Key |
| 使用 background 异步轮询 | 建议保持开启（长任务更稳） |

> ❌ 不要填 `https://aiplatform.googleapis.com`（Vertex / Gemini Enterprise Agent Platform）、不要填 `https://us-central1-aiplatform.googleapis.com`，也不要填带 `/v1beta` 的地址。
> 原因：Vertex 走 OAuth / 服务账号鉴权与另一套资源路径，**AI Studio 的 API Key 不适用于 Vertex**（官方 key 文档把两者分列为 `generativelanguage.googleapis.com` 与 `aiplatform.googleapis.com`；后者要求 IAM/VPC-SC 治理与不同的鉴权方式）。应用也只会拼 `/v1beta/interactions`，填 Vertex 的 host 必然 404/401。

### 4.3 应用真实发出的请求

来自 `editor/src/main/java/cn/devcxl/photosync/editor/cloud/GeminiEditProvider.kt`：

```
POST {BaseURL}/v1beta/interactions            ← INTERACTIONS_PATH
x-goog-api-key: <API Key>
Api-Revision: 2026-05-20                       ← 代码内置常量 GEMINI_API_REVISION
Accept: application/json
Content-Type: application/json

{
  "model": "<你填的模型名>",
  "input": [
    {"type":"text","text":"<你的提示词（有蒙版时会追加『只改指定区域』约束）>"},
    {"type":"image","mime_type":"image/jpeg","data":"<base64>"}
  ],
  "store": false,                              ← 始终关闭服务端留存
  "response_format": {"type":"image","mime_type":"image/jpeg"},
  "background": true                           ← 勾选异步轮询时
}
```

- 轮询：`GET {BaseURL}/v1beta/interactions/{id}`，间隔 1.5 s，总预算 300 s；超时不自动重试。
- 请求体上限 **20 MB**（base64 后的估算值）；图片只支持单张、无二值 mask（`CloudMaskMode.SOFT`，涂抹蒙版只会变成一句「其余部分保持不变」的提示词约束，UI 也会提示「不保证严格像素边界」）。
- 结果从 `steps[].content[]` 中 `type == "image"` 的块读取（REST 原始结构），不依赖 SDK 的 `output_image` 便捷字段。

---

## 5. 自建 ComfyUI（仅在你已有工作流时）

| 字段 | 值 |
| --- | --- |
| 提供商 | `ComfyUI（自建）` |
| Base URL | 例如 `https://comfy.example.com`；局域网可 `http://192.168.1.20:8188`（须勾选「允许局域网明文 HTTP」） |
| 工作流 JSON | ComfyUI 里 `File → Export (API)` 导出后导入，或直接粘贴 |
| 节点 ID | 图像节点、提示词节点必填；蒙版节点决定能否局部重绘 |

- 流程：`/upload/image` → `/upload/mask`（上传后二次校验返回路径，防「静默 200 但没写文件」）→ 按节点 ID 注入 `inputs` → `/prompt` → 轮询 `/history/{prompt_id}` → `/view`。
- 认证：默认无；自建反代请用「自定义认证头」（Bearer / Basic / `X-API-Key`）。

---

## 6. 火山方舟（Ark，北京 region）：为什么现在配不上

### 6.1 官方控制台步骤（供将来适配或用于命令行验证）

1. 注册/登录火山引擎，完成实名；进入方舟控制台：<https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey>。
2. **开通模型服务**（OpenManagement 页开通对应 Seedream 模型），未开通时调用会返回 `404 ModelNotOpen` / `403 OperationDenied.ServiceNotOpen`。
3. 创建 **API Key**（长效 Key）。
4. 记住数据面 **Base URL：`https://ark.cn-beijing.volces.com/api/v3`**，鉴权头 `Authorization: Bearer $ARK_API_KEY`（官方文档：<https://ark.volcengine.com/region:cn-beijing/docs/base-url-and-authentication>）。
5. 图片接口是 **`POST /api/v3/images/generations`**（JSON body，字段含 `model`/`prompt`/`image`/`size`/`background`/`layer_decomposition` 等），**不是** `/v1/images/edits`，且**没有 `mask` 参数**。
6. Model ID 从「模型列表」页复制（例如文档确证的 `doubao-seedream-5-5-261028`、`doubao-seedream-5-0-pro-260628`），**是否对你账号开通未知**。

### 6.2 为什么不能「伪装成 OpenAI edits」

应用只做一件事：`BaseURL + /v1/images/edits`（`OpenAiEditProvider.EDITS_PATH`）与 `BaseURL + /v1/models`（`MODELS_PATH`）。对照 Ark：

| 差异点 | 应用发出的（OpenAI 形状） | Ark 实际要求 |
| --- | --- | --- |
| 路径 | `{BaseURL}/v1/images/edits` | `/api/v3/images/generations` |
| 若把 Base 填成 `…/api/v3` | 实际请求 `…/api/v3/v1/images/edits` | 不存在该路径 → 404 |
| 若把 Base 填成 host 根 | 实际请求 `/v1/images/edits` | Ark 图片接口在 `/api/v3/…` → 404 |
| Body | `multipart/form-data`（`image` 文件 + 可选 `mask`） | `application/json`，`image` 为 URL/Base64 字符串或数组 |
| 局部编辑 | 发送 `mask` 字段 | Ark 参数表**无 `mask`**；局部编辑靠 prompt 内 `<point>`/`<bbox>` 坐标或图上标记 |
| 返回 | `data[0].b64_json` / `url` | 形状相近（`data[].b64_json` / `url`），但请求侧根本不成立 |

结论：**当前版本无法把 Ark 作为 OpenAI 兼容端点使用**，填任何 Base URL 都不会让它成功（最先撞的是 404，其次是 400/参数不支持）。要支持 Ark 必须新增一个独立适配器（属于路由/契约类工单的范围，本文不改代码）。

> 另：Seedance 是**纯视频模型**（异步任务、产物 mp4/mov），与静态图编辑无关，不要尝试接入。

---

## 7. 「连通性测试」到底测了什么

| 提供商 | 测试请求 | 能证明 | **不能**证明 |
| --- | --- | --- | --- |
| OpenAI 兼容 | `GET {BaseURL}/v1/models` + 认证头（`OpenAiEditProvider.testConnection()` → `probeStatus`） | 地址可达、TLS 正常、Key 被网关接受（2xx） | 模型名是否存在、账号是否有 `images/edits` 权限、是否有额度 |
| Gemini | `GET {BaseURL}/v1beta/models` + `x-goog-api-key` + `Api-Revision` | 地址可达、Key 有效（2xx） | 你填的图像模型是否可用、免费层是否够用、是否会命审核 |
| ComfyUI | `GET {BaseURL}/system_stats`（`ComfyUiHttpClient.probeSystemStats()`） | 服务在线、反代/认证通过 | 工作流 JSON 是否有效、节点 ID 是否对、显存够不够 |

三个探测都是**只读**端点，不会生成图片；但「是否计费/计入配额」以各厂商当期规则为准，本文不做保证。真正的编辑请求只有在你点「生成」时才发出。

---

## 8. 密钥与网络安全（应用已做的，以及你该做的）

**应用侧（`ByokSecretStore.kt` / `CloudNetworkPolicy.kt`）**
- Key 用 **AndroidKeyStore 的 AES-256-GCM** 加密，密文写入 `noBackupFilesDir/byok/credentials.bin`（格式 `version | ivLen | iv | ciphertext`），**不进 Auto Backup、不绑锁屏/指纹**；Key 损坏或被系统清理时会删除脏数据并要求你重填。
- 公网端点**强制 HTTPS**；明文 `http://` 只有「勾选允许 + 字面量私有 IPv4 + 解析后仍全为私有/回环」三者同时满足才放行（自建 ComfyUI）。
- 携带认证头的请求**不跟随重定向**（3xx 直接报错），防止 Key 被转发到别的主机；响应体硬上限 32 MB。
- 非密配置（名称/Base URL/模型/节点 ID）存在明文 SharedPreferences（`photosync_cloud_providers`），**密钥不在其中**。
- 日志只输出 `scheme://host:port`，Key 与完整 URL 路径/查询串一律打码（`CloudLogRedaction`）。

**你该做的**
1. 用**项目级/受限**的 Key，不要用组织管理员或全权限主账号 Key。
2. 在控制台设**月度额度上限 + 告警**（三家都支持），把「误点生成」的损失封顶。
3. Key 只在手机本机保存；不要在截图、聊天、Issue 里贴出；怀疑泄露立即在控制台**轮换并禁用旧 Key**。
4. 不要为了省事在 Base URL 里塞 `user:pass@host`——应用会直接拒绝（`EMBEDDED_CREDENTIALS`）。
5. 用别人给的反代/中转时，等于把图片和 Key 交给对方，务必确认其可信。

---

## 9. 常见错误对照表

| 现象 / UI 文案 | 大概率原因 | 处置 |
| --- | --- | --- |
| 「请先开启顶部总开关，再发起任何网络请求」 | 总开关未开 | 打开页首开关 |
| 「认证失败，请检查 API Key 或反代认证头」（401/403） | Key 错/被禁用/项目没权限/Key 未加限制被 Gemini 拒绝 | 重新生成 Key；Gemini 旧 Key 去 AI Studio 加 `Restrict to Gemini API only` |
| 「请求被拒绝：…」（400/404/409/422） | Base URL 多写了 `/v1`、`/v1beta`；模型名不存在；把 Ark/Azure 当 OpenAI 用 | 按 §3/§4/§6 的 Base URL 与请求形状逐项对齐；看状态行右侧的 provider 原始 message |
| 「图片或响应超过大小限制」（413） | OpenAI 图片 >50 MB / mask >4 MB；Gemini 请求 >20 MB | 降低分辨率/改用更小的 mask（应用已按 ≤2048 px 清洗，通常不会触发） |
| 「请求过于频繁，请稍后重试」（429） | 限流/额度耗尽 | 等 `Retry-After` 秒数；检查额度（Ark 图像模型限流按 IPM 计） |
| 「请求超时，已停止且不会自动重试」 | 生成慢 / 网络差 | 不要反复狂点（会重复计费）；Gemini 可开启 background 轮询 |
| 「端点返回了重定向，出于安全考虑已拒绝」 | 网关做了 301/302（如 http→https） | 直接把 Base URL 写成最终 HTTPS 地址 |
| 「域名解析到了私有网络之外」/「公网地址禁止使用明文 HTTP」 | 用了 `http://` 或把域名指向内网 | 改 HTTPS；局域网 ComfyUI 才用明文并勾选允许 |
| 「提供方响应中没有图片」 | 网关返回了别的结构（代理改包/模型不支持图像输出） | 换模型或换网关；用官方文档的示例请求对照 |
| 「蒙版尺寸必须与上传照片一致」 | 自定义流程里 mask 与图尺寸不符 | 让应用生成 mask（涂抹/主体反选），不要手改 |
| 「当前 Gemini 引擎不保证严格像素边界」 | Gemini 无二值 mask | 属正常提示；换 OpenAI 硬 mask 或改用 ComfyUI |
| 「ComfyUI 未实际保存蒙版…」 | 反代丢包/工作流未接蒙版节点 | 检查 `/upload/mask` 返回路径与工作流节点 |

错误码映射的权威实现：`editor/src/main/java/cn/devcxl/photosync/editor/cloud/CloudProviderSupport.kt` 的 `statusToCloudError()`（401/403→认证；400/404/409/422→参数错误；413→太大；429→限流；3xx→拒重定向；5xx→服务端）。

---

## 10. 三行速查

```
OpenAI 兼容 : Base https://api.openai.com          模型=你的账号可用图像模型（示例 gpt-image-2.6-flare）  Key=sk-…
Gemini      : Base https://generativelanguage.googleapis.com   模型=示例 gemini-nano-banana-2.1           Key=AI Studio Key
ComfyUI     : Base https://<你的反代> 或 http://192.168.x.x:8188（勾选允许）  工作流=API 格式 JSON
火山方舟     : 当前版本不支持（无适配器；不可伪装 OpenAI 兼容）——见 §6
```

---

## 11. 明确未验证 / 不做保证的事项

1. **模型可用性**：文中所有模型 ID 只表示「官方文档在 2026-12-07 明确列出过」，**不代表你的账号/区域/套餐已开通**，也不代表价格、限流、审核策略。
2. **计费**：本文不核算费用，也不保证「连通性测试免费」在将来仍成立。
3. **Vertex / Gemini Enterprise Agent Platform**：未做任何接入验证，本文只说明它与 AI Studio Key 不是同一条路径。
4. **Azure OpenAI 与其他非 OpenAI 形状网关**：代码注释提到「Azure/Foundry 前缀」，但适配器固定拼 `/v1/images/edits`，是否可用**未验证**，按 §3.4 视为不建议。
5. **火山方舟**：仅依据官方文档核对路径/参数/鉴权，**未做任何真实调用**；「不能伪装」的结论来自代码固定路径 + 官方参数表的确定性差异。
6. **真机与网络环境**：公司网络中间盒、自签证书、代理都会改变结果，本文未覆盖。

---

## 12. 参考链接（均于 2026-12-07 校验可访问）

代码（本仓库）
- `app/src/main/java/cn/devcxl/photosync/activity/CloudSettingsActivity.kt`、`CloudSettingsFormBinder.kt`、`CloudSettingsText.kt`
- `app/src/main/res/values/strings_cloud_settings.xml`、`editor/src/main/res/values/strings_ai_cloud.xml`
- `editor/src/main/java/cn/devcxl/photosync/editor/cloud/{CloudProviderConfigStore,CloudEditProviderFactory,OpenAiEditProvider,GeminiEditProvider,ComfyUiEditProvider,ComfyUiHttpClient,CloudProviderSupport,CloudNetworkPolicy,ByokSecretStore,CloudUploadSanitizer}.kt`

官方文档
- OpenAI 密钥页：<https://platform.openai.com/api-keys> ｜ 组织/项目设置：<https://platform.openai.com/settings/organization/general>
- OpenAI 鉴权与 `/v1/models` 示例：<https://platform.openai.com/docs/api-reference/authentication>
- OpenAI 图像编辑端点：<https://platform.openai.com/docs/api-reference/images/createEdit>
- OpenAI 图像生成指南（含 mask 语义、组织验证提示）：<https://platform.openai.com/docs/guides/image-generation>
- OpenAI 组织验证说明：<https://help.openai.com/en/articles/10910291-api-organization-verification>
- Gemini API Key（含 auth key / 限制策略）：<https://ai.google.dev/gemini-api/docs/api-key> ｜ 创建入口：<https://aistudio.google.com/apikey>
- Gemini 图像生成与编辑：<https://ai.google.dev/gemini-api/docs/image-generation>
- Gemini 计费：<https://ai.google.dev/gemini-api/docs/billing>
- 火山方舟 Base URL 与鉴权：<https://ark.volcengine.com/region:cn-beijing/docs/base-url-and-authentication>
- 火山方舟 API Key 管理：<https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey>
- 火山方舟图片生成 API：<https://www.volcengine.com/docs/82379/1541523>
- 火山方舟模型列表：<https://www.volcengine.com/docs/82379/1330310>

关联调研（能力边界与证据）：`docs/research/2026-12-07-cloud-layer-capabilities.md`（分支 `research/cloud-layer-capabilities`，可用 `git show a94cd1f:docs/research/2026-12-07-cloud-layer-capabilities.md` 读取）、`docs/research/2026-11-26-byok-cloud-edit-protocols-and-security.md`
