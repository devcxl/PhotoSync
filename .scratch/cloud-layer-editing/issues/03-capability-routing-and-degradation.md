# 按 Provider 能力路由与降级

Type: grilling
Status: open
Assignee: unassigned
Parent: [PhotoSync 静态照片主体/背景两层云端改图路线地图](../map.md)
Blocked by:
- [豆包 Seedream/Seedance、OpenAI 与 Google 官方静态图编辑与分层能力边界调研](01-seedream-seedance-openai-google-static-edit-capability-research.md)
- [两层遮挡与「未选层逐像素不变」契约](02-two-layer-occlusion-and-untouched-layer-contract.md)
Blocks:
- [分层改图的重开保留与导出验收](04-reopen-and-export-acceptance.md)

## Question

依据 [能力边界调研](01-seedream-seedance-openai-google-static-edit-capability-research.md) 与 [两层契约](02-two-layer-occlusion-and-untouched-layer-contract.md)，锁定「选哪家 Provider、做不到时怎么办」的规则：

1. **能力到行为的映射**：`maskMode = HARD` 走真局部改图；`SOFT`（如 Gemini）走「整图生成 + 按 mask 回贴」并显式提示不保证严格选区；`NONE` 是直接禁用该层入口，还是只允许整图重绘而不宣称分层？每种映射的 UI 提示文案归属哪一层（设置页固定说明 vs 每次请求提示）。
2. **Provider 选择**：默认选中规则（用户配置顺序 / 上次成功使用 / 手动指定）？同一张照片的主体层与背景层是否允许使用不同 Provider，成本不一致与观感不一致如何取舍？分层选择是否复用既有 `CloudProviderConfigStore` 的默认项，不新增第二套配置存储？
3. **降级顺序与可见性**：首选 Provider 不支持该层时，是自动顺延到下一个可用者，还是必须用户确认？全部 Provider 都不支持时如何禁用入口并给出可操作原因（去设置页添加 Provider / 换 Provider）。**降级必须可见，禁止静默改走整图重绘。**
4. **ComfyUI 特例**：分层是否需要用户在自定义 workflow 中自行绑定图像与两个 mask 输入节点？没有合适 workflow 时的行为（提示导入 / 视为 `NONE`）？本图不承诺内置分层 workflow。
5. **成本与请求次数**：每次改图固定一次请求，还是两层各一次？沿用「超时绝不自动重试、防重复扣费」的既有结论；费用提示在哪里出现。
6. **开关联动**：P4 总开关关闭时，分层入口与既有 `AI_CLOUD` 一致地完全隐藏；未配置任何 Provider 时的空状态。

## 交付物

- 一张路由表：`层 × Provider 能力 → 行为（真局部 / 回贴 / 禁用）+ 用户可见提示`。
- 降级流程图（文字版即可）与失败后的可恢复路径；明确列出不做的降级（如「静默整图重绘」）。
- 需要新增或改动的配置项清单（若确有必要），以及为何不能复用既有配置。
