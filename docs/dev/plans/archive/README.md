# 已交付规划归档

存放已随 `master` 交付的规划包，2026-12-07 从工作区 `.scratch/` 迁入。每个包的原始结构保持不变：

- `map.md` — wayfinder 目的地地图与收敛过程
- `wayfinder/` — 规划前置调研、方案权衡与决策记录
- `spec.md` — 冻结的技术规格（交付前的定稿快照）
- `issues/` — 逐条实施工单，`Status` 字段标记交付状态
- 原型 HTML（如有）

## 归档清单

| 目录 | 代号 | 规划日期 | 工单 | 对应 ADR |
|---|---|---|---|---|
| [`image-editor/`](image-editor/spec.md) | 非破坏性图片编辑器与联机暗房 | 2026-11-22 | 12/12 resolved | 0003–0009 |
| [`ai-usability/`](ai-usability/spec.md) | W-UX：模型分发 / 任意范围消除 / 统一设置 | 2026-11-29 | 5/5 resolved | 0010、0011、0012 |
| [`settings-nav-and-raw-denoise/`](settings-nav-and-raw-denoise/spec.md) | W-NAV / W-DN：设置页二级导航与 RAW AI 降噪 | 2026-11-29 | 4/4 resolved | 0014、0015 |

仍在推进的规划包留在仓库根目录 `.scratch/ai-tools/`，不随本次归档：其工单 01 的 ≤4 GB 真机门禁尚未完成。

## 阅读注意

- `spec.md` 头部可能仍写着「待实现」，那是规划期快照；实际交付状态以工单的 `Status: resolved` 为准。
- 包内相对链接（`../spec.md`、`wayfinder/…`）迁入后仍然有效；指向 `.scratch/ai-tools/…` 的跨包链接需按新位置换算。
- 正文中出现的旧路径（如 `.scratch/image-editor/spec.md`）属于历史记录，未做改写。
