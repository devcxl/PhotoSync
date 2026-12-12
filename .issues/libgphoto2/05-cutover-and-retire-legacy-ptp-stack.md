# 何时切换并移除自研协议栈

Type: grilling
Status: open
Assignee: unassigned
Parent: [用 libgphoto2 全面替代自研 PTP 协议栈](map.md)
Blocked by:
- [如何划分原生会话与同步层边界](04-native-session-and-sync-layer-boundary.md)
- [上游相机驱动如何构建和合规分发](02-upstream-camera-driver-build-and-compliant-distribution.md)

## Question

在 [如何划分原生会话与同步层边界](04-native-session-and-sync-layer-boundary.md) 与 [上游相机驱动如何构建和合规分发](02-upstream-camera-driver-build-and-compliant-distribution.md) 定稿之后，敲定切换与退役节奏：

1. **切换形态**：并行实现后按开关/构建变体切流，还是一次性替换；开关放在哪一层（设置页、Gradle `buildConfigField`、运行时策略对象），默认值是什么。
2. **放行条件**：满足哪些前置条件才允许默认走新栈（机型验收清单通过率、崩溃率、同步耗时与内存对比阈值、`DeleteOnCamera` 与导出字节一致性）；未达标的机型如何处置（保留旧路径 / 禁用 / 提示）。
3. **回滚**：出问题时的回滚路径与时窗，旧栈在回滚期内的编译与测试成本如何维持，何时判定「不可再回滚」。
4. **移除旧栈**：`app/src/main/java/cn/devcxl/photosync/ptp/`（`protocol/`、`transport/`、`camera/` 含 `vendor/`、`manager/` 中承担协议的类）删除的判定、连带清理（测试、接口、日志、文档、`CONTEXT.md` 术语如 `DeleteOnCamera` 的实现说明）、以及需要留下哪些 ADR 与迁移记录。
5. **交付顺序**：把上述结论整理成可交接的阶段清单（每阶段的可验证产出与门禁），并明确哪些工作必须在切换前完成、哪些可以并行。
