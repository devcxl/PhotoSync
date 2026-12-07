# Canon / Nikon / Sony 真机 Wi-Fi PTP/IP 接入、发现与认证差异调研

**日期**: 2026-11-29
**状态**: 调研（Wayfinder Research 工单）
**范围**: 只回答“哪些机身/模式暴露标准 PTP/IP、怎么被发现、怎么配对/认证、事件通道怎么表现”，不设计功能、不改代码。

本文的证据分四级，正文逐条标注：

- **【一手】** 厂商规范/厂商帮助文档/相机自己返回的 `DeviceInfo` 转储；
- **【设备实测】** 公开的抓包、日志、硬件探针记录（含个人/社区实测）；
- **【参考实现】** libgphoto2、alpha2go、CHDK 辅助脚本等开源实现的源码与注释；
- **【二手】** 逆向分析文章、论坛/邮件列表结论，只作旁证，不单独承载结论。

> 透明性说明：本文没有新增真机实验；“设备实测”指公开可查的实机日志、抓包或探针记录（含个人/社区）。凡是只靠单一二手来源的结论，正文都标了中/低置信度。

> 说明：PTP/IP 的正式文本是 CIPA DC-X005-2005（草案）。该草案只规定传输层，不规定发现协议，也不规定厂商配对策略；因此“发现/配对”部分大量依赖厂商帮助文档与实测记录，本文会明确标出置信度。

---

## 1. 结论速览

1. **三家都使用同一个传输层**：TCP 15740，两条连接（Command/Data + Event），`Init_Command_Request` 携带 16 字节 GUID、UTF-16LE FriendlyName、4 字节协议版本；拒绝时 `Init_Fail` 带 4 字节 reason。GUID 是三家配对的共同主键，FriendlyName 基本只用于显示。
2. **Canon 的分水岭是“Wi-Fi 功能里有没有 `Remote control (EOS Utility)` / `Connect to EOS Utility`”**，不是机身年份。2012 年的 EOS 6D 就有；2023 年的 EOS R100 也有。没有该模式的机身只能走 USB、WFT 附件、Camera Connect 的 Canon 私有服务，或只提供 HTTP 的 CCAPI。Canon 的 EOS Utility PTP/IP 是**明文**，没有 TLS，也没有密码；首次配对需要机身确认，之后靠稳定 GUID 自动重连。
3. **Nikon 的分水岭是“有没有 `Connect to computer` 网络配置”**。Z9/Z8/Z6III/Z7II/Z6II/Z7/Z6/Z5/Zf/Z50/Z30/Zfc/ZR/D780/D6 内置 Wi-Fi 可直接与电脑配对；D850/D750/D500/D7200 的内置 Wi-Fi 不能配电脑，PC 控制要走 WT-7 等附件。但 D750/D850/D5300/D5500 的内置 Wi-Fi 在“智能手机/ SnapBridge”模式下仍会暴露 PTP/IP（传图用），只是操作集与 PC 控制不同。Nikon 新版 Z 机身用**机身显示的 PIN/认证码**配对，配对按网络 profile 绑定**一个**主机 GUID；未配对 profile 接受任意 GUID，已配对 profile 对其他 GUID 直接回 `Init_Fail reason 1`。
4. **Sony 不是“新款一律锁死”，而是三条 lane**：
   - **Send to Computer（仅传图）**：老机身（A7 III/A7R III/A6400 等）也暴露 PTP/IP，但要求先用 USB 把主机 GUID 注册进机身，且只传图、不控制；
   - **PC Remote over Wi-Fi（可控制）**：A7R IV / A9 II / A7S III / A1 / A7 IV / A7R V / A6700 / FX3 / FX30 / ZV-E1 等支持；A7 III、A6400 不支持 PC Remote over Wi-Fi；
   - **ScalarWebAPI（HTTP/JSON）**：A7 III/A6400 等老机身 Wi-Fi Direct 下只开 HTTP（64321/10000），15740 关闭。
5. **Sony 新机身（A7 IV/A7R V/A6700/FX3/FX30/ZV-E1 等，`Access Authen.` 默认 On）的认证壁垒是 SSH，不是 TLS/HTTPS，也不是配对码，也不是“只能用 SDK”**。`Access Authen. = On` 时，15740 端口关闭，只开 22 端口；PTP/IP 被 SSH 隧道承载（`direct-tcpip` 到 `localhost:15740`），使用机身显示的用户名/密码和 host key 指纹。把它设为 `Off` 就回到明文 PTP/IP + 首次配对。alpha2go 已在 α6700 上无 SDK 打通这条 SSH 路径；FX30 社区项目也在 `Access Authen. = Off` 下打通明文 PTP/IP。
6. **事件通道三家行为完全不同**：Canon EOS 基本不用 PTP/IP Event 连接，靠命令通道轮询 `0x9116`；Nikon 既有 `0x90C7` 轮询，也会在 Event 通道发 `0x4008`（配对完成）等事件，老机身（D5300）甚至握手后立刻关闭 Event 连接；Sony 在 Event 通道发 `0xC2xx`，`0x9201/0x9202` 是 SDIO 握手操作而不是事件。**没有 USB `vendorId` 时，优先用 `DeviceInfo.vendorExtensionId`（Nikon `0x0A`、Canon `0x0B`、Sony `0x11`），再用 manufacturer/operations 交叉验证；但 Nikon 新机身（ZR/Z8）会返回 `0xFFFFFFFF` 的受限 DeviceInfo，不能只靠它判断能力。**

**工单四问的对应章节**：

| 问题 | 章节 |
|---|---|
| Q1 机型/模式分水岭、哪些不暴露 PTP/IP | §3.1、§4.1、§5.1，汇总见 §6 的负例清单 |
| Q2 发现协议、GUID/FriendlyName 配对、拒绝码 | §3.2/§3.3、§4.2/§4.3、§5.2/§5.3，汇总见 §6 |
| Q3 Sony 新机身的认证/加密壁垒、无 SDK 可接入范围 | §5.3、§5.4 |
| Q4 Wi-Fi 下厂商事件/握手差异、无 vendorId 的 profile 识别 | §3.4、§4.4、§5.5、§7 |

---

## 2. PTP/IP 基线（三家共同部分）

### 2.1 传输与连接

CIPA DC-X005-2005 §2.2 规定两条 TCP 连接：

- **Command/Data Connection**：主机发起，承载 Operation Request / Response / Data；
- **Event Connection**：主机在收到 `Init_Command_Ack` 后发起，承载 Event。

默认端口 **15740/TCP**（§4，IANA 已分配）。PTP/IP 包格式为：

| 字段 | 长度 | 说明 |
|---|---|---|
| Length | 4 | 整包长度，little-endian |
| Packet Type | 4 | 1..14（见下表） |
| Payload | Length-8 | 类型相关 |

| Type | 方向 | 名称 | 关键载荷 |
|---|---|---|---|
| 1 | I→R | Init_Command_Request | GUID(16) + FriendlyName(UTF-16LE, NUL 结尾) + ProtocolVersion(4) |
| 2 | R→I | Init_Command_Ack | ConnectionNumber(4) + Responder GUID(16) + FriendlyName + ProtocolVersion |
| 3 | I→R | Init_Event_Request | ConnectionNumber(4) |
| 4 | R→I | Init_Event_Ack | 无 |
| 5 | R→I | Init_Fail | Reason(4) |
| 6 | I→R | Operation Request | DataPhaseInfo(4) + OpCode(2) + TransactionID(4) + 最多 5 个参数 |
| 7 | R→I | Operation Response | ResponseCode(2) + TransactionID(4) + 参数 |
| 8 | R→I | Event | EventCode(2) + 参数 |
| 9 | 双向 | Start Data Packet | TransactionID(4) + 总数据长度(4) |
| 10 | 双向 | Data Packet | TransactionID(4) + 数据 |
| 11 | I→R | Cancel Transaction | TransactionID(4) |
| 12 | 双向 | End Data Packet | TransactionID(4) + 数据 |
| 13 | 双向 | Probe Request（gphoto 文档称 Ping） | 无，用于存活探测 |
| 14 | 双向 | Probe Response（gphoto 文档称 Pong） | 无 |

来源：CIPA DC-X005-2005 §2.3.1–§2.3.14 给出包布局；草案正文把 Packet Type 数值写成 `0x0000NNNN` 占位，**具体数值 1–14 来自 libgphoto2 的 `camlibs/ptp2/PTPIP.TXT`/`ptpip.html` 实测逆向**。1–12 与三家公开抓包一致；13/14 在草案章节顺序上对应 Probe Request/Response，gphoto 文档把它们称为 Ping/Pong（同一存活探测机制的两种叫法）。
<https://www.cipa.jp/std/documents/e/DC-X005.pdf>

### 2.2 GUID、FriendlyName、拒绝码

- **GUID 16 字节**。全 `0xFF` 是“匿名”GUID，是否接受由 Responder 决定（CIPA §2.3.1 注）。
- **FriendlyName** 是 NUL 结尾的 Unicode 字符串，规范建议最大 40 个 Unicode 字符（含结尾 NUL）；不用时也必须放一个 NUL（§2.3.1/§2.3.2）。
- **Init_Fail reason**（CIPA §2.3.5）：规范定义了 `FAIL_REJECTED_INITIATOR`（bonding 拒绝）、`FAIL_BUSY`（连接数已满）、`FAIL_UNSPECIFIED`（其它）三种语义，但公开草案的正文把数值写成 `0x0000NNNN` 占位，**没有给出具体数字**。实测中 Nikon ZR 与其他 GUID 的场景使用 **reason 1**，社区普遍按 1/2/3 对应上述三种语义；本文只把 **reason 1 = 拒绝未配对 Initiator** 当作实测事实，2/3 视为约定而非规范原文。
- **Connection Number** 由 Responder 分配，只用于把 Event 连接关联到同一条 PTP/IP 会话。
- **PTP/IP 不规定发现协议**。CIPA §5.2 明确列出四种可选：手工 IP、Zeroconf、UPnP、任意其它机制；并建议把设备 GUID 放进公告包。因此 Canon 用 SSDP+mDNS、Nikon 用 mDNS、Sony 用 SSDP，都是厂商选择，不是 PTP/IP 强制。

### 2.3 与 PTP 容器的关系

PTP/IP 的 Operation Request 直接携带 PTP opcode 与参数；Data 阶段被拆成 Start/Data/End 包，每个包前多一个 4 字节 TransactionID。也就是说：

- USB 上的 `PtpTransport.writeContainer/readHeader/readBody` 不能直接复用；PTP/IP 需要自己的帧层，把 Start/Data/End 重新拼成 PTP 数据容器；
- PTP/IP 没有 USB 的 ZLP、`ResetDevice 0x66`、端点 halt 概念；`PtpTransport.resetDevice()` 在 IP 传输上应是 no-op 或“重连”；
- Event 连接是独立 socket，不能与命令 socket 混读。

---

## 3. Canon

### 3.1 哪些机身/模式暴露 PTP/IP

Canon 的 Wi-Fi 菜单里有两个不同世界：

| 模式 | 协议 | 用途 | 是否 PTP/IP |
|---|---|---|---|
| `Remote control (EOS Utility)` / 新款菜单 `Connect to EOS Utility` | PTP/IP（15740） | 电脑遥控、传图、Live View | **是** |
| `Connect to smartphone` | Canon 私有 PTP/IP 服务（第三方实现旁证） | Camera Connect | 多数机型是，但配对/服务不同，见 3.3 |
| `Camera Control API`（CCAPI） | HTTP（默认 8080） | 第三方 HTTP 控制 | 否 |
| `WFT Server` | HTTP | 浏览器遥控 | 否 |
| `Print from Wi-Fi printer` / `Upload to Web` | 其它 | 打印/上传 | 否 |

**有内置 Wi-Fi 且官方文档明确有 EOS Utility 模式的代表机型**（不是穷举）：

| 机型 | 证据 | 置信度 |
|---|---|---|
| EOS 6D (2012) | Canon《EOS 6D Wi-Fi Function Instruction Manual》第 93 页“Operate the camera remotely using EOS Utility” | 高【一手】 |
| EOS 70D / 80D | Canon 支持页“Using EOS Utility 3.x ... (Wi-Fi Function: Easy Connection) (EOS 80D)” | 高【一手】 |
| EOS 5D Mark IV (2016) | Canon《EOS 5D Mark IV Wi-Fi Function Instruction Manual》第 43/99 页 | 高【一手】 |
| EOS 6D Mark II / 77D / 800D / 200D | 同代菜单与 Canon 支持页；见 Kuuvik 兼容表 | 中高【一手+二手】 |
| EOS R / RP | EOS RP 官方规格“Wi-Fi Features supported: EOS Utility...”与 Canon 支持页；EOS R 同代菜单 | 高（RP）/ 中高（R）【一手】 |
| EOS R5 / R6 / R6 Mark II | Canon R5/R6 产品手册“Remote control (EOS Utility)” | 高【一手】 |
| EOS R7 / R10 | Canon R7/R10 手册同段（R10 支持页亦列出 EOS Utility） | 中高【一手】 |
| EOS R8 / R50 / R100 | Canon R8/R50/R100 手册“Connecting to EOS Utility” | 高【一手】 |
| EOS R3 / R1 / R5 Mark II / R6 Mark III / R50 V / R6 V | 同代菜单与 Canon 支持页/规格 | 中高【一手】 |

**没有内置 Wi-Fi、需要 WFT/W-E1 才有 EOS Utility PTP/IP 的代表机型**：

- EOS 5D Mark III + WFT-E7；EOS 7D Mark II + WFT-E7 或 W-E1；EOS 5DS / 5DS R + W-E1（或 WFT-E7）；EOS-1D X + WFT-E6/E8；EOS-1D C + WFT-E6；EOS-1D X Mark II + WFT-E8；EOS-1D X Mark III + WFT-E9；EOS R5 C + WFT-R10。
- 证据：Canon《W-E1 Wi-Fi Adapter》手册（W-E1 用于 7D Mark II / 5DS / 5DS R）；Kuuvik Capture 技术规格的“WFT-xx”表。<https://www.bhphotovideo.com/lit_files/395158.pdf>

**没有 EOS Utility 模式、因而不暴露“电脑 PTP/IP”的 Canon 机型**：

- 没有 Wi-Fi 的老 DSLR（5D Mark II、1D Mark IV 等）：只有 USB；要 PTP/IP 必须加 WFT。
- 没有 EOS Utility 模式的 Wi-Fi 机型：PowerShot G5 X Mark II、G7 X Mark III、SX70 HS、PowerShot V10、PowerShot ZOOM 等。它们的 Wi-Fi 遥控走 **Camera Connect**（Canon 的智能手机服务，第三方实现旁证其底层也是 PTP/IP，但配对/服务与 EOS Utility 不同，第三方客户端兼容性未验证）；CCAPI 是另一条 HTTP lane（默认 8080，需要一次性 USB 激活）。
- 注意：EOS R5/R6/R7/R10/R50/R100/R8/RP/M50 II/M200/90D/M6 II 等既支持 EOS Utility PTP/IP，也支持 CCAPI。**CCAPI 是附加 lane，不是 PTP/IP 的替代品**。CCAPI 需要一次性 USB 激活工具（R1/R5 II/R6 III/R50 V/R6 V 等新机出厂已启用），默认端口 8080，可配置 Basic/Digest 认证（第三方文档，未由 Canon 公开规范逐条核对）。

**分水岭总结**：Canon 看“Wi-Fi 功能菜单里有没有 EOS Utility 模式”，而不是看年份或价位。2012 年的 6D 有，2023 年的 R100 也有；没有该模式的机型只能 USB/WFT/CCAPI。

### 3.2 发现

**SSDP（UPnP）**【设备实测/参考实现】：

- 组播地址 `239.255.255.250:1900`。
- EOS Utility / WFT 模式公告的服务类型：`urn:schemas-canon-com:service:ICPO-WFTEOSSystemService:1`。
- Camera Connect（智能手机）模式公告：`urn:schemas-canon-com:service:ICPO-SmartPhoneEOSSystemService:1`。
- `LOCATION` 形如 `http://<camera-ip>:49152/upnp/CameraDevDesc.xml`；`SERVER` 为 `Camera OS/1.0 UPnP/1.0 Canon Device Discovery/1.0`。
- 例：EOS 70D 的 `alive` 包使用 `ICPO-WFTEOSSystemService`；EOS 6D 在智能手机模式下使用 `ICPO-SmartPhoneEOSSystemService`。
  来源：Julian Schroden 的 PTP/IP 逆向文章（2023）与 airmtp 的 SSDP 样例。<https://julianschroden.com/post/2023-05-10-pairing-and-initializing-a-ptp-ip-connection-with-a-canon-eos-camera/>、<https://github.com/shezi/airmtp/blob/master/ssdp.py>

**mDNS/DNS-SD**【设备实测/参考实现】：

- Canon 的 Wi-Fi 发现同时涉及 SSDP 与 mDNS。Cascable 的排障文档写明：EOS Utility 模式需要放行 UDP 5353，Camera Connect/SSDP 模式需要放行 UDP 1900。EOS Utility 的主发现路径是 SSDP；mDNS 更多出现在相机侧的配对/设备列表流程。
  <https://cascable.app/help/troubleshooting/>
- Canon 在配对/发现时可能**反向**发 `M-SEARCH` 找主机：相机向 `upnp:rootdevice` 发查询，要求主机用带固定 UUID 的 UPnP 响应 + 设备描述 XML 回答，然后相机把主机列在“Add a Device”列表里。CHDK 的 `ptpip-canon-helpers` 就是做这件事的：监听 UDP 1900、回答 M-SEARCH、提供 XML，并用持久化 UUID 文件保证每次连接一致。
  <https://github.com/reyalpchdk/ptpip-canon-helpers>
- 相机还会查询 `_ptp-init._tcp.local`（CHDK 论坛实测）。这说明 Canon 的 mDNS 有两个方向：主机找相机（EOS Utility 公告）与相机找主机（配对列表）。
- 2013 年 ERNW 的研究记录：Canon 在 mDNS TXT 里放 `tid.canon.com`，内容是**混淆过的 16 字节 GUID**；主机名不参与校验。该结论来自逆向演讲，属于二手，但与后来的 PTP/IP 抓包一致。
  <https://archive.conference.hitb.org/hitbsecconf2013ams/materials/D1T2%20-%20Daniel%20Mende%20-%20Paparazzi%20Over%20IP.pdf>

**默认 IP**【设备实测/二手】：

- Canon ad-hoc/相机热点模式常见 `192.168.1.2`（Airnef 文档：“Canon 的 ad hoc 地址通常是 192.168.1.2”）。
- 也有 `192.168.1.10` 的 SSDP 实测（EOS 6D 抓包），以及 `192.168.1.1` 的社区示例（darkgrade README 的 EOS 80D 示例，未标注为实测）。Canon 的相机热点网段通常是 `192.168.1.0/24`，但机身地址随“Easy connection / 手动设置”而变。
- **不要硬编码**：优先从 SSDP `LOCATION` 里取 IP；取不到再让用户输入/扫网段。置信度中。

### 3.3 配对与 Init 行为

**首次配对（机身确认）**【一手+设备实测】：

1. 机身进入 `Remote control (EOS Utility)`，选择 `Camera access point mode` 或 `Infrastructure mode`；
2. 相机显示“Start pairing devices”/设备列表；
3. 主机用 **GUID + FriendlyName** 发 `Init_Command_Request`；
4. 相机屏幕上出现该主机（名字来自 FriendlyName，IP/MAC 来自发现层），用户按 OK 确认；
5. 相机保存“connection setting”，键值是 GUID（FriendlyName 也保存，但实测主机名不参与校验）；
6. 下次同一 GUID 直接重连，无需再次配对。EOS 6D 手册明确“最多可注册 3 个 EOS Utility 连接设置”，并写明“配对后继续使用同一相机和电脑则无需再次配对”。

**GUID 与长度**【一手规范+设备实测】：

- GUID 固定 16 字节，不能变长；Canon 用 GUID 匹配已保存的 connection setting。
- FriendlyName 是 UTF-16LE、NUL 结尾，规范上限 40 个 Unicode 字符；Canon 实测接受 “iPhone”“PC miniPtp”“Darkgrade darkgrade01” 等，未见更严格的机身侧长度限制。
- 主机必须**持久化 GUID**；每次连接用同一个值。在需要相机端“Add a Device”列表的机型/流程中，Canon 还要求主机用同一个 UUID 回答 SSDP（CHDK helper 的 README 明确“Cameras require a UPnP response from the corresponding GUID for every connection after pairing completes”）。
- 2013 年研究称 Canon 的 `Init_Command_Request` 认证“无论 GUID/name 是否正确都会成功”，但同一份材料又说 GUID 会与已配对值比对；这两句互相矛盾。2019 年 gphoto-devel 的 EOS 80D 实测直接推翻“无条件成功”：未配对 GUID 收到 `Init_Fail reason 1`。因此本文采信“GUID 必须匹配”的实测。

**重复连接/占用**【二手但具体】：

- Canon 同一时间只允许一个 PTP/IP 客户端。已有客户端连接时，新客户端可能被拒；2013 年研究记录了用 TCP RST 踢掉现有连接后重放的攻击。新款固件是否仍允许 RST 抢占未验证。
- 相机进入休眠/自动关机、开卡槽/电池盖会断开 Wi-Fi；需要重新连接。

**拒绝码**【设备实测】：

- EOS 80D：未配对 GUID → `Init_Fail`，reason `0x00000001`。
  来源：gphoto-devel 2019-10-27 邮件（Marcus Meissner 分析 EOS 80D 日志）。
  <https://www.mail-archive.com/gphoto-devel@lists.sourceforge.net/msg00512.html>
- libgphoto2 把任何 `Init_Fail` 一律映射为 `PTP_RC_AccessDenied`（`ptpip.c:504-505`），不区分 reason；这对诊断不友好，但对“未配对/忙/其它”都给出同一个上层错误。
- 规范定义的 reason 2/3 在 Canon 上未见到公开实测；社区按规范语义分别理解为“已有连接/资源不足”和“其它”，但草案正文未给数值。

**对 PhotoSync 的含义**：Canon 侧要实现的不只是 PTP/IP 客户端，还要能**被相机发现**（SSDP 响应 + 稳定 UUID + 描述 XML），否则“Add a Device”列表里不会出现本机，首次配对无法完成。只做 TCP 15740 客户端在已配对后可重连，但首次配对会卡住。

### 3.4 事件与厂商握手（Wi-Fi 下）

Canon EOS 的 PTP/IP 初始化顺序（实测）：

1. `OpenSession (0x1002)`；
2. `SetRemoteMode (0x9114)`，参数 `1`；
3. `SetEventMode (0x9115)`，参数 `1`；
4. 之后主机轮询 `EOS_GetEvent (0x9116)`。

来源：Julian Schroden 的抓包（EOS 70D）；gphoto2 issue #356 的 EOS R PTP/IP 日志中也能看到 `0x9116` 被当作普通 PTP 操作发送。
<https://github.com/gphoto/gphoto2/issues/356>

关键行为：

- **Event TCP 连接仍然要建立并完成 `Init_Event_Request/Ack`**，但 Canon EOS 固件不通过它推送标准事件；实际事件来自命令通道的 `0x9116` 返回的 `0xC1xx` TLV 块。Julian 的文章原文：“While the event socket is part of the PTP/IP specification, Canon EOS cameras use a proprietary event reporting mechanism based on polling events through the command channel.”
- `0x9114/0x9115/0x9116` 在 Wi-Fi 与 USB 上是同一套 opcode/语义；差别只在传输层。现有 `VendorProfile.kt` 的 Canon 实现大概率可以直接复用，但 R5/R6 之后的新机身是否仍接受 `0x9114/0x9115` 需要逐机型实测（`0x9116` 已在 EOS R 的 PTP/IP 日志中出现）。
- `0x9116` 是非阻塞的：没事件时返回空块；主机应反复调用直到空。`0x911D EOS_KeepDeviceOn` 在 Wi-Fi 下是否仍需要/仍有效，未见公开实测；按 USB 经验应保留（约 10 s 一次）。
- Canon 对标准 `0x4002 ObjectAdded` 的态度与 USB 相同：部分机身广告但 EOS 分支不投递；不要依赖它。

**置信度**：机制与 opcode 高【一手+参考实现】；Wi-Fi 下 `0x911D` 的必要性、R5/R6 之后机型的事件差异中【未验证】。

### 3.5 Canon 的未验证项

- EOS R5/R6/R6 II/R8/R100 在“卡+PC 同时保存”下，Wi-Fi 事件是 `DirItemCreated` 还是 `DirItemRequestTransfer`，是否两者都发。
- 新款机身（R50/R100/R5 II/R6 III）首次配对是否仍只认 GUID、是否还要求主机 SSDP 响应。
- Canon 相机热点模式的实际 IP 分配策略（Easy connection 是否固定 `192.168.1.2`）随固件/机型的变化。
- CCAPI 的 SSDP 服务名与认证细节（Basic/Digest）未在本文展开；它与 PTP/IP 是两条独立 lane。
- Canon EOS Utility 主机侧的 mDNS 服务类型没有公开文档；目前能确认的是相机侧会查 `_ptp-init._tcp.local`，主路径仍是 SSDP `ICPO-WFTEOSSystemService:1`。

---

## 4. Nikon

### 4.1 哪些机身/模式暴露 PTP/IP

Nikon 的 Wi-Fi 有两条产品线：

| 类别 | 代表机型 | 与电脑的 PTP/IP | 与手机的 PTP/IP | 说明 |
|---|---|---|---|---|
| 内置 Wi-Fi + `Connect to computer` | Z9, Z8, Z6III, Z7II, Z6II, Z7, Z6, Z5II C, Z5II, Z5, Zf, Z50II, Z50, Z30, Zfc, ZR, D6, D780 | **是**（WTU 配对） | 是（SnapBridge） | 官方 WTU 支持列表 |
| 内置 Wi-Fi 但不能配电脑 | D850, D750, D500, D7200 | 否（需 WT-7 等） | 是（SnapBridge/WMU） | 官方 WTU 明确“cannot be paired with a computer via built-in wireless LAN” |
| 内置 Wi-Fi 的消费级 DSLR | D5300, D5500, D5600 等 | 否（未列 WTU） | 是（WMU，PTP/IP） | 社区实测可直接 `gphoto2 --port ptpip:192.168.1.1` |
| WT 附件 | WT-7 (Z7II/Z7/Z6II/Z6/D850/D810/D810A/D780/D750/D500/D7200)、WT-6 (D6/D5)、WT-5 (D5/D4S/D4)、WT-4、UT-1 | **是** | — | WTU 配对 |
| Nikon 1 / Coolpix | V1/J1/S1、Coolpix P* | 部分 | 部分 | PTP/IP 存在但事件不可靠，不是本工单重点 |

来源：

- Nikon《Wireless Transmitter Utility Help》“Cameras with Built-in Wireless LAN”：列出 Z9/Z8/Z6III/Z7II/Z6II/Z7/Z6/Z5II C/Z5II/Z5/Zf/Z50II/Z50/Z30/Zfc/ZR/D6/D780；并明确 D850/D750/D500/D7200 不能用内置 Wi-Fi 配电脑，需网络附件。
  <https://www.nikonimglib.com/wt4su/onlinehelp/en/02_pairing_01.html>
- Nikon WTU 下载页的支持设备列表（WT-7 兼容机型等）。
  <https://downloadcenter.nikonimglib.com/en/download/sw/277.html>
- Nikon Z6III 手册“Computers: Connecting via Wireless LAN”：TCP 15740 + UDP 5353，WTU 配对，认证码。
  <https://onlinemanual.nikonimglib.com/z6III/en/computers_connecting_via_wireless_lan_93.html>

**关键区分**：D750/D850 的“内置 Wi-Fi 不能配电脑”不等于“没有 PTP/IP”。gphoto-devel 2019 年线程里，维护者明确用 **Nikon D750 和 Z6 通过 Wi-Fi** 复现 PTP/IP 下载（`gphoto2 --port ptpip:...`），D850 也有 PTP/IP 下载日志。说明这些机身的内置 Wi-Fi 在 SnapBridge/智能手机模式下仍暴露 PTP/IP，只是操作集/配对方式与“Connect to computer”不同。
<https://sourceforge.net/p/gphoto/mailman/message/36510376/>

### 4.2 发现

**mDNS/DNS-SD**【设备实测+一手】：

- Nikon 使用 UDP 5353（mDNS）与 TCP 15740。Nikon 官方防火墙说明在多份手册里重复：“TCP port 15740 and UDP port 5353 are used for connections to computers.”
  <https://cdn-10.nikon-cdn.com/pdf/manuals/wireless/WT-5_EN.pdf>
- Nikon ZR 的实测（libgphoto2 issue #1314）给出了现代 Z 机身的服务名：
  - 服务类型：**`_ptp._tcp`**；
  - 实例名：`ZR_<serial>`；
  - 端口：15740；
  - TXT：`apps=PAIR`（当前 profile 未配对）或 `apps=$DSC`（已配对），另有 `ver=1`、`seq=<变化值>`、`pid=458`、`vid=A`、`guid=04b00458-0000-1001-8001-...`（相机自身 GUID，前两段对应 Nikon USB vendor ID `04b0` 与 `0458`）。
  <https://github.com/gphoto/libgphoto2/issues/1314>
- 老款 WTU/WT 附件是否用同一个 `_ptp._tcp` 服务名，公开材料没有逐字确认；Nikon 手册只给 UDP 5353 + TCP 15740，WTU 通过“相机名字出现在列表”来发现。置信度：现代 Z 机身 高；老款 中。

**默认 IP**【一手】：

- Nikon 官方 WTU 帮助明确：`Direct connection to computer (access point mode)` 时，**相机 IP 固定为 `192.168.1.1`**；并提醒如果电脑已连到同一 IP 的路由器会冲突。
  <https://www.nikonimglib.com/wt4su/onlinehelp/en/02_pairing_01.html>
- Airnef 的二手总结补充：多数 Nikon 默认 `192.168.1.1`，部分较新机型默认 `192.168.0.1`。以机身屏幕/WTU 显示为准。
  <https://horshack-dpreview.github.io/airnef/>

**发现流程**：

1. 机身在 `Network settings → Create profile → Direct connection to computer` 建 profile；
2. 相机广播 mDNS `_ptp._tcp`，WTU 在列表里看到相机名；
3. 主机连上相机 SSID 后，WTU 用相机名选择并进入认证码步骤；
4. 配对完成后相机保存 profile，主机之后可直接按 IP 连接 PTP/IP。

### 4.3 配对与 Init 行为

**WTU 认证码（官方流程）**【一手】：

- 相机屏幕显示一个 authentication code；
- 用户在 WTU 里输入该码；
- 相机与 WTU 完成配对，相机提示“pairing complete”，用户按 OK；
- 之后 profile 名称在相机菜单里变绿表示已连接。
- 认证码长度：Nikon 帮助页没有写数字位数；ZR 的 PTP/IP PIN 实测是 **4 位**（见下）。不同代际/不同附件可能不同，**未逐机型验证**。

**ZR（fw 1.11）的 PTP/IP PIN 细节**【设备实测，非常具体】：

- 每个相机网络 profile 只保存**一个**已配对主机；
- GUID 固定 16 字节；FriendlyName 仍受 PTP/IP 规范 ≤40 Unicode 字符限制；
- 相机只按 `Init_Command_Request` 里的 **GUID** 识别主机；GUID 已配对时，换一个 FriendlyName 仍可连；
- 当前 profile 已配对时，其他 GUID 在握手阶段就被拒：`Init_Fail reason 0x00000001`；
- 当前 profile 未配对时，任意 GUID 都被接受（属性读可用；写未测）；
- 要配第二台电脑，必须在相机上新建另一个 profile；切换 profile 就切换允许的 GUID；
- 删除 profile 就删除配对。

**PIN 配对序列**：

1. 正常 `Init_Command_Request`（GUID + 主机名 + 版本 `0x00010000`），建立 Event 连接，`OpenSession(1)`；
2. `0x952B`（get pairing code）：无参数，data in；返回 `uint32` 位数 + 每字节一位数字（0x00–0x09，不是 ASCII）。例：`04 00 00 00 01 06 05 02` = `1652`；
3. `0x935A`（confirm pairing）：参数 1 = `0x00002001`，无 data；返回 `0x2001`；
4. 相机要求用户在机身上确认主机；保持连接；确认后相机在 Event 通道发 **`0x4008 DeviceInfoChanged`**；
5. 关闭两个 socket，**不要发 CloseSession**（相机会重置连接）；
6. 用**同一个 GUID** 重连；配对完成时相机可能重启 Wi-Fi，第一次会短暂 connection refused，需要重试几秒。
   <https://github.com/gphoto/libgphoto2/issues/1314>

**GUID 持久化的代际差异**【设备实测】：

- 现代 Z（ZR/Z8）：必须**稳定 GUID**；配对记录就是 GUID。
- 老款 D5300：社区实现发现**每次连接要用新 GUID**，复用 GUID 会被相机当成“废弃会话”拒绝（doby/nikon-transfer-wifi-dseries 的 PTP/IP 注意事项）。
  <https://github.com/doby/nikon-transfer-wifi-dseries>
- libgphoto2 的通用 PTP/IP 实现把 GUID 存在 gphoto settings 里（`ptpip.c:664-709`），因此对“要求稳定 GUID”的 Z 机身是正确做法；对 D5300 这类“要求新 GUID”的机身反而不匹配。**不能把 GUID 策略写死。**
- libgphoto2 注释还记录：Nikon WU-1* 适配器可能永远使用 `0011223344556677` 作为 GUID（`ptpip.c:29`）。

**重复连接/多主机**【设备实测】：

- ZR：一个 profile 一个主机；第二台电脑需要第二个 profile；不存在“同一 profile 多主机”。
- 老款 WMU/SnapBridge：通常只允许一个移动设备；具体并发行为未验证。

**拒绝码**：

- `0x00000001` = 当前 profile 已绑定其他 GUID（ZR 实测）。
- `0x00000002` = busy，`0x00000003` = unspecified（社区约定；公开草案正文把数值写成占位，Nikon 未见公开实测）。

**其它实测坑**：

- Nikon Z50：只用 gphoto2 直接连，相机能力能读出来，但相机随后提示“unable to connect”并退回菜单；必须先用 WTU 输入 PIN 完成 profile 配对，profile 才会保存。说明**PTP/IP 会话成功 ≠ 相机认为配对完成**。
  <https://discuss.pixls.us/t/nikon-z50-wireless/21208>
- Nikon Z6II：内置 Wi-Fi 下 `GetObjectInfo` 返回 `AccessDenied (0x200F)`，直到在相机上标记一张图待上传并发送 `0x9010 AdvancedTransfer` 才解除；该命令在没有待传图时会阻塞。
  <https://github.com/gphoto/libgphoto2/issues/976>
- Nikon Z8：PTP/IP 在 AP 模式下属性查询正常，在 STA（路由器）模式下大量 `0x2005`；DeviceInfo 只给下载能力。说明**接入方式（AP vs STA）会影响相机暴露的操作集**。
  <https://github.com/gphoto/libgphoto2/issues/1135>

### 4.4 事件与厂商握手（Wi-Fi 下）

- Nikon 的主机拉取操作是 `0x90C7 GetEvent`（无参数，data in）与 `0x941C GetEventEx`（多参数事件）。libgphoto2 的通用 `ptp_check_event` 在 `VendorExtensionID == 0x0A` 时优先走这两条，且与传输层无关；因此 Wi-Fi 下同样成立（`ptp.c:3611-3636`）。
- Event 连接不是“可选装饰”：ZR 配对完成事件 `0x4008` 就通过 PTP/IP Event 通道送达；这说明现代 Z 机身确实使用 Event 通道。
- 老款 D5300 的实测相反：Event 连接只用于完成握手，随后相机立即关闭它；相机不推送 PTP/IP 事件，新图只能靠轮询 `GetObjectHandles`（约 3 s）。
  <https://github.com/doby/nikon-transfer-wifi-dseries>
- `0x4002 ObjectAdded`：Nikon 是三家唯一在 USB DeviceInfo 里真正广告并使用的（Z6/Z9 转储）；Wi-Fi 下是否同样投递未逐机型验证。`0xC101`（SDRAM 抓拍）同理。
- DeviceInfo 不可靠：ZR 在配对前后都返回同样的受限列表（9 个操作：`1001 1002 1003 935A 9439 9440 9441 9442 952B`），`vendorExtensionId = 0xFFFFFFFF`，甚至不列 `GetDevicePropValue/SetDevicePropValue`，但属性读写实际可用。**新版 Nikon 不能用 DeviceInfo 判断能力，也不能用它判断是否已配对。**

### 4.5 Nikon 的未验证项

- D750/D850 内置 Wi-Fi 在 SnapBridge 模式下暴露的 PTP/IP 操作集（是否只读、能否 `GetObject`、是否需要 SnapBridge 配对证书）。
- Z8/Z9 在 Wi-Fi 下 `0x90C7`/`0x941C` 的可用性、Event 通道是否持续推送 `0x4002`。
- WTU 认证码的位数与算法（4 位是 ZR 实测，其他机型未逐台确认）。
- 老款 WT-7/WT-6 的 mDNS 服务名是否也是 `_ptp._tcp`。
- Nikon Z6II 的 `0x9010` AccessDenied 解除逻辑是否适用于 Z8/Z9。

---

## 5. Sony

### 5.1 三条 lane：先分清“传图”与“控制”

Sony 的 Wi-Fi 不是单一协议。必须先确认机身当前处于哪条 lane：

| Lane | 菜单/模式 | 协议 | 能力 | 典型机型 |
|---|---|---|---|---|
| A. Send to Computer | `Send to Computer`（老菜单） | PTP/IP 15740 + SSDP | **仅传图**，不控制 | A7 III、A7R III、A6400、A7 II、A6000 等 |
| B. PC Remote over Wi-Fi | `PC Remote Function` / `Remote Shoot Function` → `Wi-Fi Direct` 或 `Wi-Fi Access Point` | PTP/IP 15740（可选 SSH 隧道） | 遥控、Live View、传图 | A7R IV、A9 II、A7S III、A1、A7 IV、A7R V、A6700、FX3、FX30、ZV-E1、ZV-E10、A7C II/CR、A9 III、A1 II |
| C. ScalarWebAPI | `Send to Smartphone` / `Smart Remote Control` | HTTP/JSON（64321/10000） | 手机遥控、JPEG 传图 | A7 III、A7R III、A6400、A6100、ZV-1、ZV-E10（部分模式）等 |

**关键结论**：

- **A7 III / A7R III / A6400 不支持 PC Remote over Wi-Fi**。它们的 `PC Remote` 只在 USB 下可用；Wi-Fi 下是 ScalarWebAPI 或 Send to Computer。A6400 在 Smart Remote Control 模式下的硬件探针显示 Wi-Fi Direct 只开 64321，`15740` 关闭，PTP/IP 握手超时。
  <https://helpguide.sony.net/ilc/1720/v1/en/contents/TP0001629775.html>（A7 III USB Connection → PC Remote）
  <https://cephalochromoscope.net/c37b5365-bfae-4158-b949-2726e04f9ce7>（A6400 硬件记录，二手但具体）
- **A7R IV / A9 II 开始支持 PC Remote over Wi-Fi**（Wi-Fi Direct + Wi-Fi Access Point），但这一代没有公开的 SSH Access Authentication 文档，推测是明文 PTP/IP + 机身配对。置信度中。
  <https://helpguide.sony.net/ilc/1930/v1/en/contents/TP0002728092.html>
  <https://helpguide.sony.net/ilc/1960/v1/en/contents/TP0002798724.html>
- **A7S III / A1 / A7 IV / A7R V / A6700 / FX3 / FX30 / ZV-E1 这一代**：PC Remote over Wi-Fi + `Access Authen.`（SSH）。A7 IV/A7R V 的 Access Authen 需要固件 v2.00+，默认 `On`；A7S III 的部分帮助页版本也出现该菜单，但起始固件未确认。
  <https://helpguide.sony.net/ilc/2110/v1/en/contents/TP1000656591.html>
  <https://helpguide.sony.net/ilc/2110/v1/en/contents/TP1000954812.html>
  <https://helpguide.sony.net/ilc/2230/v1/en/contents/TP0002927440.html>
  <https://helpguide.sony.net/ilc/2320/v1/en/contents/0903_pc_remote_function.html>
- **A1 / A9 III / A1 II** 还支持有线 LAN + SSH Access Authentication（Remote Camera Tool 文档明确“communication data can be encrypted over an SSH connection”）。
  <https://www.sony.com/electronics/support/articles/DIRCT06012>

**Camera Remote SDK / Camera Remote Command 不是接入前提**：

- Sony 官方 SDK 支持 USB / Wired LAN / Wireless LAN，但需要申请/许可证；Camera Remote Command 是“PTP 的 Sony 私有扩展”，2024.1.0 才加入 PTP-IP，且只对企业客户开放。
  <https://support.d-imaging.sony.co.jp/app/sdk/en/>
  <https://support.d-imaging.sony.co.jp/app/cameraremotecommand/en/index.html>
- 但第三方完全可以在不依赖 SDK 的情况下说 PTP/IP：alpha2go 在 α6700 上直接实现 PTP/IP + Sony vendor 操作；FX30-Controller 在 `Access Authen. = Off` 下直接 PTP/IP。**“只能用闭源 SDK”是错误结论。**

### 5.2 发现

**SSDP/UPnP**【一手+设备实测】：

- 组播 `239.255.255.250:1900`。
- 老 Camera Remote API（ScalarWebAPI）的搜索目标：`ST: urn:schemas-sony-com:service:ScalarWebAPI:1`；响应 `LOCATION: http://192.168.122.1:64321/dd.xml`，`SERVER: UPnP/1.0 SonyImagingDevice/1.0`。
  Sony 官方《Camera Remote API beta Development Guide v1.20》§Device Discovery。
  <https://be-bright.github.io/assets/documents/Sony_CameraRemoteAPIbeta_DevelopmentGuide_v1.20.pdf>
- `dd.xml` 的 `serviceList` 通常包含：
  - `urn:schemas-sony-com:service:ScalarWebAPI:1`（老 HTTP API）；
  - `urn:schemas-sony-com:service:DigitalImaging:1`，`SCPDURL=/DigitalImagingDesc.xml`（新机的 DigitalImaging 能力描述）。
- 现代 PC Remote 的发现路径：SSDP → `dd.xml` → `DigitalImagingDesc.xml`（社区称 DID）→ 判断是否支持 PTP；ZV-E10 的逆向文档明确写了这条链路，并指出 `DID` 的 `X_ServerVersion` 与 media server 标志决定“PC Remote”还是“Smartphone Connect”。
  <https://github.com/peiyuanix/zv-e10-creators-app-patcher/blob/master/docs/en/01-how-it-works.md>
- 老 Sony 的 Send to Computer 模式：机身一开启该模式就向 `239.255.255.250:1900` 发 SSDP，并同时开 15740 PTP/IP server。
  <https://github.com/falk0069/sony-pm-alt>

**默认 IP 与端口**【一手+设备实测】：

- Wi-Fi Direct 下相机通常是 **`192.168.122.1`**（Sony 官方 Camera Remote API 示例、A6400 实测、ZV-1/A6700 实测都一致）；部分老机型/模式是 `192.168.0.1`。
- 常见端口：`64321`（UPnP HTTP/描述）、`10000`（ScalarWebAPI）、`60152`（Live View HTTP 流）、`15740`（PTP/IP）、`22`（SSH，仅 Access Authen On 时）。
- 相机热点 SSID 通常 `DIRECT-xxxx:<model>`，密码在机身 `Wi-Fi Direct Info.`/QR 码里。

**发现策略建议**：Sony 没有像 Nikon 那样统一的 `_ptp._tcp`；实际可用的是 SSDP + `dd.xml`/DID + 端口探测。alpha2go 的做法是 ARP + SSDP（`ssdp:all`，过滤含 “sony” 的响应/描述）+ 本地 /24 扫 15740，三者合并后逐个握手确认。
<https://github.com/knallli/alpha2go/blob/main/discovery/discovery.go>

### 5.3 认证/配对：三条 lane 各不同

**GUID/FriendlyName（Sony 共通）**：GUID 固定 16 字节；FriendlyName 仍按 PTP/IP 规范 ≤40 Unicode 字符。Send to Computer 的 GUID 必须等于 USB 预注册值（`00*8 + FF FF + MAC`）；PC Remote 的 GUID 由机身 Pairing 记录绑定，初始化相机时删除；SSH Access Authentication 则在 PTP/IP 之外再加一层凭据，GUID 本身不再是唯一门槛。

#### A. Send to Computer：USB 预注册 GUID

- 机身只接受**已通过 USB 注册过的主机 GUID**。Sony 的 PlayMemories Home / Wireless Auto Import 通过 USB 把主机 MAC 写入机身；之后 PTP/IP 的 `Init_Command_Request` 用该 GUID。
- GUID 生成规则（社区实测）：`8 × 0x00 + 0xFF 0xFF + 6 字节 MAC`，例如 `00:00:00:00:00:00:00:00:ff:ff:aa:bb:cc:dd:ee:ff`。也有实现直接取 MAC 前加 `FF FF`。
- **主机名不校验**：Airnef 实测把主机名从 “ICE” 改成 “Airnef”，只要 GUID 正确仍被接受。
- 只允许一个已注册主机；换主机要重新 USB 注册。
- 未注册/不匹配 GUID 的实测表现是 `Init_Fail`：gphoto2 日志里对应 `bad type returned 5`（这里的 5 是 PTP/IP 包类型 Init_Fail，不是 reason 值；Sony RX-100 II、A7 III Send to Computer 均有记录）。
- 这条 lane 只传图，不控制；进入该模式后留给主机连接/传输的窗口很短（sony-pm-alt 的实测记录为约 2 分钟），错过就要重新在机身上启动。
  来源：Airnef 开发者笔记、sony-pm-alt、sony-guid-setter。
  <https://horshack-dpreview.github.io/airnef/developer/>
  <https://github.com/falk0069/sony-pm-alt>

**对 PhotoSync 的意义**：如果目标只是“同步照片”，老 Sony 机身（A7 III/A7R III/A6400）在 Send to Computer 模式下**可以**用标准 PTP/IP 传图。但首次注册 GUID 需要 USB + Sony 软件/私有 USB 命令，第三方 App 无法只靠 Wi-Fi 完成。这是产品化的一大障碍。

#### B. PC Remote：机身配对 + 可选 SSH

- **无 Access Authen（Off）**：明文 PTP/IP 15740；首次连接需要在机身 `Remote Shoot Function → Pairing` 里进入配对画面，主机（Imaging Edge Remote）发起，机身按 OK 确认；配对信息初始化相机时删除。
- **有 Access Authen（On，默认）**：15740 关闭，PTP/IP 走 SSH 隧道。具体见 5.4。
- **没有“配对码”**：Sony 的 PC Remote 配对是机身屏幕确认，不是输入数字码；也没有 TLS/HTTPS。
- **A7R IV / A9 II**：官方帮助页只列 `Pairing`，没有 `Access Authen.` 菜单；推测是明文 PTP/IP。A7S III 的部分帮助页版本已经出现 `Access Authen. Settings`，说明 SSH 是逐代/逐固件引入的。
- **A1** 的 Access Authen 首先出现在有线 LAN/Remote Camera Tool 文档；Wi-Fi Access Point 下仍可用 Pairing。不要把“A1 有线要 SSH”直接等同于“A1 Wi-Fi 也要 SSH”。

#### C. ScalarWebAPI：HTTP，不是 PTP/IP

- A7 III/A6400 等老机身 Wi-Fi Direct 只开 HTTP：`64321` 提供 `dd.xml`/`DmsDesc.xml`，`10000` 提供 JSON-RPC camera service；`15740` 关闭。
- 所以“老 Sony 没有 PTP/IP”只在 Smart Remote/Send to Smartphone 模式下成立；Send to Computer 是另一条 PTP/IP lane。

### 5.4 Sony 新机身的认证/加密壁垒到底是什么

**结论：SSH，不是 TLS/HTTPS，不是加密 PTP/IP，不是配对码，也不是 SDK 独占。**

alpha2go 在 ILCE-6700（fw 2.00）上的实测（`docs/protocol.md` §Access Authentication on）：

- `Access Authen. = On` 时，**TCP 15740 关闭**，只开 **22**；
- SSH banner 是 `SSH-2.0-OpenSSH_7.9`，host key 是 ECDSA；
- 机身 `Access Authen. Info` 显示的指纹格式与 `ssh-keygen -lf` 一致：`SHA256:` + unpadded base64；
- 登录只接受 **keyboard-interactive**，每个 prompt 都填密码；
- 端口转发：`direct-tcpip` 到 `localhost:15740` 可用；`127.0.0.1:15740` 被拒（administratively prohibited）；
- Command 与 Event 各开一个 SSH channel，在同一个 SSH session 里；
- Live View 端口也用同样的 `direct-tcpip`。
  <https://github.com/knallli/alpha2go/blob/main/docs/protocol.md>

Sony 官方帮助文档对 `Access Authen.` 的原文：

- “Encrypts communications between the camera and device during remote shooting or image transfer.”
- `Access Authen.` 可选 On/Off；`User` 最长 16 字符；`Password` 8–16 字符；允许字母数字与 `! % . = _ - + ,` 等符号。
- 关闭时：“communication is performed without SSH connection authentication or encryption”；机身可能因检测到未授权访问而停止接受通信。
  <https://helpguide.sony.net/ilc/2110/v1/en/contents/TP1000954812.html>

Sony Camera Remote SDK 的环境配置页也把 SSH 当成独立的一类连接：

- 需要 SSH 的机型：TCP 22 用于 SSH；HTTP 8080 用于媒体访问；并提醒确认 fingerprint。
- 无线 LAN 下默认启用 SSH 认证；`Wi-Fi Direct` 或使用 SSH 时 `Pairing` 会被禁用。
  <https://amarburg.github.io/sony_remote_camera_sdk/other/environment_setup.html>

**因此，不依赖闭源 SDK 时的可行路径**：

1. **把 `Access Authen.` 设为 Off**，走明文 PTP/IP + 机身 Pairing。FX30-Controller 在 FX30 fw 6.00 上就是这样做的；`Access Authen. = On` 时症状是 `cmd:init-ack-timeout`（TCP 连上了但 PTP/IP Init 没有响应，因为实际要进 SSH）。
   <https://github.com/thiagolegrand/FX30-Controller>
2. **实现 SSH 客户端 + `direct-tcpip` 隧道**，用机身显示的用户名/密码，先校验 host key 指纹，再在隧道里跑 PTP/IP。alpha2go 已证明可行；这不是“破解”，而是使用官方公开的 SSH 服务。
3. **只走 USB**，用现有 PTP + Sony vendor 操作；这是最稳的，但不满足 Wi-Fi 需求。

**哪些 Sony 机身/模式能走公开 PTP/IP**：

- 能：A7R IV、A9 II、A7S III、A1、A7 IV、A7R V、A6700、FX3、FX30、ZV-E1、A7C II/CR、A9 III、A1 II 的 PC Remote（Wi-Fi Direct / Wi-Fi AP；若 `Access Authen. = On` 则需 SSH 隧道）；A7 III/A7R III/A6400 等的 Send to Computer（仅传图）。
- 不能（仅 HTTP/私有）：A7 III/A7R III/A6400 在 Smart Remote/Send to Smartphone 模式；ZV-1 等只支持 ScalarWebAPI 的机型。
- 不确定：A7S III 的 Access Authen 是否所有固件都有；A7R IV/A9 II 是否在后期固件加入 SSH；A1 Wi-Fi 下是否也强制 SSH（官方文档只明确有线 LAN）。

### 5.5 事件与厂商握手（Wi-Fi 下）

**Sony SDIO 握手（不是事件）**：

- USB 上：`0x9201 SDIO_ConnectDevice` 阶段 1/2、`0x9202 SDIO_GetExtDeviceInfo`、`0x9201` 阶段 3。
- Wi-Fi 上 alpha2go 在 α6700 实测的顺序：`0x9201(1)` → `0x9201(2)` → `0x9202(0x12C, 1)` → `0x9201(3)`；`0x9202` 返回扩展的 operation/property/control 列表（a6700：protocol `0x12C`、371 props、57 controls）。
- `0x9202` 的第一个参数是**请求的协议版本**，不是任意“扩展信息参数”：`0xC8` = Sony protocol 2.00，`0x12C` = protocol 3.00（2020 年及以后机型）。libgphoto2 先请求 `0x12C,1`，相机不支持时返回 0，再回退到 2.00（`SONY_PROTOCOL_2_00 0x0c8` / `SONY_PROTOCOL_3_00 0x12c`，`ptp.c:4355-4390`）。
- 现有 `VendorProfile.kt` 写死 `0x9202(0xC8)`，相当于只请求 protocol 2.00；对 α6700 这类 3.00 机身，调用方应按相机返回的版本解析属性/控制表，而不是假设 2.00 的布局。**同一 opcode 的参数随协议版本变化，不能写死。**
- `0x9201/0x9202` 在别的厂商是 Canon `DriveFocusToEdge/DriveFocus`、Nikon `StartLiveView/EndLiveView`，所以必须先用 `vendorExtensionId` 区分厂商。

**Sony 事件**：

- PTP/IP Event 通道上，alpha2go 在 α6700 观察到：`0xC203`（属性变化）、`0xC209`（设置恢复结果）、`0xC214`（LUT 导入结果）、`0xC228`（警告）、`0xC240`（内容变化，删除后出现）、`0xC20F`、`0xC221`（每次连接都出现）、`0xC234`。
- `0xC240` 对“卡上新文件”可能有用，但它是在删除操作后观察到的；机身快门拍照是否发 `0xC240` 未验证。
- Sony 不广告标准 `0x4002`；抓拍走 `0xD215 ObjectInMemory`（bit 15 = ready），固定句柄 `0xFFFFC001`。
- 现有仓库的 Sony 实现没有 Event 通道，靠轮询 `0xD215`；在 Wi-Fi 下 alpha2go 也指出“No event announces it”，说明 `0xD215` 轮询仍是抓拍图的主要信号。
- 对“同步卡上已有照片”，Sony 的可靠信号仍是 `GetObjectHandles` 轮询或 `0x923B–0x923E` 内容列表；`0xC240` 只能作为提示。

**置信度**：SSH 细节 高【设备实测+官方】；SDIO 参数随固件变化 高【设备实测】；Sony 事件表 中高【单台 α6700 实测】；A7R IV/A9 II 明文 PTP/IP 中【未实测】。

### 5.6 Sony 的未验证项

- A7R IV / A9 II 的 PC Remote PTP/IP 是否真的是明文、是否需要机身 Pairing、是否有隐藏的 host key/证书。
- A7S III 的 Access Authen 从哪个固件开始、是否所有 SKU 都有。
- A1 / A9 III 在 Wi-Fi（非有线）下是否也强制 SSH。
- A7 III/A6400 的 Send to Computer 具体操作集（是否支持 `GetObjectHandles`/`GetObject`/缩略图），以及是否能在 Android 上完成 USB GUID 注册。
- Sony `_ptp._tcp` 是否存在；目前只看到 SSDP + `dd.xml`/DID。
- `0xC240` 是否覆盖机身快门新文件。

---

## 6. 横评

| 维度 | Canon EOS | Nikon | Sony |
|---|---|---|---|
| 触发 PTP/IP 的菜单 | `Remote control (EOS Utility)` / `Connect to EOS Utility` | `Connect to computer`（WTU）或 `Send to smart device`（PTP/IP 传图） | `PC Remote Function` / `Remote Shoot Function`；老机 `Send to Computer` |
| 发现 | SSDP `ICPO-WFTEOSSystemService:1` / `ICPO-SmartPhoneEOSSystemService:1` + mDNS（EOS Utility） | mDNS `_ptp._tcp` + UDP 5353；WTU 列表 | SSDP `ScalarWebAPI:1` / `DigitalImaging:1` + `dd.xml`/DID |
| 相机热点默认 IP | 常见 `192.168.1.2`（也见 `192.168.1.10`、`192.168.1.1` 的个例） | 官方固定 `192.168.1.1` | `192.168.122.1`（部分老机 `192.168.0.1`） |
| 配对主键 | GUID（16B）；FriendlyName 仅显示 | GUID（16B）；FriendlyName 可换 | Send to Computer：USB 预注册 GUID；PC Remote：机身 Pairing + 可选 SSH |
| 首次机身确认 | 是（相机设备列表/OK） | 是（WTU 认证码/PIN + 机身 OK） | 是（Pairing 画面 OK；SSH 则输用户名/密码+指纹） |
| 重复连接 | 同 GUID 自动重连；最多 3 个连接设置（6D） | 同 GUID；一个 profile 一个主机；第二台需新 profile | Pairing 记录；初始化相机删除；SSH 凭据可保存 |
| 拒绝码 | 未配对 GUID → reason 1（80D 实测） | 其他 GUID → reason 1（ZR 实测） | Send to Computer 未注册 GUID → Init_Fail（gphoto2 `bad type 5`）；PC Remote 在 Access Authen On 时 15740 关闭/SSH 失败 |
| 传输加密 | 无（明文 PTP/IP） | 无（明文 PTP/IP；认证码只用于配对绑定，不是传输加密） | 可选 SSH 隧道（Access Authen On）；无 TLS PTP/IP |
| 事件 | 命令通道轮询 `0x9116`；Event socket 建立但基本不用 | `0x90C7`/`0x941C` + Event 通道（`0x4008` 等）；老机可能关 Event | Event 通道 `0xC2xx`；抓拍看 `0xD215`；无 `0x4002` |
| 标准 `0x4002` | 部分广告但不投递 | 广告并使用（USB 转储） | 不广告 |
| DeviceInfo 可靠性 | 较好（VendorExt 0x0B，Canon.Inc） | 新机受限（0xFFFFFFFF，9 ops） | 较好（VendorExt 0x11，Sony Corporation） |

**负例清单（对“第三方标准 PTP/IP 客户端”而言）**：

| 品牌 | 不暴露标准 PTP/IP 的机型/模式 | 它们实际提供什么 |
|---|---|---|
| Canon | 无 Wi-Fi 且无 WFT 的老 DSLR（5D Mark II、1D Mark IV 等） | 只有 USB PTP |
| Canon | 没有 EOS Utility 模式的 Wi-Fi 机型（PowerShot G5 X II / G7 X III / SX70 HS / V10 / ZOOM 等） | Camera Connect 的 Canon 私有服务（底层可能仍是 PTP/IP，但不是 EOS Utility lane）；CCAPI HTTP（8080） |
| Nikon | 无 Wi-Fi 的入门机（如 D3500，只有 Bluetooth）；部分 Coolpix/KeyMission | USB PTP / SnapBridge 私有协议 |
| Nikon | D850/D750/D500/D7200 的内置 Wi-Fi | 只能走手机/ SnapBridge 的 PTP/IP lane（操作集与 PC 控制不同）；PC 控制要 WT-7 |
| Sony | A7 III/A7R III/A6400 在 Smart Remote Control / Send to Smartphone 模式 | ScalarWebAPI HTTP（64321/10000）；15740 关闭 |
| Sony | ZV-1 等只支持 ScalarWebAPI 的机型 | HTTP/JSON，不是 PTP/IP |
| Sony | A7 III/A7R III/A6400 的 PC Remote | 只有 USB；Wi-Fi 下没有 PC Remote lane |

> 注意：Sony 老机身的 `Send to Computer` 仍然是 PTP/IP（仅传图），所以“没有 PC Remote over Wi-Fi”不等于“完全没有 PTP/IP”。Nikon D750/D850 同理：内置 Wi-Fi 的 PTP/IP 存在，但用途/操作集不是 PC 控制。

---

## 7. 没有 USB `vendorId` 时如何可靠识别 `VendorProfile`

### 7.1 现有代码的约束

本仓库目前按 USB `vendorId` 选 profile：

- `CameraDetector.kt:31-41` 定义 `0x04a9` Canon、`0x04b0` Nikon、`0x054c` Sony；
- `PtpCamera.kt:463-468` 的 `profileFor(vendorId)` 直接 `when` 到 `CanonEosProfile/NikonProfile/SonyProfile`；
- `PtpCamera.connectWithTransport(usbDevice: UsbDevice?, transport, profile)` 已经允许 `usbDevice = null` 并传入自定义 profile（`PtpCamera.kt:441-461`）。

也就是说：**传输层可以换，profile 选择逻辑必须换；`PtpCamera` 本身已经留了口子。**

### 7.2 可用的识别信号

`DeviceInfo`（PIMA 15740 §5.1.1）由 `PtpDeviceInfo.kt` 解析，已有字段：

| 字段 | 用途 | 三家取值（转储实测） |
|---|---|---|
| `vendorExtensionId` | 最强信号 | Nikon `0x0000000A`、Canon `0x0000000B`、Sony `0x00000011` |
| `manufacturer` | 交叉验证/兜底 | Canon `Canon.Inc`；Nikon `Nikon Corporation`；Sony `Sony Corporation` |
| `model` | 机型特判 | `Canon EOS R6`、`Z 6`、`ILCE-1`、`ZR` |
| `operationsSupported` | 能力确认 | Canon 有 `0x9114/0x9115/0x9116`；Nikon 有 `0x90C7/0x941C`；Sony 有 `0x9201/0x9202` |
| `eventsSupported` | 辅助 | Nikon 有 `0x4002`；Sony 无；Canon 部分有 |

来源：libgphoto2 `ptp.h:199-209`（vendor ID 常量）；`cameras/canon-eos-r6.txt`、`cameras/nikon-z6.txt`、`cameras/sony-ilce1.txt` 的 `Manufacturer`/`Vendor Extension ID` 行；gphoto2 issue #356 的 EOS R PTP/IP `--summary`（`Vendor Extension ID: 0xb`）。

### 7.3 建议的解析顺序

```text
resolveProfile(deviceInfo, transportHint):
  1. 若 vendorExtensionId == 0x0B 且 operations 含 0x9114 或 0x9116
       -> CanonEosProfile
  2. 若 vendorExtensionId == 0x0A 且 operations 含 0x90C7 或 0x941C
       -> NikonProfile
  3. 若 vendorExtensionId == 0x11 且 operations 含 0x9201 或 0x9202
       -> SonyProfile
  4. 若 manufacturer 归一化后以 "canon" 开头且 operations 含 0x9116
       -> CanonEosProfile
  5. 若 manufacturer 含 "nikon" 且 (model 以 "Z" 开头或 operations 含 0x90C7)
       -> NikonProfile
  6. 若 manufacturer 含 "sony" 且 operations 含 0x9201/0x9202
       -> SonyProfile
  7. 若 transportHint 来自 mDNS `_ptp._tcp` 的 TXT `vid=04b0` / `pid=...`
       -> NikonProfile
  8. 否则 -> GenericProfile
```

要点：

- **`vendorExtensionId` 优先于 manufacturer**。同一厂商的 OEM/贴牌机会改 manufacturer 字符串，但 vendor extension ID 通常保留。
- **不要只看 `operationsSupported`**。`0x9201/0x9202` 在 Canon/Nikon/Sony 三家都出现（不同语义），必须与 vendor extension ID 联合判断。
- **Nikon 新机是例外**：ZR 的 DeviceInfo 返回 `vendorExtensionId = 0xFFFFFFFF`、只有 9 个操作、`VendorExtensionDesc` 是 `Microsoft.com/DeviceServices: 1.0`；Z50 在 Wi-Fi 下的 `--summary` 也显示 `0xFFFFFFFF` 与受限能力。这时只能靠 `manufacturer` + `model`（`ZR`/`Z 8`/`Z 50`）+ 发现层 TXT（`vid=04b0`/`pid=458`）来判断。**不能因为 operations 里没有 `0x90C7` 就判为 Generic。**
- **Canon 的 `VendorExtensionID` 在 Wi-Fi 下仍是 `0x0B`**（EOS R 的 PTP/IP summary 已验证）；Sony 的 `0x11` 在 USB 转储里已验证，Wi-Fi 下大概率一致（SSH 隧道不影响 PTP 层）。
- **`vendorExtensionDescription` 目前被解析后丢弃**（`PtpDeviceInfo.kt:32`）。它包含 `Canon EOS`、`Microsoft.com/DeviceServices: 1.0` 等字符串，对诊断/兜底有用；建议未来保留。
- **保留发现层元数据**：SSDP `dd.xml` 的 `manufacturer`/`modelName`、Nikon mDNS TXT 的 `vid`/`pid`、Canon `LOCATION` 的 `Server` 字段，都可以在 PTP 连接前给出厂商提示，避免“先连上再猜”。

### 7.4 与现有 `VendorProfile` 的对应

| Profile | 触发操作 | Wi-Fi 下是否可复用 | 备注 |
|---|---|---|---|
| `CanonEosProfile` | `0x9114/0x9115/0x9116` | 可以 | 事件仍是命令通道轮询；`0x9114` 可能被拒，按 best effort |
| `NikonProfile` | `0x90C7` | 可以（若 DeviceInfo 广告） | 新机 DeviceInfo 可能不广告；ZR 需要 `0x952B/0x935A` 配对，现有 profile 没有 |
| `SonyProfile` | `0x9201/0x9202` | 可以，但参数要版本化 | 现有 `0xC8` 只请求 protocol 2.00；α6700 实测 `0x12C`（protocol 3.00）；SSH 隧道在传输层之下 |
| `GenericProfile` | 无 | 可以 | 任何识别失败都落这里，保证能读列表/传图 |

---

## 8. 对 PhotoSync 的含义（只列事实与约束）

### 8.1 可行性排序

1. **Canon EOS（EOS Utility 模式）**：协议最接近现有 USB 实现。明文 PTP/IP，`0x9114/0x9115/0x9116` 与 USB 相同；主要新增工作是 PTP/IP 传输层 + 首次配对（机身确认 + 稳定 GUID + SSDP 响应）。
2. **Nikon Z（Connect to computer）**：明文 PTP/IP，`0x90C7` 与 USB 相同；主要新增工作是 WTU/PIN 配对（`0x952B/0x935A`）和 mDNS 发现。新机 DeviceInfo 受限，不能按能力表判功能。
3. **Sony PC Remote（A7R IV 及之后）**：如果 `Access Authen. = Off`，明文 PTP/IP + Pairing，可复用 `SonyProfile`（参数需版本化）；如果 `On`，必须先实现 SSH 客户端 + 指纹校验 + `direct-tcpip`，工作量最大。
4. **Sony Send to Computer（老机）**：协议是明文 PTP/IP，但首次 GUID 注册必须 USB + Sony 私有流程；只传图，不控制。适合“只同步照片”的产品定位，但注册步骤是产品化障碍。
5. **Canon CCAPI / Sony ScalarWebAPI**：HTTP lane，不是 PTP/IP；如果只想传图，CCAPI 可能比 PTP/IP 更容易（但需要激活/端口/认证），与本工单的 PTP/IP 目标不同。

### 8.2 传输层要补什么

现有 `PtpTransport`（`ptp/transport/PtpTransport.kt`）的契约是 USB 语义：

- `writeContainer` 负责 ZLP（`bytes.size % outPacketSize == 0` 时补零包）；
- `readHeader/readBody/openBody` 直接读 PTP 容器；
- `resetDevice()` 发 USB class-specific `0x66`；
- 没有 Event 通道概念。

PTP/IP 传输需要：

- 独立的 Command/Data socket 与 Event socket；
- PTP/IP 帧层（Length/Type/Payload），把 Operation Request/Response 映射成 PTP 容器；
- Data 阶段按 Start/Data/End 包重组，包内 4 字节 TransactionID 要剥掉；
- 处理 Ping/Pong（至少回 Pong，避免相机判死）；
- `resetDevice()` 改为 no-op 或“重连 + 重新 Init”；
- 超时/取消/背压：TCP 读可能永久阻塞，需要 socket timeout 与协程取消；
- Event 通道的独立读循环（或按厂商决定不读）。

### 8.3 事件策略

- **Canon**：Event socket 只完成握手，不消费；继续用 `0x9116` 轮询。现有 `CanonEosEventChannel` 可直接复用，只是底层 transport 换成 PTP/IP。
- **Nikon**：优先 `0x90C7`/`0x941C`；Event 通道可用于配对事件 `0x4008` 与 `UploadAdded` 等。老机可能关 Event，轮询 `GetObjectHandles` 兜底。
- **Sony**：Event 通道可收 `0xC2xx`，但“卡上新照片”没有可靠事件；继续轮询 `GetObjectHandles`/`0xD215`。`0xC240` 可作提示，不作承诺。
- 三家都必须保留“事件超时 → 降级轮询”的默认路径；这与既有 `docs/research/2026-11-16-vendor-event-channels.md` 的结论一致。

### 8.4 配对/凭据的产品约束

- **Canon**：必须能持久化 16 字节 GUID 和 FriendlyName；首次配对要让用户在相机上按 OK；如果相机要求主机 SSDP 响应，App 还要在 Android 上实现一个轻量 SSDP responder（UDP 1900 组播 + HTTP 描述 XML），或者引导用户先用 EOS Utility 配一次。
- **Nikon**：必须能显示/输入相机屏幕上的 PIN（4 位或更长），并把 GUID 持久化；一个相机 profile 只允许一个主机，换机要新建 profile。
- **Sony**：`Access Authen. = Off` 时只需 Pairing；`On` 时需要安全地存 SSH 用户名/密码，并在首次连接时让用户核对 `SHA256:` 指纹。**绝不能把密码/指纹写日志**；Android 上应使用 Keystore/EncryptedSharedPreferences。
- **GUID 生成**：Canon/Nikon 用随机 16 字节并持久化；Sony Send to Computer 用 `00*8 + FF FF + MAC`（且必须与 USB 注册值一致）。不要三家共用同一个 GUID 生成策略。

### 8.5 建议的最小验证矩阵

| 品牌 | 机型 | 模式 | 验证点 |
|---|---|---|---|
| Canon | EOS 80D 或 R6 | EOS Utility Wi-Fi | Init/配对/`0x9116`/GetObjectHandles/GetObject |
| Canon | EOS R8 或 R100 | Connect to EOS Utility | 新菜单命名、配对、AP IP |
| Nikon | Z6II 或 Z50 | Connect to computer（WTU PIN） | `_ptp._tcp`、PIN、`0x90C7`、属性限制 |
| Nikon | Z8 或 ZR | Connect to computer | 受限 DeviceInfo、`0x952B/0x935A`、Event `0x4008` |
| Sony | A7 IV 或 A7R V | PC Remote Wi-Fi，Access Authen On/Off | SSH 隧道 vs 明文、Pairing |
| Sony | A6700 | PC Remote Wi-Fi，Access Authen On | SSH 指纹、`0x9202(0x12C,1)`、`0xC2xx` |
| Sony | A7 III 或 A6400 | Send to Computer | USB GUID 注册、15740、只传图操作集 |

---

## 9. 参考清单

### 9.1 规范与厂商一手文档

1. CIPA DC-X005-2005，《PTP-IP (tentative name)》，2005-07-28。
   §2.3.1–§2.3.14（包格式）、§2.3.5（Init_Fail reason）、§4（15740）、§5.2（发现）。
   <https://www.cipa.jp/std/documents/e/DC-X005.pdf>
2. PIMA 15740:2000（PTP 1.0），§5.1.1 DeviceInfo、§12 事件。
   <https://people.ece.cornell.edu/land/courses/ece4760/FinalProjects/f2012/jmv87/site/files/pima15740-2000.pdf>
3. Canon《EOS 6D Wi-Fi Function Instruction Manual》（EOS Utility 模式、最多 3 个连接设置）。
   <https://gdlp01.c-wss.com/gds/8/0300009658/04/EOS_6D_Wi-Fi_Instruction_Manual_EN.pdf>
4. Canon《EOS 5D Mark IV Wi-Fi Function Instruction Manual》（EOS Utility 模式）。
   <https://gdlp01.c-wss.com/gds/1/0300025041/01/EOS_5D_Mark_IV_Wi-Fi_Instruction_Manual_EN.pdf>
5. Canon 支持页《Using EOS Utility 3.x ... (EOS 80D)》。
   <https://support.usa.canon.com/kb/s/article/ART167930>
6. Canon 产品手册：EOS R5《Wi-Fi/Bluetooth Connection》、EOS R6《Connecting to a Computer via Wi-Fi》、EOS R8《Connecting to EOS Utility》、EOS R50《Connecting to EOS Utility》、EOS R100《Connecting to a Computer via Wi-Fi》。
   <https://cam.start.canon/en/C003/manual/html/UG-06_Network_0030.html>
   <https://cam.start.canon/en/C004/manual/html/UG-06_Network_0050.html>
   <https://cam.start.canon/en/C013/manual/html/UG-07_Network_0050.html>
   <https://cam.start.canon/en/C011/manual/html/UG-08_Network_0050.html>
   <https://cam.start.canon/en/C015/manual/html/UG-08_Wi-Fi_0050.html>
7. Canon《Camera Control API Operation Guide》（CCAPI 激活、8080 默认端口、Wi-Fi 连接）。
   <https://downloads.canon.com/sdk/CameraControlAPI_OperationGuide_EN.pdf>
8. Canon（日本）《SDK Camera API Package》CCAPI 激活对象/非对象机型列表。
   <https://personal.canon.jp/product/camera/software/api-package>
9. Canon《W-E1 Wi-Fi Adapter》手册（7D Mark II / 5DS / 5DS R）。
   <https://www.bhphotovideo.com/lit_files/395158.pdf>
10. Nikon《Wireless Transmitter Utility Help》“Cameras with Built-in Wireless LAN”（内置 Wi-Fi 机型、D850/D750/D500/D7200 限制、192.168.1.1）。
    <https://www.nikonimglib.com/wt4su/onlinehelp/en/02_pairing_01.html>
11. Nikon WTU 下载页（WT-7/WT-6/WT-5/WT-4/UT-1 兼容机型）。
    <https://downloadcenter.nikonimglib.com/en/download/sw/277.html>
12. Nikon Z6III 手册《Computers: Connecting via Wireless LAN》（15740 + 5353、WTU、认证码）。
    <https://onlinemanual.nikonimglib.com/z6III/en/computers_connecting_via_wireless_lan_93.html>
13. Nikon WT-5 手册（mDNS/UDP 5353、TCP 15740、PTP-IP）。
    <https://cdn-10.nikon-cdn.com/pdf/manuals/wireless/WT-5_EN.pdf>
14. Sony《Camera Remote API beta Development Guide v1.20》（SSDP `ScalarWebAPI:1`、192.168.122.1、`dd.xml`）。
    <https://be-bright.github.io/assets/documents/Sony_CameraRemoteAPIbeta_DevelopmentGuide_v1.20.pdf>
15. Sony 帮助指南：A7 IV《Remote Shoot Function》《Access Authen. Settings》；A7R V《Remote Shoot Function》；A7S III《PC Remote Function》；A7R IV《PC Remote Function》；A9 II《PC Remote Function》；A1《PC Remote Function》；A6700《PC Remote Function》；A7 III《USB Connection》。
    <https://helpguide.sony.net/ilc/2110/v1/en/contents/TP1000656591.html>
    <https://helpguide.sony.net/ilc/2110/v1/en/contents/TP1000954812.html>
    <https://helpguide.sony.net/ilc/2230/v1/en/contents/TP0002927440.html>
    <https://helpguide.sony.net/ilc/2010/v1/en/contents/TP0003228392.html>
    <https://helpguide.sony.net/ilc/1930/v1/en/contents/TP0002728092.html>
    <https://helpguide.sony.net/ilc/1960/v1/en/contents/TP0002798724.html>
    <https://helpguide.sony.net/ilc/2040/v1/en/contents/TP1000425456.html>
    <https://helpguide.sony.net/ilc/2320/v1/en/contents/0903_pc_remote_function.html>
    <https://helpguide.sony.net/ilc/1720/v1/en/contents/TP0001629775.html>
16. Sony《Remote Camera Tool》连接说明（Access Authentication / SSH、Pairing、ILCE-1M2/1/9M3）。
    <https://www.sony.com/electronics/support/articles/DIRCT06012>
17. Sony Camera Remote SDK 支持机型/接口。
    <https://support.d-imaging.sony.co.jp/app/sdk/en/>
18. Sony Camera Remote Command 支持机型/接口、2024.1.0 增加 PTP-IP。
    <https://support.d-imaging.sony.co.jp/app/cameraremotecommand/en/index.html>
19. Sony Camera Remote SDK API Reference《Environment Setup》（SSH 端口 22、8080、15740、指纹）。第三方镜像，正文为 Sony SDK 文档副本。
    <https://amarburg.github.io/sony_remote_camera_sdk/other/environment_setup.html>

### 9.2 参考实现与设备实测

20. libgphoto2，commit `cd243696e5c7bb6fa28488268bcf0dcc0b6f67bc`（2026-11-27）。
    permalink 前缀：`https://github.com/gphoto/libgphoto2/blob/cd243696e5c7bb6fa28488268bcf0dcc0b6f67bc/`
    - `camlibs/ptp2/ptpip.c:432-466` Init Command Request 布局；`:504-505` Init_Fail → AccessDenied；`:664-709` Nikon GUID 持久化；`:739` 默认 15740；`:29` WU-1 GUID 注释。
    - `camlibs/ptp2/ptp.c:3611-3636` Nikon `0x941C/0x90C7` 优先、EOS 无标准事件。
    - `camlibs/ptp2/ptp.h:199-209` vendor ID；`:424-428` Canon `0x9114/0x9115/0x9116`；`:588/637` Nikon `0x90C7/0x941C`；`:702-706` Sony `0x9201/0x9202`。
    - `camlibs/ptp2/cameras/canon-eos-r6.txt`、`nikon-z6.txt`、`sony-ilce1.txt`：Manufacturer / Vendor Extension ID。
    <https://github.com/gphoto/libgphoto2>
21. libgphoto2 issue #1314《Nikon Z WiFi (PTP/IP) PIN pairing handshake》（ZR fw 1.11，mDNS `_ptp._tcp`、`apps=PAIR/$DSC`、`0x952B/0x935A`、reason 1）。
    <https://github.com/gphoto/libgphoto2/issues/1314>
22. libgphoto2 issue #976（Nikon Z6II 内置 Wi-Fi `GetObjectInfo` AccessDenied / `0x9010`）。
    <https://github.com/gphoto/libgphoto2/issues/976>
23. libgphoto2 issue #1135（Nikon Z8 PTP/IP STA 模式属性 `0x2005`、AP 模式正常）。
    <https://github.com/gphoto/libgphoto2/issues/1135>
24. gphoto2 issue #356（Canon EOS R PTP/IP `Vendor Extension ID 0xb`、`0x9116`）。
    <https://github.com/gphoto/gphoto2/issues/356>
25. gphoto-devel 2019-10-27《EOS 80D via WLAN》（EOS 80D Init_Fail reason 1、mDNS GUID `tid.canon.com`）。
    <https://www.mail-archive.com/gphoto-devel@lists.sourceforge.net/msg00512.html>
26. gphoto-devel 2019-01《PTP/IP RAW download stalling gphoto2》（D850/D750/Z6 通过 Wi-Fi PTP/IP）。
    <https://sourceforge.net/p/gphoto/mailman/message/36510376/>
27. alpha2go（Go，α6700 fw 2.00 实测）：`docs/protocol.md` §Access Authentication、§Connection、§Events；`discovery/discovery.go`。
    <https://github.com/knallli/alpha2go/blob/main/docs/protocol.md>
    <https://github.com/knallli/alpha2go/blob/main/discovery/discovery.go>
28. FX30-Controller（ESP32，FX30 fw 6.00 实测）：`Access Authen. = Off` 才可明文 PTP/IP；On 时 `cmd:init-ack-timeout`。
    <https://github.com/thiagolegrand/FX30-Controller>
29. doby/nikon-transfer-wifi-dseries（Nikon D5300 PTP/IP 实测：192.168.1.1、15740、Event 连接关闭、GUID 每次新）。
    <https://github.com/doby/nikon-transfer-wifi-dseries>
30. ZV-E10 creators app patcher 逆向文档（Sony `dd.xml` + `DigitalImagingDesc.xml` + PTP over TCP）。
    <https://github.com/peiyuanix/zv-e10-creators-app-patcher/blob/master/docs/en/01-how-it-works.md>
31. reyalpchdk/ptpip-canon-helpers（Canon UPnP 反向发现、稳定 UUID、描述 XML）。
    <https://github.com/reyalpchdk/ptpip-canon-helpers>
32. Airnef 开发者笔记（Canon ad-hoc `192.168.1.2`、Sony Send to Computer GUID = 8×00+FF FF+MAC）。
    <https://horshack-dpreview.github.io/airnef/developer/>
33. falk0069/sony-pm-alt（Sony Send to Computer 的 SSDP + 15740 PTP/IP）。
    <https://github.com/falk0069/sony-pm-alt>
34. Julian Schroden《Pairing and Initializing a PTP/IP Connection with a Canon EOS Camera》（EOS 70D 抓包、Canon 轮询事件）。
    <https://julianschroden.com/post/2023-05-10-pairing-and-initializing-a-ptp-ip-connection-with-a-canon-eos-camera/>
35. ERNW《Paparazzi over IP》（2013，Canon mDNS `tid.canon.com` 混淆 GUID、单连接/RST 抢占）。二手逆向演讲，仅旁证。
    <https://archive.conference.hitb.org/hitbsecconf2013ams/materials/D1T2%20-%20Daniel%20Mende%20-%20Paparazzi%20Over%20IP.pdf>
36. Cascable《WiFi Connection Troubleshooting》（Canon EOS Utility 需 UDP 5353，Sony 需 UDP 1900）。
    <https://cascable.app/help/troubleshooting/>
37. Kuuvik Capture 技术规格（Canon 内置 Wi-Fi / WFT 兼容表）。
    <https://www.direstudio.com/kuuvik-capture/tech-specs/>
38. Middle Things Canon 文档（CCAPI 机型、激活、Basic/Digest、端口 8080）。二手但具体。
    <https://www.middlethings.co/support/docs/camera-control/canon-cameras/>
39. gphoto2 issue #300（Sony RX-100 II Send to Computer：`ptpip.c:497 bad type returned 5`，即 Init_Fail）。
    <https://github.com/gphoto/gphoto2/issues/300>
40. libgphoto2 issue #1091（Sony A7 III Send to Computer：`bad type returned 5`，手机热点/访问点场景）。
    <https://github.com/gphoto/libgphoto2/issues/1091>

### 9.3 本仓库内被引用的事实

| 位置 | 内容 |
|---|---|
| `app/src/main/java/cn/devcxl/photosync/ptp/detect/CameraDetector.kt:31-41` | USB vendorId：Canon `0x04a9`、Nikon `0x04b0`、Sony `0x054c` |
| `app/src/main/java/cn/devcxl/photosync/ptp/camera/PtpCamera.kt:463-468` | `profileFor(vendorId)` 按 USB vendorId 选 profile |
| `app/src/main/java/cn/devcxl/photosync/ptp/camera/PtpCamera.kt:441-461` | `connectWithTransport(usbDevice: UsbDevice?, ...)` 已允许无 USB 设备 + 自定义 profile |
| `app/src/main/java/cn/devcxl/photosync/ptp/protocol/PtpDeviceInfo.kt:13-47` | 已解析 `vendorExtensionId/manufacturer/model/operationsSupported` |
| `app/src/main/java/cn/devcxl/photosync/ptp/transport/PtpTransport.kt:11-47` | USB 语义的传输契约（ZLP、`resetDevice`） |
| `app/src/main/java/cn/devcxl/photosync/ptp/camera/vendor/VendorProfile.kt:66-180` | Canon/Nikon/Sony 的现有 profile 与 opcode |
| `docs/research/2026-11-16-vendor-event-channels.md` | 三家 USB 事件通道的既有结论（本文在 Wi-Fi 下沿用其厂商事件语义） |
| `docs/research/2026-11-16-generic-ptp-event-channel.md` | 标准 PTP 事件/中断端点的通用结论（Wi-Fi 下 Event 连接仍按 PTP/IP 规范） |

---

## 10. 未决问题与建议的下一步实验

1. **Canon 新机（R50/R100/R5 II/R6 III）首次配对**：是否仍要求主机 SSDP 响应？是否只认 GUID？相机热点 IP 是否固定？
2. **Canon Wi-Fi 下 `0x911D`**：是否仍需 keepalive、周期是否仍约 10 s。
3. **Nikon Z8/Z9**：Wi-Fi 下 `0x90C7`/`0x941C` 是否可用、Event 通道是否推 `0x4002`；`0x952B/0x935A` 是否所有 Z 机型都有。
4. **Nikon D750/D850**：SnapBridge 模式下的 PTP/IP 操作集（只读？能否 `GetObject`？是否要 SnapBridge 证书）。
5. **Sony A7R IV/A9 II**：PC Remote Wi-Fi 是否明文 PTP/IP、Pairing 的 GUID 行为；后期固件是否加入 SSH。
6. **Sony A1/A9 III**：Wi-Fi（非有线）下 Access Authen 是否强制；`0x9202` 参数版本。
7. **Sony A7 III/A6400 Send to Computer**：在 Android 上能否完成 USB GUID 注册；PTP 操作集是否足够同步照片。
8. **DeviceInfo 采集**：每台目标机在 Wi-Fi 下抓一份 `GetDeviceInfo`，核对 `vendorExtensionId/manufacturer/operations`，尤其是 Nikon 新机的 `0xFFFFFFFF` 受限列表。

**建议的判定实验**（每台 15 分钟）：

1. 记录 Wi-Fi 模式菜单、相机热点 IP、SSDP/mDNS 公告；
2. 抓 `Init_Command_Request/Ack` 与 `Init_Fail`（若有）；
3. 配对前/后各抓一次 `GetDeviceInfo`；
4. 调 `0x9114/0x9115/0x9116`（Canon）或 `0x90C7`（Nikon）或 `0x9201/0x9202`（Sony），记录响应；
5. 机身按快门 3 次，记录 Event 通道与 `GetObjectHandles` 增量；
6. 断开重连，确认 GUID/配对是否复用。

只有完成这 6 步，才能把本文的“中/低置信度”项升级为可落地的机型矩阵。
