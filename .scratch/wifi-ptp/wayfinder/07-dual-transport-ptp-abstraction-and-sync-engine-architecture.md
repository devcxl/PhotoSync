# 双传输 PTP 协议层抽象重构与异步 Event 同步引擎架构规范

Type: grilling
Status: open
Blocked-by:
  - [标准 PTP/IP（CIPA DC-X005）双通道线协议与异步事件机制事实调研](01-ptpip-wire-protocol-and-event-channel-research.md)
  - [Canon / Nikon / Sony 真机 Wi-Fi PTP/IP 接入、发现与认证差异调研](02-vendor-wifi-ptpip-compatibility-research.md)
  - [多传输连接生命周期、跨通道设备身份与 BLE/厂商支持范围决策](05-connection-lifecycle-device-identity-and-ble-scope.md)

## Question

基于 DC-005-2005 线协议硬约束（8 B 帧头、`DataPhaseInfo`、64-bit `Start_Data`、无 USB `ResetDevice` / `ClearHalt`）与多传输单会话架构，需冻结以下协议与引擎层规格（推进时查阅 `codebase-design`、`grilling`、`domain-modeling`）：

1. **双传输抽象边界重构**：如何在不破坏既有 152+ USB JVM 单测的前提下，拆分 `PtpTransport` / `PtpContainer` / `PtpSession` / `PtpCamera`？会话层必须显式声明操作方向 `DataPhaseInfo`，帧编解码与按传输定制的取消 / 恢复语义必须被抽象（USB 的 `ResetDevice` + `ClearHalt` 与 PTP/IP 的 Cancel + 双连接重建不得混进共享接口），`UsbPtpConnectionController` 需演进为统一的传输无关连接控制器。
2. **无 USB `vendorId` 的 `VendorProfile` 识别与初始化契约**：固化 `DeviceInfo.vendorExtensionId`（Nikon `0x0A` / Canon `0x0B` / Sony `0x11`）+ `operationsSupported` + `manufacturer` / `model` + 发现元数据的解析顺序，保留 `vendorExtensionDescription` 作诊断兜底；处理 Nikon ZR / Z8 返回受限 `0xFFFFFFFF` `DeviceInfo` 的例外路径（不得因缺 `0x90C7` 就落 Generic），以及 Sony `0x9202` 协议版本协商（`0xC8` vs `0x12C`）下属性 / 控制表的解析。
3. **异步 Event 通道并发模型与 `CameraSyncEngine` 整合**：如何将 PTP/IP Event Socket 读取移出 `PtpCamera` 主互斥锁（防止下载 60 MiB RAW 时阻塞事件，或在 10 s 预算内漏答 `Probe_Request`）？如何统一调度「PTP/IP 异步 Event 推送」「Canon `0x9116` / Nikon `0x90C7` 厂商轮询」「Sony `0xC2xx` + `0xD215`」与「对象列表轮询」的优先级与互斥？如何落实「事件 TCP 断链 = 整条 PTP/IP 断链、禁止降级列表轮询」，同时兼容 Nikon D5300 等已知会在握手后主动关闭 Event 连接的老机特例？
