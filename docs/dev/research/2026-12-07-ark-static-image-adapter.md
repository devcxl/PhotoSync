# 火山方舟静态图适配（工单 03）回环验证记录

> 验证日期：2026-12-07 ｜ 分支：`feat/cloud-ark`（起点提交 `daf508d`）｜ 范围：仅协议接入与回环替身
>
> **本工单没有调用任何真实付费端点。** 未使用真实 API Key、未向 `ark.cn-beijing.volces.com` 发起请求；
> 全部验证基于本地 `LoopbackHttpServer` 协议替身。下文区分「已用回环验证」与「未验证」。

## 1. 新增的适配器

`editor/.../cloud/ArkEditProvider.kt`：`CloudProviderKind.ARK` 的独立协议实现，不经由 OpenAI 兼容路径。

| 项 | 本应用发出的 |
| --- | --- |
| 端点 | `POST {BaseURL}/api/v3/images/generations`（Base URL 填 host 根，不含 `/api/v3`） |
| 鉴权 | `Authorization: Bearer <API Key>`（配置了自定义认证头时改用它，与其他 Provider 一致） |
| 请求体 | `application/json`：`model`、`prompt`、`image`（`data:image/jpeg;base64,…`）、`response_format: "b64_json"`、`watermark: false`，可选 `size` |
| 局部定位 | **无 mask 字段**；`request.mask` 只用于解码出可编辑区包围盒，并以 `图 1 <bbox>x1 y1 x2 y2</bbox>`（0–999）写入 prompt |
| 连通性探测 | `GET {baseUrl}/api/v3/models` + Bearer（只读；不证明所选模型已开通） |
| 超时/重试 | 读超时 120 s；一次 POST，**从不自动重试** |
| 结果读取 | 优先 `data[0].b64_json`；只有 `url` 时必须 HTTPS 且**不携带任何认证头**；响应体硬上限沿用 `CloudNetworkPolicy` 的 32 MiB |
| 能力声明 | `CloudMaskMode.SOFT`（无二值蒙版、语义定位），`maxImages = 1`，单图上限 30 MB |

`ArkRegionMarker.kt` 只做一件事：把 staged mask 的透明像素包围盒换算成 Ark 的归一化 `<bbox>` 标记。
mask 文件本身从不进入请求体。

## 2. 回环用例（已通过）

`ArkEditProviderTest`（协议缝）：

1. JSON + Bearer + `/api/v3/images/generations` + `data:` 图片 + `watermark:false`，响应 `b64_json` 落为图片。
2. 有 mask 时：请求体**无 `mask` 字段**，prompt 含 `<bbox>`；image 与 mask 的 staged 文件都被删除。
3. 401 → `CloudEditError.Auth`；404 → `Invalid(providerMessage = error.message)`。
4. `data[0].error`（200 响应内的单图失败，例如审核拒绝）→ `Invalid` 且带可读 message。
5. 读超时 → `Timeout`，且服务端只收到 **1** 次请求（不重试），staged 文件已删除。
6. 协程取消 → 2 s 内返回、服务端只收到 1 次请求、image 与 mask 均删除。
7. 结果为 `http://` URL → `EndpointRejected(CLEARTEXT_HTTP_FORBIDDEN)`，且不发起第二次请求（不跨域透传 Key）。
8. 连通性探测为 `GET /api/v3/models` + Bearer。
9. 源码守卫：不含 `contents/generations`、`/tasks`、`doubao-`，静态图路径不可能落到 Seedance / 视频任务。

`ArkEditRoundTripTest`（用户命令 → 服务 → 回环 → 图层）：

- ARK + `SOFT` 模型 + 涂抹模式：outcome 为 `Applied`，`providerTag == "ark"`，本地 blend mask 已持久化，
  回环图片被写入内容寻址存储；请求体无 `mask`，prompt 的 `<bbox>` 对应涂抹区域（左半幅 ≈ 0–500）；
  上传目录与蒙版目录最终为空。上传仍是 `CloudUploadSanitizer` 产出的 JPEG。

`CloudModelCatalogTest`：老配置（未存模型清单）的 ARK profile 推导出 `SOFT` + 三个任务。
`CloudProviderConfigStoreTest`：ARK profile 往返持久化并由工厂构造出 `ARK` 适配器。
`CloudModelSettingsTest` / `CloudProviderKindSettingsTest`：模型对话框对 ARK 默认「软语义」；spinner 顺序与枚举一致。

## 3. 明确未验证 / 不保证

1. 真实 Ark 端点的可用性、账号是否开通对应 Seedream 模型、真实限流与计费（本工单只基于替身）。
2. 真实模型对 `<bbox>` 标记的跟随程度、未框选区域是否真的保持不变（官方也只承诺「一致性」）。
3. 输入含真人时 `InputImageSensitiveContentDetected.PrivacyInformation` 的实际触发率与降级路径（工单 05/06）。
4. `GET /api/v3/models` 是否对所有账号/网关都开放（探测失败时界面会显示可读错误，不影响编辑路径）。
5. 主树 `docs/research/2026-12-07-cloud-provider-setup.md` §6「方舟不能接入」在本分支合并后需要更新（本次未改动主树）。

## 4. 复跑

```bash
./gradlew :editor:testDebugUnitTest --tests "cn.devcxl.photosync.editor.cloud.ArkEditProviderTest" \
  --tests "cn.devcxl.photosync.editor.cloud.ArkEditRoundTripTest" \
  --tests "cn.devcxl.photosync.editor.cloud.CloudModelCatalogTest" \
  --tests "cn.devcxl.photosync.editor.cloud.CloudProviderConfigStoreTest"
./gradlew :app:testDebugUnitTest --tests "cn.devcxl.photosync.activity.CloudModelSettingsTest" \
  --tests "cn.devcxl.photosync.activity.CloudProviderKindSettingsTest"
```
