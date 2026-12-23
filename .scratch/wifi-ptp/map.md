# Wi-Fi PTP/IP 联机方式完整技术规范测绘地图

Labels: wayfinder:map

## Destination

锁定 PhotoSync 新增「Wi-Fi PTP/IP 联机」方式的全部前置协议事实、Canon / Nikon / Sony 真机兼容与认证边界、Android 7–16（API 24–36）相机热点路由绑定/局域网发现/扫码配网与 BLE 唤醒可行性、多传输连接生命周期及横屏主界面交互原型，产出一份零待决事项、可直接交接开发实施的完整技术规范（`.scratch/wifi-ptp/spec.md`）。

## Notes

- **领域**：Android 端相机伴侣应用的 Wi-Fi PTP/IP 联机子系统（`app/src/main/java/cn/devcxl/photosync/ptp/` 传输/会话/连接控制层演进 + Wi-Fi 发现/配网/扫码/BLE 模块 + `MainActivity` 连接入口 UI + Room `sync_device` 跨传输记录；`minSdk 24` / `compileSdk 36`，XML + ViewBinding，无 Jetpack Compose）。
- **必读材料与 Skill**：
  - 架构基线：`docs/adr/0001-camera-connection-ownership.md`、`docs/adr/0002-ptp-layer-rewrite.md`
  - 既有 PTP 调研：`docs/research/2026-11-16-generic-ptp-event-channel.md`、`docs/research/2026-11-16-vendor-event-channels.md`、`docs/research/2026-11-16-usb-connect-button.md`
  - Wi-Fi PTP/IP 一轮调研基线（已回填进各已关闭工单）：`docs/research/2026-11-29-ptpip-wire-protocol-and-event-channel.md`、`docs/research/2026-11-29-vendor-wifi-ptpip-compatibility.md`、`docs/research/2026-11-29-android-wifi-binding-discovery-and-qr.md`、`docs/research/2026-11-29-camera-ble-wifi-wakeup-feasibility.md`
  - 领域词汇表：`CONTEXT.md`
  - 每个会话推进工单时应查阅的 Skill：`grilling`、`domain-modeling`；涉及 UI/交互原型时查阅 `prototype`、`frontend-design`；涉及传输与模块边界重构时查阅 `codebase-design`；涉及事实调查时查阅 `research`。
- **固定偏好**：
  - 本地图采用**纯规划模式**（只做事实调研、决策与原型验证，最终收敛为 `.scratch/wifi-ptp/spec.md`，不在地图推进阶段编写生产业务代码）。
  - 严格延续 MIT 净室实现原则（`ADR 0002`）：PTP/IP 线协议、发现机制、厂商握手及可选 BLE 唤醒一律基于公开规范与公开协议事实设计，绝不抄录 GPL/LGPL 上游代码。
  - 延续单活跃会话与用户显式触发连接原则（`ADR 0001`）；若 Wi-Fi 场景需补充或修订具体条款，须在对应决策工单中显式记录。
  - 在所有给人类阅读的叙述、阻塞引用与索引中，一律使用**工单标题包裹链接**引用工单，绝不使用裸编号。

## Decisions so far

<!-- 索引：每个已关闭工单一行，足以判断相关性，然后顺着链接放大看工单保存的细节；未关闭的工单不列在此处 -->

- [标准 PTP/IP（CIPA DC-X005）双通道线协议与异步事件机制事实调研](wayfinder/01-ptpip-wire-protocol-and-event-channel-research.md): 唯一正式标准是 CIPA **DC-005-2005**（公开的 DC-X005 是数值被隐藏的草案、ISO 15740 无 PTP/IP Annex）；双 TCP 15740、7 步握手（30 s 预算、事件连接失败必须关命令连接）；包型 **14 种 `0x0001–0x000E`**，`0x000B=Cancel`/`0x000C=End_Data`；8 B 头、参数偏移 **18/14**、`Start_Data` 总长为 **u64**；无 ZLP/`ResetDevice`/`ClearHalt`，错误恢复只能 Cancel + 关两连接 + 重新握手；Event 带外推送且事件连接断即整条断（**禁止降级列表轮询**），`Probe` 只用于长事务、非心跳；仓库侧 6 组硬约束（容器解析器/`PtpTransport` 接口/会话方向/事件脱离相机锁/触发通道判据/禁止降级）与 JVM `FakePtpIpResponder` 32 条最小交互 + golden bytes。
- [Canon / Nikon / Sony 真机 Wi-Fi PTP/IP 接入、发现与认证差异调研](wayfinder/02-vendor-wifi-ptpip-compatibility-research.md): Canon 分水岭是 Wi-Fi 菜单有无 `Remote control (EOS Utility)`（明文 PTP/IP + GUID 配对 + 命令通道轮询 `0x9116`，未配对 GUID 回 `Init_Fail` reason 1，SSDP `ICPO-WFTEOSSystemService:1` + 主机反向 M-SEARCH 需稳定 UUID）；Nikon 分水岭是 `Connect to computer`（mDNS `_ptp._tcp` + TXT `apps=PAIR/$DSC`、4 位 PIN、一个 profile 只配一个 GUID，D750/D850 手机模式仍暴露 PTP/IP 传图，D5300 握手后即关 Event）；Sony 三条 lane（Send to Computer 老机仅传图且需 USB 预注册 GUID、PC Remote 新机、ScalarWebAPI HTTP 关 15740），新机身 `Access Authen.=On` 真相是 **15740 关闭、只开 22 走 SSH `direct-tcpip` 到 `localhost:15740`**（`Off` 即回明文 + Pairing）；无 USB `vendorId` 时以 `DeviceInfo.vendorExtensionId` 0x0B/0x0A/0x11 优先识别，Nikon ZR/Z8 受限 `0xFFFFFFFF` 需退回 manufacturer/model/mDNS TXT。
- [Android 7–15 相机热点路由绑定、局域网发现与扫码配网机制调研](wayfinder/03-android-wifi-binding-discovery-and-qr-research.md): API 29+ 走 `WifiNetworkSpecifier` + `requestNetwork()` + `Network.bindSocket()`（`bindProcessToNetwork()` 非首选；前台发起、进程退出即拆除，长传输需前台服务）；API 24–28 引导系统设置或用旧 API 并显式绑定；用户已手动连热点时用 `registerNetworkCallback(TRANSPORT_WIFI)` 定位 `Network`；`/proc/net/arp` 封禁、mDNS 指定 `Network` 需 API 33+、SSDP 需 `CHANGE_WIFI_MULTICAST_STATE` + `MulticastLock` + 接口绑定 + `bindSocket`、手机热点无客户端 IP 枚举 API；**重要修正：Canon/Nikon 机身二维码不是 Wi-Fi 凭据**（只有 Sony `W01:` 私有 QR + 标准 `WIFI:`），扫码选 Apache-2.0 `ZXing core 3.5.4` 610 KB + CameraX 2.57 MB，排除 9.9 MB 非 OSS 带遥测的 ML Kit bundled。
- [Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性调研](wayfinder/04-camera-ble-wifi-wakeup-feasibility-research.md): Canon 绿/Tier A——官方支持关机 BLE→Wi-Fi，GATT 公开（握手 `00010000-…`、Wi-Fi `00020000-…` 写 `0x0a` 读 `0xf20a/0xf20e` 写 `01` 启 AP、电源 `0xf307` 写 `03` 唤醒），无应用层私钥、可 MIT 净室，作**可选加速**并以扫码/手动兜底（注意它只进 `Connect to smartphone` 模式）；Nikon 黄/Tier B 暂缓——静态 Blowfish + BR/EDR 双栈绑定、BLE 地址旋转、API 24–36 无公开 `createBond(transport)`，且熄屏只能重连不能唤醒机身（ROI 低）；Sony 红/Tier C 排除——`CC00` 只有服务表、无公开启 AP 命令序列，公开事实不足以净室实现；附 API 24–36 权限代价（31+ `BLUETOOTH_SCAN/CONNECT`、33+ `NEARBY_WIFI_DEVICES`、34+ `connectedDevice` FGS）。
- [多传输连接生命周期、跨通道设备身份与 BLE/厂商支持范围决策](wayfinder/05-connection-lifecycle-device-identity-and-ble-scope.md): 确立「优先 IP:Port（默认 15740）直连」为一级入口（自动发现与扫码作辅助）；延续 ADR 0001 单活跃会话互斥（USB/Wi-Fi 切换需确认）、Wi-Fi 联机挂轻量 `connectedDevice` 前台服务保活、断链后显式手动重连；端点配置（`WifiCameraEndpoint` + 持久化 16B `InitiatorGuid`）与同步游标（`SyncDevice`）分离且 USB/Wi-Fi 游标隔离防 handle 重排误下整卡；v1 聚焦明文 PTP/IP（Canon EOS Utility、Nikon Connect to computer + 手机模式有限兼容、Sony PC Remote `Access Authen.=Off` + 22 端口诊断引导）、扫码收敛为 Sony `W01:` + 标准 `WIFI:`（ZXing core）；BLE 唤醒与 Sony SSH 隧道移入 Out of scope；同步更新 `CONTEXT.md` 并落盘 `docs/adr/0013-wifi-ptpip-scope-ownership-and-identity.md`。

## Not yet specified

<!-- 所有迷雾区块均已毕业为正式工单（双传输协议重构、Wi-Fi 网络与持久化规范、测试基建与规范总装），地图通往目的地的路径已全部具象化 -->

## Out of scope

<!-- 被判定在目的地之外的工作；关闭，永不毕业 -->

- **非 PTP 厂商专有 Wi-Fi HTTP/私有协议**：Canon CCAPI（HTTP/REST）、Sony Camera Remote API（HTTP/JSON-RPC）、Fujifilm 私有无线协议（55740 变体）等均不纳入本次标准 PTP/IP 规范。
- **相机远程控制能力**：延续 `ADR 0002` 确立的产品边界，不新增远程快门、Bulb、实时取景（LiveView）、曝光参数读写或对焦/变焦控制，仅覆盖联机照片同步（Sync）与既有相机端删除（DeleteOnCamera）。
- **在地图推进阶段直接落地生产业务代码**：本地图专注于消除迷雾并交付 `.scratch/wifi-ptp/spec.md`，生产实现待规范定稿后交接执行。
- **BLE 蓝牙唤醒相机 Wi-Fi**：经实证调研（见 [Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性调研](wayfinder/04-camera-ble-wifi-wakeup-feasibility-research.md)），Sony `CC00` 无公开启动 AP 命令、Nikon 需经典蓝牙双栈且熄屏无法唤醒机身、Canon BLE 唤醒仅进入私有 `Connect to smartphone` 模式而非标准 PTP/IP `EOS Utility` 模式，v1 整体排除。
- **Sony 新机身 `Access Authen. = On` 的 SSH `direct-tcpip` 隧道**：v1 聚焦标准明文 PTP/IP（检测到 22 开放而 15740 关闭时引导用户将机身切至 `Access Authen. = Off`），内嵌 SSH 客户端、host key 指纹校验与凭据管理留待后续独立演进。
