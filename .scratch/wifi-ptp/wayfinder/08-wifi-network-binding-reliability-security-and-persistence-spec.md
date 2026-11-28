# Wi-Fi 网络绑定、IP:Port 直连路由、前台保活、安全边界与 Room 持久化规范

Type: grilling
Status: open
Blocked-by:
  - [Android 7–15 相机热点路由绑定、局域网发现与扫码配网机制调研](03-android-wifi-binding-discovery-and-qr-research.md)
  - [双传输 PTP 协议层抽象重构与异步 Event 同步引擎架构规范](07-dual-transport-ptp-abstraction-and-sync-engine-architecture.md)

## Question

围绕「优先 `IP:Port` 直连 + 轻量前台保活 + 跨通道游标隔离」，需冻结网络层、稳定性、权限安全与数据持久化规格：

1. **`IP:Port` 优先直连下的自动网络绑定与配网状态机**：API 24–36 下用户输入或选用 `IP:Port` 时，如何自动枚举 `TRANSPORT_WIFI` 网络、筛选无 `NET_CAPABILITY_INTERNET` 或匹配私网路由的 `Network`，并对 Command / Event Socket 执行 per-socket `Network.bindSocket()`（与蜂窝并存，绝不默认 `bindProcessToNetwork()`）？扫码（Sony `W01:` / 标准 `WIFI:`）触发 `WifiNetworkSpecifier` 的完整状态与释放契约是什么？
2. **辅助发现与 Sony 22 端口诊断**：mDNS（API 33+ 指定 `Network`，API ≤32 与未升 T extensions 7 的 Android 13 需手动 `MulticastLock`）、SSDP 三件套（含 Canon 反向 M-SEARCH 的稳定 UUID 响应评估）、相机 AP 网关探测的并发触发与取消；当 `15740` 连接被拒且 `22` 开放时，快速诊断探测的判据与超时预算。
3. **传输稳定性、前台服务、权限与安全边界**：40–100 MiB RAW 流式下载的读写超时、断线半成品文件清理、`connectedDevice` 前台服务生命周期与 API 24–36 最小权限清单（不含任何 BLE 权限，明确 `NEARBY_WIFI_DEVICES` 与 `ACCESS_FINE_LOCATION` 的取舍），以及是否限制仅允许私有局域网 / 链路本地 IP 连接、明文协议风险如何提示。
4. **Room 数据库迁移与 `InitiatorGuid` / 游标防误下契约**：新增 Wi-Fi 端点表的字段与 Room 迁移版本、本机持久化 16 字节 `InitiatorGuid` 的存储与重置策略、Wi-Fi 侧 `SyncDevice` 主键格式规范，以及重连时遇到相机重启重排 `ObjectHandle`（旧游标与卡上句柄零交集）时的防误下整卡保护策略。
