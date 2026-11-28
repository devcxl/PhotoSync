# 0013 — Wi-Fi PTP/IP 采用 IP:Port 优先、明文单会话保活与跨通道游标隔离

**状态**: accepted
**日期**: 2026-11-29
**影响范围**: `app/src/main/java/cn/devcxl/photosync/ptp/`（传输 / 会话 / 连接控制层）、Wi-Fi 发现与配网模块、`MainActivity` 连接入口、Room `sync_device` 与新增 Wi-Fi 端点记录

PhotoSync 的 Wi-Fi 联机 v1 只做标准明文 PTP/IP：以 `IP:Port`（默认 15740）直连为首要连接入口，局域网发现与扫码仅作可选快捷辅助；延续 ADR 0001 的进程级单活跃会话与用户显式触发语义，USB 与 Wi-Fi 严格互斥、切换必须由用户确认，Wi-Fi 会话期间挂轻量 `connectedDevice` 前台服务防止系统拆除临时网络，断链后停在 `Disconnected` / `Error` 由用户一键重连、不在后台静默自动重连。设备身份上把「端点配置」与「同步游标」拆成两件事：`WifiCameraEndpoint`（含本机持久化 16 字节 `InitiatorGuid`）只描述怎么连上相机，`SyncDevice` 按传输通道隔离维护各自的 `ObjectHandle` 基线，绝不跨 USB / Wi-Fi 混用。

## Considered Options

- **v1 直接内置 Sony SSH `direct-tcpip` 客户端**：否决。新机身 `Access Authen. = On` 只是把 15740 藏到 22 端口的 SSH 隧道后；为它引入 SSH 客户端、host key 指纹校验与 keyboard-interactive 凭据管理，会把 v1 的范围从「照片同步」扩大到「安全传输栈」。改走机身菜单 `Off` + 明文 PTP/IP + Pairing，再对「22 开 / 15740 关」给出诊断引导，用户可自行切换且失败可解释。
- **v1 纳入 Canon / Nikon / Sony BLE 唤醒 Wi-Fi**：否决。Sony `CC00` 没有公开的启动 AP 命令序列；Nikon 需要经典蓝牙双栈绑定，且熄屏时只能重连、不能唤醒机身；Canon 的 BLE 唤醒只进私有 `Connect to smartphone` 模式，不是标准 PTP/IP 的 `EOS Utility` 模式。连带的 `BLUETOOTH_SCAN/CONNECT` 与附近设备权限组，对「还没开始传图」只是纯成本。
- **跨 USB / Wi-Fi 合并同一条 `SyncDevice` 并共用 `ObjectHandle`，或全卡读 `GetObjectInfo` 建内容指纹**：否决。句柄只在单次会话内稳定，换传输或相机重启 Wi-Fi 后会重排；共用游标会把整卡误判为新照片。内容指纹需要对整卡做元数据读取（64 GB 卡是分钟级），且 RAW+JPEG 成对文件仍难判定，收益不抵成本。
- **Wi-Fi 断链后台自动静默重连**：否决。相机在会话打开期间不能拍照，静默重连会让快门在用户不知情时被再次占用，直接违背 ADR 0001 的「释放时机必须用户可见」。停在 `Disconnected` / `Error` 并提供一键重连，比「看起来一直在连着」更诚实。
- **以自动发现（mDNS / SSDP）为强制前置入口，而非 `IP:Port` 优先**：否决。发现没有跨版本契约（mDNS 带 `Network` 的重载仅 API 33+、SSDP 需多播锁 + 接口绑定 + per-socket 绑定），手机热点拓扑无法枚举客户端，且相机热点地址随厂商与固件漂移。把发现当门槛会把环境限制误报成「相机不支持」。

## Consequences

- 任何新传输入口都必须走进程级连接控制器；同一时刻至多一个活跃会话，USB 与 Wi-Fi 切换必须弹窗确认，不得自动抢占。
- Wi-Fi 会话必须由 `connectedDevice` 前台服务承载，通知提供「断开」；前台服务只保活，不承担自动重连。
- 断链一律停在 `Disconnected` / `Error` 并暴露显式重连动作，禁止后台静默重连。
- `WifiCameraEndpoint` 与 `SyncDevice` 是两个概念、两份记录；Wi-Fi 侧 `SyncDevice` 主键使用 `ptpip:` 命名空间，USB 侧既有主键格式不动（零迁移）。
- 禁止跨通道复用 `ObjectHandle` 基线；同通道重连可用本通道游标补传，但必须先通过「旧游标与卡上句柄零交集」的防误下校验。
- v1 清单不得申请任何 BLE 权限、不得引入 SSH 客户端；Sony 的 22 / 15740 探测只用于诊断与菜单引导。
- 扫码只接受标准 `WIFI:` 与 Sony `W01:`；其余相机二维码给出「请手动输入 SSID / 密码或直接填 `IP:Port`」的引导，不得伪装成扫码成功。
- 任何 Wi-Fi 入口都必须能用纯 `IP:Port` 走通；发现与扫码不得成为唯一路径。
- 明文 PTP/IP 无认证与加密：风险提示与可连接地址范围必须在网络与安全规范中显式冻结，不得以「协议本来如此」略过。
- 厂商支持等级是产品契约：只有 CCAPI 的 Canon 机身与只有 ScalarWebAPI 的 Sony 机身必须被明确告知不支持，而不是笼统的「连接失败」。
