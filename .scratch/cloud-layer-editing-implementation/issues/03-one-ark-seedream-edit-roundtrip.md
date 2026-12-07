# 03: 用方舟 Seedream 完成一次普通改图

**What to build:** 新增火山方舟（Ark）独立适配，作为与既有 OpenAI 兼容、Gemini Interactions、自建 ComfyUI 并列的 Provider：使用其图片生成接口与 JSON 请求体、Bearer 鉴权、无 mask 入参，局部定位通过提示词内的坐标或框选标记表达，能力声明为「无二值蒙版、语义定位」；Seedance 属视频模型，不进入静态图路径。本工单只做协议接入与回环验证，验证目标是请求形状与本应用行为正确，不进行任何真实付费调用。

**Blocked by:** [01: 在现有云端改图中选择模型](01-select-model-in-existing-cloud-editing.md)

**Status:** ready-for-agent

**Parent:** [05: BYOK 云端分层改图（主体 / 背景两层）功能规格](../../cloud-layer-editing/issues/05-byok-layer-editing-feature-spec.md)

- [ ] 方舟可作为独立 Provider 配置：端点、API Key、模型 ID 各自填写，不通过改写既有 OpenAI 兼容路径接入。
- [ ] 回环服务断言请求为 JSON、鉴权头正确、路径与官方图片生成接口一致。
- [ ] 请求体不包含任何 mask 字段；局部定位信息以坐标或框选标记出现在提示词中。
- [ ] 能力声明为「无二值蒙版、语义定位」，界面在选中该模型时提示不保证严格像素边界。
- [ ] 非 2xx 响应映射为可读错误；读超时立即返回且不自动重试；取消可中断且清理临时上传文件。
- [ ] 回环返回的图片能落为本应用的一次编辑结果，并按既有清洗与网络守卫规则处理。
- [ ] 不存在把 Seedance 或其他视频任务接入静态图路径的入口或配置项。
- [ ] 明确记录：本工单未调用真实付费端点，验证仅基于回环协议替身。

