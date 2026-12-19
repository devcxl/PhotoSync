# JVM 伪造 PTP/IP Responder 测试基建、真机验收矩阵与最终规范总装

Type: grilling
Status: open
Blocked-by:
  - [横屏主界面多传输连接入口、发现/扫码配网与配对等待交互原型](06-wifi-connect-entry-and-pairing-ux-prototype.md)
  - [双传输 PTP 协议层抽象重构与异步 Event 同步引擎架构规范](07-dual-transport-ptp-abstraction-and-sync-engine-architecture.md)
  - [Wi-Fi 网络绑定、IP:Port 直连路由、前台保活、安全边界与 Room 持久化规范](08-wifi-network-binding-reliability-security-and-persistence-spec.md)

## Question

在收官并总装 `.scratch/wifi-ptp/spec.md` 前，需冻结验证与交接标准：

1. **无真机 CI 回归测试基建**：基于 [标准 PTP/IP（CIPA DC-X005）双通道线协议与异步事件机制事实调研](01-ptpip-wire-protocol-and-event-channel-research.md) 的 32 条最小交互与 golden bytes，确定 JVM 本地 `FakePtpIpResponder`（双 `ServerSocket` / 通道脚本化）必须覆盖的协议、取消、Probe、Event 断链与异常分帧用例集，以及 Android 路由绑定 / 扫码解析 / Room 迁移的 JVM 单测覆盖范围。
2. **真机联调验收矩阵**：明确 Canon（EOS Utility）、Nikon（Connect to computer + 手机模式老机）、Sony（PC Remote `Access Authen. = Off` + `On` 诊断引导）在相机热点、路由器局域网与手机个人热点三种拓扑下的真机验收清单与不可逆风险门禁。
3. **最终技术规范总装**：把地图 `Decisions so far` 记录的全部已关闭工单决策收敛为一份零待决事项、可直接交接开发团队按分阶段里程碑实施的 `.scratch/wifi-ptp/spec.md`。
