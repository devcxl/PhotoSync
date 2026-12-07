# 多传输连接生命周期、跨通道设备身份与 BLE/厂商支持范围决策

Type: grilling
Status: resolved
Assignee: orchestrator
Blocked-by:
  - [标准 PTP/IP（CIPA DC-X005）双通道线协议与异步事件机制事实调研](01-ptpip-wire-protocol-and-event-channel-research.md)
  - [Canon / Nikon / Sony 真机 Wi-Fi PTP/IP 接入、发现与认证差异调研](02-vendor-wifi-ptpip-compatibility-research.md)
  - [Android 7–15 相机热点路由绑定、局域网发现与扫码配网机制调研](03-android-wifi-binding-discovery-and-qr-research.md)
  - [Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性调研](04-camera-ble-wifi-wakeup-feasibility-research.md)

## Question

基于四项前置事实调研，需与产品/技术负责人共同拍板以下领域模型、生命周期与范围边界决策（同步修订 `CONTEXT.md`，必要时起草新 ADR 或修订 `docs/adr/0001-camera-connection-ownership.md`）：

1. **USB 与 Wi-Fi 共存及会话所有权**：单活跃会话约束是否延续？Wi-Fi 已连接时插入 USB 线（或反之）是保持现状、弹窗询问切换还是自动切换？Wi-Fi 瞬断/信号抖动或用户切到系统 Wi-Fi 设置再返回时，是严格遵循 `ADR 0001` 的显式断开+手动重连，还是允许有限重连窗口/保活？
2. **跨传输 `SyncDevice` 身份与去重策略**：同一台相机交替使用 USB 与 Wi-Fi 联机时，是否通过 PTP `DeviceInfo.serialNumber`（或回退键）统一映射到同一条 `SyncDevice` 记录？对象 handle 在跨传输或相机重启 Wi-Fi 后是否变化，去重基线应如何防止重复下载整卡照片？
3. **厂商与 BLE 唤醒正式支持范围**：根据实证结果，裁定 Canon / Nikon / Sony 在 Wi-Fi PTP/IP 下的正式支持等级（完整支持 / 实验性有限支持 / 明确不支持及提示文案），并决定 BLE 唤醒 Wi-Fi 最终纳入哪些厂商或移入 Out of scope。调研已暴露三处必须先拍板的具体边界：
   - **Sony 新机身 `Access Authen. = On`（SSH `direct-tcpip` 隧道）**：是纳入规范（自行实现 SSH 客户端 + host key 指纹校验 + Command/Event 双 channel 隧道，用户仍须在机身屏幕输入用户名/密码），还是要求用户把机身切到 `Access Authen. = Off` 走明文 PTP/IP + 机身 Pairing（若走后者，需同时裁定可接受的固件/机型边界、默认 `On` 机型的提示文案，以及「检测到 15740 关闭、22 开放」时的诊断引导）？
   - **扫码配网的正式范围**：是否收敛为「Sony `W01:` 私有载荷 + 标准 `WIFI:`」两类，并在 UI 上明确 Canon / Nikon 机身二维码**不是** Wi-Fi 凭据（只能手动输入相机屏幕上的 SSID/密码）？
   - **Canon BLE 唤醒**：是作为可选加速路径（Tier A、`ble_wifi_wake`、限 EOS R/M 的智能手机模式、扫码/手动兜底）纳入 v1，还是与 Nikon 的 Tier B 一起整体暂缓？若纳入，还需一并冻结「BLE 只进 `Connect to smartphone` 模式、不能替代用户切到 EOS Utility 模式」这一模式语义。
4. **领域术语更新**：更新 `CONTEXT.md` 中强耦合 USB 的词条（`Camera`、`Detected`、`Session`、`SyncDevice`），并冻结 Wi-Fi 联机新增领域词汇。

## Answer

### 1. 连接入口优先级：优先 `IP:Port` 直连

- **Wi-Fi 联机以 `IP:Port`（默认 `15740`）直连作为一等公民与首要连接入口**：主路径是「一键直连已保存的 `WifiCameraEndpoint`」与「快速输入新的 `IP:Port`」。只要用户能从相机屏幕读到地址，任何机型、任何拓扑都能立刻连上，不依赖发现结果。
- **局域网自动发现（mDNS / SSDP）与扫码配网降为可选快捷辅助**：它们只负责把地址「填进来」，空结果、超时或不支持的机型都不得阻塞连接，绝不构成连接前置硬门槛。
- **直连同样必须显式绑定相机网络**：即便用户输入的是 `IP:Port`，底层仍自动探测当前已连接、无外网出口的相机 Wi-Fi `Network`，并对 Command / Event 两条 Socket 分别执行 `Network.bindSocket()`，避免双网并存时被路由到蜂窝。识别顺序、无位置权限时的近似判据与探测取消条件由 [Wi-Fi 网络绑定、IP:Port 直连路由、前台保活、安全边界与 Room 持久化规范](08-wifi-network-binding-reliability-security-and-persistence-spec.md) 冻结。

**为什么不是「发现优先」**：相机热点地址随厂商与固件漂移（Canon 常见 `192.168.1.2`、Nikon 官方固定 `192.168.1.1`、Sony 常见 `192.168.122.1`），而发现能力本身没有跨版本契约——mDNS 带 `Network` 的重载仅 API 33+ 可用、SSDP 需多播锁 + 接口绑定 + per-socket 绑定三件套、手机热点拓扑下无法枚举客户端。把发现当门槛，会把「网络环境不支持发现」错误地表现成「相机不支持」。

### 2. 多传输连接生命周期与断链语义（延续并扩展 ADR 0001）

- **严格单活跃会话互斥**：进程内同时最多持有一个活跃 PTP 会话，USB 与 Wi-Fi 二选一。已连接其中一路时，插拔 USB 线、发现新的 Wi-Fi 相机或点开已保存端点都**不自动断开、不抢占**；用户手动发起另一路连接前，必须先弹窗确认「断开当前会话并切换」。理由是会话打开期间相机不能拍照，切换必须由用户看见并同意。
- **Wi-Fi 联机前台保活**：Wi-Fi 会话活跃期间启动轻量 Android 前台服务（Foreground Service，`connectedDevice` 类型），通知栏展示相机名称与「断开」快捷操作。它防止用户切去相册、息屏传大图 RAW 时系统拆除 `WifiNetworkSpecifier` 临时网络或回收连接；保活只维持当前会话，不等于自动重连。
- **显式手动重连**：一旦 PTP/IP Command 或 Event TCP 断链（含切网、息屏丢失、相机断电），严格延续 `ADR 0001` 语义停在 `Disconnected` / `Error` 态，由用户一键显式重连；不做后台静默自动重连，避免相机在用户不知情时又重新锁住快门。

### 3. 跨传输设备身份与防重复同步策略

- **端点配置与同步游标分离**：新增独立概念 `WifiCameraEndpoint`，保存 `host`、`port`、别名、连接元信息，以及本机持久化的 16 字节 `InitiatorGuid`（Canon / Nikon / Sony 机身均以它作为免重复确认配对的主键）。端点记录只回答「怎么连上这台相机」，不与 `SyncDevice` 的同步历史混为一表。
- **按通道隔离 `SyncDevice` 游标**：USB 侧保持既有 `deviceUUID` 主键格式，零迁移；Wi-Fi 侧使用独立命名空间 `ptpip:<normalized_manufacturer>_<model>_<serial>`，无序列号时依次回退 `ptpip:guid:<responderGuid>`、`ptpip:endpoint:<host>:<port>`，各自维护 `ObjectHandle` 基线。**严禁跨 USB / Wi-Fi 混用 `ObjectHandle` 列表**：相机切换模式或重启 Wi-Fi 后 handle 会重排，拿另一路的旧列表去比对会把整张存储卡误判成「全是新照片」。
- **基线契约不变**：Wi-Fi 首次连上某条记录时，以卡上现有对象为基线，只同步之后新拍的照片；同一 Wi-Fi 通道内重连可沿用该通道游标补传断连期间的新图。重排后「旧游标与卡上句柄零交集」的识别与拦截策略，在 [Wi-Fi 网络绑定、IP:Port 直连路由、前台保活、安全边界与 Room 持久化规范](08-wifi-network-binding-reliability-security-and-persistence-spec.md) 冻结。

### 4. 厂商支持分级、Sony 认证、扫码与 BLE 范围裁决

v1 只做**标准明文 PTP/IP**，按机型分档，并对负例给出明确提示，而不是笼统的「连接失败」。

- **Canon（正式支持）**：Wi-Fi 菜单具备 `Remote control (EOS Utility)`（新命名 `Connect to EOS Utility`）的 EOS 机身——EOS 6D / 5D4 / 80D / R / RP / R5 / R6 / R6II / R7 / R8 / R10 / R50 / R100 等，走明文 PTP/IP + GUID 配对 + 命令通道轮询 `0x9116`。纯 CCAPI / PowerShot 机型明确提示不支持 Wi-Fi PTP/IP，不假装可连。
- **Nikon（正式支持 + 有限兼容）**：具备 `Connect to computer` 的 Z 系与 D780 / D6 完整支持（mDNS `_ptp._tcp` + 4 位 PIN + GUID）；D750 / D850 / D5300 等「智能手机模式即暴露 PTP/IP」的老机列为**实验性有限支持**，必须容忍「握手完成后机身主动关闭 Event 连接」的降级场景。该特例与「事件断链 = 整条 PTP/IP 断链」的判据由 [双传输 PTP 协议层抽象重构与异步 Event 同步引擎架构规范](07-dual-transport-ptp-abstraction-and-sync-engine-architecture.md) 冻结。
- **Sony（正式支持明文 lane + 有限兼容）**：具备 `PC Remote over Wi-Fi` 的机身（A7R IV / A9 II / A7S III / A1 / A7 IV / A7R V / A6700 / FX3 / FX30 / ZV-E1 等）在机身设置 `Access Authen. = Off` 下正式支持；**v1 不纳入 SSH `direct-tcpip` 隧道**，改列入 Out of scope。当检测到目标主机 TCP 15740 拒绝而 TCP 22 开放时，给出精准中文菜单引导（指引切至 `Access Authen. = Off`）。老机 `Send to Computer`（需先用 USB 预注册 GUID）列为实验性有限支持；纯 ScalarWebAPI 机型明确提示不支持。
- **扫码配网收敛**：保留离线扫码（`ZXing core` Apache-2.0 + CameraX），正式范围收敛为 **Sony `W01:` 私有 Wi-Fi 载荷 + 标准 `WIFI:` 格式**；扫到 Canon / Nikon 机身二维码（应用商店或云端 URL）时给出明确引导文案，提示手动输入相机屏幕显示的 SSID / 密码，或直接填 `IP:Port`。
- **BLE 唤醒 Wi-Fi 整体移出 v1**：Sony `CC00` 无公开的「启动 AP」命令序列、Nikon 需经典蓝牙双栈且熄屏无法唤醒机身、Canon BLE 唤醒只进 `Connect to smartphone` 私有模式而非标准 PTP/IP `EOS Utility` 模式（实证见 [Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性调研](04-camera-ble-wifi-wakeup-feasibility-research.md)）。因此 v1 不引入任何 BLE 权限与 GATT 栈。

### 5. 领域词汇与架构决策记录

- `CONTEXT.md` 已同步：`Camera`、`Detected`、`SyncDevice`、`Session`、`Connected` 改为传输无关表述，`LiveTetherPreset` 覆盖「USB / Wi-Fi 联机同步期间」；新增 `WifiCameraEndpoint`、`InitiatorGuid`、`Pairing`、`WifiNetworkBinding` 四个词条。
- 架构取舍已落盘 `docs/adr/0013-wifi-ptpip-scope-ownership-and-identity.md`（IP:Port 优先、明文单会话保活、跨通道游标隔离），其中记录了被否决的五个替代方案：内嵌 Sony SSH 客户端、纳入 BLE 唤醒、合并跨传输同步游标、断链后台自动重连、以自动发现为强制前置入口。
