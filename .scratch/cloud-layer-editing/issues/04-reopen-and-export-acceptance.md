# 分层改图的重开保留与导出验收

Type: grilling
Status: open
Assignee: unassigned
Parent: [PhotoSync 静态照片主体/背景两层云端改图路线地图](../map.md)
Blocked by:
- [两层遮挡与「未选层逐像素不变」契约](02-two-layer-occlusion-and-untouched-layer-contract.md)
- [按 Provider 能力路由与降级](03-capability-routing-and-degradation.md)
Blocks: none

## Question

把「重开保留」与「导出」变成可验收的定义，避免只停留在主观观感：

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
