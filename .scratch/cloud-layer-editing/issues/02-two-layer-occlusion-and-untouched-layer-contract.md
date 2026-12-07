# 两层遮挡与「未选层逐像素不变」契约

Type: grilling
Status: open
Assignee: unassigned
Parent: [PhotoSync 静态照片主体/背景两层云端改图路线地图](../map.md)
Blocked by:
- [豆包 Seedream/Seedance、OpenAI 与 Google 官方静态图编辑与分层能力边界调研](01-seedream-seedance-openai-google-static-edit-capability-research.md)
- 外部前置：`SubjectMask` 与 Post-Pass A `CloudEditLayer` 的实现（见 `ai-tools` 地图，本图不重复关闭）
Blocks:
- [按 Provider 能力路由与降级](03-capability-routing-and-degradation.md)
- [分层改图的重开保留与导出验收](04-reopen-and-export-acceptance.md)

## Question

在「云端只返回整图」与「本地只有 `SubjectMask` 前景概率图」这两个现实前提下，锁定两层改图的遮挡与不变契约：

1. **层归属**：主体层是否就等于 `SubjectMask` 前景，背景层是否等于其补集？发丝、半透明（玻璃/纱）、运动模糊、镜面反射处像素归哪一层？概率阈值、羽化半径、去色溢由哪一层承担，另一层是否必须让出边缘？
2. **「未选层不变」的定义**：逐像素完全相等，还是允许容差（在显示域 sRGB 还是线性域度量）？何种差异可接受（如边缘 1 px 抗锯齿、整体 ±1/255 量化漂移）？拒绝标准是什么？
3. **回贴与合成**：云端整图返回后，只取选中层区域的方式是「按 mask 软混合」还是「硬裁切 + 羽化」？未选层是否直接用改图前的 Post-Pass A 结果回填？如何与 `CloudEditLayer` 既有的不透明度/局部羽化参数共存而不互相污染？
4. **两次改图的叠加顺序**：先改主体再改背景（或反之）时，第二次的输入基底是第一次的结果还是原始 Post-Pass A？两层同时存在时的合成顺序、幂等性与「再改一次同一层」的替换语义。
5. **何时拒绝而非降级**：`SubjectMask` 置信度过低、主体占比过高/过低、边界被画幅裁断、用户指令与所选层语义冲突（如选背景却要求「换掉人物」）时，分别是拒绝、提示改选，还是允许继续？
6. **半完成与撤销**：请求取消、失败、部分完成后，两层的状态如何保持一致；撤销粒度是「一次改图 = 一步」还是「一层 = 一步」。

## 交付物

- 一段可执行的契约文字（层定义、mask/羽化归属、不变性判定、回填规则、叠加顺序、拒绝条件），每条决策附一句理由与放弃的备选方案。
- 明确列出必须真机验证的边界情形（发丝、半透明、大幅位移、主体占满画面）。
