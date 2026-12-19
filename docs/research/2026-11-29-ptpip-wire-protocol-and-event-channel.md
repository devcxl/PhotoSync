# 标准 PTP/IP（CIPA DC-005-2005）双通道线协议与异步事件机制

**日期**: 2026-11-29
**状态**: 调研（Wayfinder Research 工单；只回答事实与约束，不改代码、不设计功能）
**范围**: 标准 PTP/IP 1.0 的握手、14 种包的二进制布局、事务/取消/事件语义，以及它与本仓库
USB PTP 栈（`ptp/transport/`、`ptp/protocol/`、`ptp/camera/`）的差异和对抽象重构的硬约束。

> **方法与来源分级**
>
> - 「规范」= CIPA / PIMA / ISO / USB-IF / IANA 的正式出版物，引用给条款号与印刷页码。
> - 「实现」= 公开源码，只用于交叉验证生态中的实际字节行为；引用处标注许可证。
> - 「二手」= 逆向文档、博客、论坛，仅作旁证，不承载结论。
> - 仓库代码引用格式 `path:line`。
> - 本文不抄录任何 GPL/LGPL 代码；所有二进制表由规范图表重排，字节偏移另行逐项核算。
> - 规范里 `0x0000NNNN*` 这种写法是原文的「hidden value」标记，不是真实取值，见 §2.4。

---

## 1. 结论摘要

1. **规范谱系要先纠正**：PTP/IP **不是 ISO 15740 的 Annex**。ISO 15740 定义 PTP 的抽象模型与
   *传输要求*（Clause 7），PTP/IP 是 CIPA 单独发布的传输规范 **CIPA DC-005-2005**
   （2005-11-08 发布，2019-06 确认）。公开可下载的 `DC-X005-2005` 是 2005-07-28 的**征求意见草案**，
   其包类型与 DataPhaseInfo 数值全部被替换成 `0x0000NNNN*`，**不能据此实现**。
   置信度：高（两份 PDF 逐页核对）。
2. **连接模型**：发起方（Initiator）作为 TCP 客户端，先连命令/数据连接，再连事件连接，
   两者都指向响应方（Responder）的 **TCP 15740**。两条连接都承载 Cancel；事件只走第二条。
   置信度：高（DC-005 §2.2、§4）。
3. **握手 7 步**：TCP 命令连接 → `Init_Command_Request` → `Init_Command_Ack`（或 `Init_Fail`）
   → TCP 事件连接 → `Init_Event_Request`（回送 Connection Number）→ `Init_Event_Ack`
   → PTP/IP 连接建立完成；建议 30 s 总预算。事件连接失败时**必须关闭命令连接**。
   置信度：高（DC-005 §2.2.3.1，p.7–8）。
4. **包类型是 14 种 `0x0001`–`0x000E`**，不是工单里写的 `0x0001..0x000D`。最容易踩的编号坑：
   **`0x000B` = Cancel，`0x000C` = End Data**——而规范正文的章节顺序恰好是
   §2.3.11 End Data、§2.3.12 Cancel，与数值顺序相反。两份独立客户端实现（libgphoto2、ptp-ip）
   都与最终标准一致。置信度：高（DC-005 §2.3 表，p.8–9；两实现常量表）。
5. **帧头是 8 字节** `Length(u32) + PacketType(u32)`，长度含头；**不是** USB 的 12 字节
   `Length + Type(u16) + Code(u16) + TransactionID`。所有多字节值小端。由此产生的偏移错位：
   Operation Request 的参数从 **18** 开始，Operation Response / Event 的参数从 **14** 开始，
   都不是 4 字节对齐。置信度：高（DC-005 图 6/12/13/14；两实现偏移常量）。
6. **DataPhaseInfo 是发起方的「声明」而不是观测结果**：`1` = No Data or Data In
   （发起方不发送数据，但**不保证**响应方会发数据），`2` = Data Out（发起方要发数据），
   `0` = Unknown（标准操作禁用）。因此 `GetObject` 也填 `1`，响应方可以回数据，也可以直接回错误
   Response。置信度：高（DC-005 §2.3.6，p.12–13）。
7. **数据阶段**：Data-In = `Start_Data`（`TotalDataLength` 为 **u64**，`0xFFFFFFFFFFFFFFFF` 表示未知）
   + 0..n 个 `Data` + 恰好一个 `End_Data`（可携带尾字节）+ `Operation_Response`。
   Data-Out 由发起方自己发 Start/Data/End。零长度 Data-Out 有两种合法写法（§5.3）。
   置信度：高（DC-005 §2.3.9–2.3.11，p.15–16）。
8. **没有 ZLP、没有 `ResetDevice`、没有 `ClearHalt`、没有 `Get_Device_Status`**：TCP 是字节流，
   包边界只由 `Length` 定义；错误恢复退化为「Cancel 包（两条连接都发）+ 关闭两条连接 + 重新握手」。
   PTP/IP 的 Cancel 是**包**（0x000B），不是 USB 的类请求 0x64。置信度：高（DC-005 §2.7、§5.6；
   USB SIC §5.2.1/§5.2.3）。
9. **事件是带外推送**：`Event`（0x0008）在事件连接上异步到达，不由主机轮询、也没有 ACK；
   `ObjectAdded`（0x4002）参数 1 = ObjectHandle，一个对象一个事件，与具体事务无关时
   TransactionID = `0xFFFFFFFF`。`Probe_Request/Response`（0x000D/0x000E）也在**事件连接**上，
   只有 8 字节，只在长事务或「已有会话时又来新会话」时触发，响应预算 10 s，**不是周期性心跳**。
   置信度：高（DC-005 §2.3.8/§2.3.13/§2.3.14；PIMA 15740 §12.5.2）。
10. **对本仓库的硬约束**（详见 §7）：`PtpContainerHeader`/`PtpResponsePacket` 的 12 字节假设不可复用；
    `PtpSession` 必须显式携带数据方向；`PtpTransport.resetDevice/cancelAndResetDevice` 是 USB 专属，
    不能放进共享抽象；事件读取必须移出相机互斥锁；`CameraSyncEngine` 的「事件通道连续失败 3 次就
    降级为列表轮询」在 PTP/IP 上是错误策略（事件连接断 = 整条 PTP/IP 连接断，规范要求关闭命令连接）。
    置信度：高（规范条款 + 仓库代码逐项对照）。
11. **事件通道只保证「通道」，不保证「ObjectAdded 一定来」**：PTP 1.0 只对主机发起的
    `InitiateCapture` 强制逐对象发 0x4002；机身本地拍摄没有逐字条款（与仓库既有调研
    `docs/research/2026-11-16-generic-ptp-event-channel.md` 的结论一致）。因此 PTP/IP 也不能省掉
    连接时的基线 reconcile 与安全轮询。置信度：中高。
12. **无真机单测可行**：用 JVM `ServerSocket` 写一个脚本化 Responder，覆盖 2 条连接的握手、
    6 个只读操作、Data-In/Data-Out、Cancel、Event、Probe 与分帧异常，即可把线协议与状态机全部
    测在本地；最小交互清单见 §10。置信度：高（协议是纯文本/二进制约定，无硬件依赖）。

**未能验证 / 仍存不确定**：零长度 Data-In 的编码、事件是否可在 `OpenSession` 之前推送、
Connection Number 不匹配时的规定行为、`DataPhaseInfo=Unknown` 的数值分歧、真实相机的分片大小、
厂商私有偏差。逐条见 §11。

---

## 2. 规范与来源谱系

### 2.1 谁定义了 PTP/IP

- **CIPA DC-005-2005**《"Picture Transfer Protocol" over TCP/IP networks (PTP-IP)》，2005-11-08
  发布，2019-06 确认，共 30 页。这是唯一的正式 PTP/IP 1.0 标准。
  <https://www.cipa.jp/std/documents/download_e.html?CIPA_DC-005-2005>
  （页面要求先接受免责声明，POST `dlltarget=CIPA_DC-005-2005` 到 `/std/documents/dll.cgi`；
  取回的 PDF 30 页、352,175 字节、SHA-256 `75e1a2b7…331966`）。
- **CIPA DC-X005-2005**（草案，2005-07-28，28 页）
  <https://www.cipa.jp/std/documents/e/DC-X005.pdf>
  （768,970 字节，SHA-256 `224989c8…32b921`）。草案封面写明 "draft for comment only …
  Readers shall not design products based on this document"。
- **CIPA DC-005 White Paper**（2005-11-08）
  <https://www.cipa.jp/std/documents/e/CIPA_DC-005_Whitepaper_ENG.pdf>
  第 5.3–5.4 节复述双连接与 7 步握手，可作为标准的入门级第一方旁证。
- **PIMA 15740:2000**（PTP 1.0）是 DC-005 通篇引用的 `[1]`：传输要求 Clause 7、事务 Clause 9.3、
  响应码 Clause 11、事件 Clause 12。
  <https://staroceans.org/documents/pima15740-2000.pdf>
  （Cornell 镜像：<https://people.ece.cornell.edu/land/courses/ece4760/FinalProjects/f2012/jmv87/site/files/pima15740-2000.pdf>）
- **ISO 15740** 是 PTP 的 ISO 版本（2005 / 2008 / 2013 三版，向后兼容）。ISO 15740:2013 的
  参考文献第 14 条把 **CIPA DC-005-2005** 列为外部引用；IS&T 的 PTP 标准页也把传输实现分为
  USB（USB-IF Still Image Device Class）与 TCP/IP（CIPA PTP-IP）两条。
  <https://imaging.org/IST/ist/standards/PTP_Standards.aspx>
  结论：**ISO 15740 正文没有 PTP/IP 的 Annex**；PTP/IP 的规范所有权在 CIPA。
  置信度：高（IS&T 第一方页面 + ISO 参考条目；ISO 全文付费，未逐页核对）。
- **IANA** 端口注册：相邻两条条目 `ptp` / `15740` / `tcp` 与 `ptp` / `15740` / `udp` /
  "Picture Transfer Protocol" / [Petronel Bigioi] / 2004-11 / `Defined TXT keys: guid=<Device guid>`。
  <https://www.iana.org/assignments/service-names-port-numbers/service-names-port-numbers.csv>
  注意：规范只要求 Responder 在 **TCP** 15740 监听（DC-005 §4，p.19）；UDP 15740 是发现用的
  注册项（TXT 键 `guid`），不是 PTP/IP 数据通道。

### 2.2 版本与日期

| 文档 | 日期 | 页数 | 数值是否公开 | 用途 |
|---|---|---|---|---|
| CIPA DC-X005-2005（草案） | 2005-07-28 | 28 | **否**（`0x0000NNNN*`） | 只用于理解设计意图与章节结构 |
| CIPA DC-005-2005（标准） | 2005-11-08 | 30 | 是 | **唯一的规范依据** |
| CIPA DC-005 White Paper | 2005-11-08 | 6 | 部分 | 握手叙述的第一方旁证 |
| PIMA 15740:2000（PTP 1.0） | 2000-07-05 | 148 | 是 | 事务、响应码、事件语义 |
| ISO 15740:2013（PTP 1.11） | 2013 | — | 付费 | 仅用于确认谱系；本次未使用正文 |

### 2.3 来源分级（本报告实际读了什么）

- **规范（承载结论）**：DC-005-2005 全文、DC-X005-2005 全文、PIMA 15740:2000 的 Clause 7/9.3/11/
  12/Annex D、USB SIC 1.0 的 §5.2.1/§5.2.3/§7.2.1.1、IANA 注册表。
- **实现（仅交叉验证，不抄代码）**：
  - libgphoto2 `master` 的 `camlibs/ptp2/ptpip.c` 与 `ptp.h`（**LGPL-2.1**）：包类型常量、
    各字段偏移、名称编码、Start/Data/End 处理。
  - `malc0mn/ptp-ip`（**MIT**）的 `ip/packets.go`：包类型常量、DataPhase 常量、FailReason。
  - 两者与规范一致的项才写进结论；分歧项进 §11。
- **二手（只作旁证）**：gPhoto 的 PTP/IP 逆向文档 <http://gphoto.sourceforge.net/doc/ptpip.php>
  （给出 11=Cancel、12=End Data 的生态观察与「GUID 常取 MAC」的观察）；
  `OpenZCine` 的 PTP/IP 页面（其包类型表只列 1–5，不能作为完整表使用）。

### 2.4 草案与最终标准的两处实质差异（读错就会写错）

1. **数值被隐藏**。草案 §2.3（p.9–17）的包类型表与 DataPhaseInfo 表全部写作 `0x0000NNNN*`，
   并在表头注明 "0x0000NNNN* means hidden Value"。只读草案 PDF 无法得到任何编号。
2. **章节顺序与数值顺序相反**。最终标准正文依次是 §2.3.10 Data、§2.3.11 End Data、
   §2.3.12 Cancel、§2.3.13 Probe Request、§2.3.14 Probe Response；而 §2.3 开头的数值表是
   `0x0009` Start、`0x000A` Data、**`0x000B` Cancel**、**`0x000C` End Data**、`0x000D` Probe、
   `0x000E` Probe Response。
   以章节号推数值会把 Cancel 与 End Data 写反，症状是：响应方把「数据结束」当成「取消」，
   或在取消时把最后一包数据丢弃后仍等 End Data，连接随即错位。规范没有勘误说明这一点，
   只能以数值表为准。两份直接核对过的实现常量表（libgphoto2 `ptp.h:167–180`、
   ptp-ip `ip/packets.go`）都与数值表一致；libpict `ptp.h` 的二手页面也一致。
   没有检索到「相机用反」的证据，但这只能靠真机抓包确认。

---

## 3. 连接与握手

### 3.1 角色与端口

- 发起方（Initiator，如手机/PC）是 TCP **客户端**；响应方（Responder，如相机）是 TCP **服务器**。
- Responder 在 **TCP 15740** 上监听（DC-005 §2.2.3.1 p.7、§4 p.19）。地址通常由发现机制得到
  （Zeroconf/UPnP/手工配置，Annex 5.2 p.20）。
- 一个 PTP/IP 连接 = **两条 TCP 连接**：Command/Data 与 Event。一个 PTP 会话需要一对连接；
  多个并发 PTP 会话就是多对连接（白皮书 §5.3）。
- PTP/IP **不携带 SessionID**（DC-005 §1.6.3 p.2、§2.4 p.17）：`OpenSession` 操作里的
  SessionID 参数仍然存在，但 TCP 连接对本身才是会话的身份。响应方可以靠限制连接数来限制会话数。

### 3.2 建立时序（规范 §2.2.3.1，p.7–8）

```
Initiator                                   Responder
   |  1. TCP connect -> 15740 (Command/Data)   |
   |------------------------------------------>|
   |  2. Init_Command_Request (GUID, Name, Ver) |
   |------------------------------------------>|
   |  3. Init_Command_Ack (ConnNo, GUID, Name)  |   或 Init_Fail(reason) 后关闭
   |<------------------------------------------|
   |  4. TCP connect -> 15740 (Event)           |
   |------------------------------------------>|
   |  5. Init_Event_Request (ConnNo)            |
   |------------------------------------------>|
   |  6. Init_Event_Ack                         |   或 Init_Fail(reason)
   |<------------------------------------------|
   |  7. PTP/IP connection established          |
```

逐步的规范措辞（不是解释，是要求）：

1. 发起方建立底层 Command/Data TCP 连接。
2. 连接建立后**立即**发送 `Init_Command_Request`，携带身份（GUID 与 Friendly Name）。
3. 响应方回 `Init_Command_Ack`，或回 `Init_Fail` 并关闭命令连接；发起方收到 `Init_Fail`
   **必须**关闭自己的命令连接端。
4. 收到 `Init_Command_Ack` 后，发起方**必须**建立 Event TCP 连接。
5. 连接建立后**立即**发送 `Init_Event_Request`，携带上一步拿到的 Connection Number；
   响应方**应当**用它把两条连接关联到同一个 PTP/IP 连接与同一个 PTP 会话。
6. 响应方在事件连接上回 `Init_Event_Ack`；资源不足时回 `Init_Fail`。
7. 收到 `Init_Event_Ack` 后，PTP/IP 连接才算建立，才能开始发操作请求。
8. 事件连接建立失败 → **必须**关闭命令连接；发起方可以稍后重试整套建立。
9. 建议整个建立过程设 **30 s** 超时。

白皮书 §5.4 的 7 步与之一致，并明确「事件连接异步承载与命令/数据连接相关的 PTP 事件」。

### 3.3 失败分支

| 场景 | 规范行为 | 客户端应做什么 |
|---|---|---|
| 命令连接上收到 `Init_Fail` | 响应方发完即关闭该连接 | 关闭自己的命令连接；不再发任何包；按 Reason 决定是否重试 |
| 事件连接上收到 `Init_Fail` | 同上，且规范要求关闭「被拒绝的这条 PTP/IP 连接」 | 关闭事件连接，并关闭命令连接（§2.2.3.1 第 8 条） |
| 事件 TCP 连不上 / 握手超时 | — | 关闭命令连接，整体重试（30 s 预算内） |
| 重复 `OpenSession` | 响应方可回 `SessionAlreadyOpen`（0x201E） | 沿用仓库现有策略：`CloseSession` 后重开（`PtpSession.kt:45-59,142-158`） |
| 响应方忙 | `Init_Fail(FAIL_BUSY)` 或 `DeviceBusy`（0x2019） | 退避重试，不要连续重连 |

`Init_Fail` 的 Reason（DC-005 §2.3.5 p.11）：

| 值 | 名称 | 含义 |
|---|---|---|
| 0x00000001 | FAIL_REJECTED_INITIATOR | 响应方实现了绑定（bonding），该发起方不在允许列表 |
| 0x00000002 | FAIL_BUSY | 活动连接过多，可以稍后重试 |
| 0x00000003 | FAIL_UNSPECIFIED | 其他拒绝原因 |

规范未定义收到 `Init_Fail` 后是否必须等待多久才能重连，也未定义「Connection Number 与
事件连接不匹配」时的具体响应——后者见 §11。

### 3.4 TCP 参数（§2.2.3.2，p.7）

- **Keep Alive 应当开启**：让 TCP 栈在空闲期探测对端存活，PTP/IP 层因此不必自己做心跳。
- **应当关闭 Nagle**：避免命令码/响应被延迟合并。
- 规范没有要求 TLS、认证或完整性保护；Annex 5.3/5.4（p.21）明确「认证不是 PTP/IP 层的责任，
  数据安全不在范围内」。即：**明文、无认证**，GUID/名称是唯一的身份线索。

### 3.5 关闭（§2.2.3.3，p.7）

- 发起方发起关闭；**两条 TCP 连接都必须关闭**。
- 任一条连接上出现「可信赖性被破坏」的错误，就应触发整体关闭。
- 规范未定义半关闭（FIN 只关一条）的语义；实践上按「任一条断 = 连接断」处理（§2.5 p.17）。

### 3.6 多会话

- 响应方可以支持多个并发 PTP 会话，每个会话一对 TCP 连接；`Connection Number` 只用于
  建立阶段把两条连接配对，配对成功后可以复用（§2.3.2 p.10）。
- 响应方可以用 `DeviceBusy` 拒绝新的 `OpenSession`（§1.6.3 p.2），也可以直接限制接受的连接数。

---

## 4. 包与帧

### 4.1 通用帧头（§2.3，p.8）

| 偏移 | 字段 | 字节 | 类型 | 说明 |
|---|---|---|---|---|
| 0 | Length | 4 | UINT32 | **整包**长度，含这 8 字节头；不是载荷长度 |
| 4 | Packet Type | 4 | UINT32 | 见 §4.2；0 是 Invalid，不得发送 |
| 8 | Payload | 可变 | — | 各包类型不同 |

所有多字节值**小端**（§2.3 第一句，p.8）。没有对齐填充，没有校验和。

与 USB PTP 的对照（同一逻辑位置）：

| 项 | USB PTP（`PtpContainer.kt:11-16`） | PTP/IP |
|---|---|---|
| 帧头长度 | 12 字节 | 8 字节 |
| 第二字段 | `Type` u16（1..4） | `PacketType` u32（1..14） |
| 第三字段 | `Code` u16（opcode / response / event） | 无；code 在载荷里，位置随包类型变 |
| 第四字段 | `TransactionID` u32 | 无；TID 在载荷里 |
| 长度含义 | 整容器长度，含 12 字节头 | 整包长度，含 8 字节头 |

### 4.2 包类型总表（§2.3，p.8–9）

| 值 | 规范名称 | 通道 | 方向 | 8 字节头之后的载荷 |
|---|---|---|---|---|
| 0x00000000 | Invalid Value | — | — | 保留，不得发送 |
| 0x00000001 | Init Command Request | Command/Data | I→R | GUID(16) + FriendlyName(UTF-16LE) + ProtocolVersion(4) |
| 0x00000002 | Init Command Ack | Command/Data | R→I | ConnectionNumber(4) + GUID(16) + FriendlyName + ProtocolVersion(4) |
| 0x00000003 | Init Event Request | Event | I→R | ConnectionNumber(4) |
| 0x00000004 | Init Event Ack | Event | R→I | 无 |
| 0x00000005 | Init Fail | 任一条 | R→I | Reason(4) |
| 0x00000006 | Operation Request | Command/Data | I→R | DataPhaseInfo(4) + OperationCode(2) + TID(4) + Param×n |
| 0x00000007 | Operation Response | Command/Data | R→I | ResponseCode(2) + TID(4) + Param×n |
| 0x00000008 | Event | Event | R→I | EventCode(2) + TID(4) + Param×n（n≤3） |
| 0x00000009 | Start Data | Command/Data | 双向 | TID(4) + TotalDataLength(8) |
| 0x0000000A | Data | Command/Data | 双向 | TID(4) + Data |
| **0x0000000B** | **Cancel** | **Command/Data 与 Event 都发** | I→R | TID(4) |
| **0x0000000C** | **End Data** | Command/Data | 双向 | TID(4) + Data（可为 0） |
| 0x0000000D | Probe Request | Event | 双向 | 无 |
| 0x0000000E | Probe Response | Event | 双向 | 无 |
| 0x0000000F–0xFFFFFFFF | Reserved | — | — | — |

> 方向里的 I/R 是发起方/响应方；Start/Data/End 的「双向」指随数据流方向走：
> Data-In 时 R→I，Data-Out 时 I→R。

### 4.3 逐包二进制布局

#### 4.3.1 Init Command Request（§2.3.1，p.9–10）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `8 + 16 + 2(n+1) + 4` |
| 4 | Packet Type | 4 | 0x00000001 |
| 8 | Initiator GUID | 16 | UINT8[16]，不透明；全 `0xFF` 表示匿名发起方 |
| 24 | Initiator Friendly Name | 2(n+1) | UTF-16LE，以 `0x0000` 结尾；n 为结尾前的码元数，n ≤ 39 |
| 24+2(n+1) | Initiator Protocol Version | 4 | UINT32，`(major << 16) \| minor`；1.0 = 0x00010000 |

- 名称：「Unicode 字符串」，必须 NUL 结尾；最大 40 个 Unicode 字符（含结尾 NUL）；
  不用名称时也必须有一个 NUL（2 字节 `00 00`）。结合「所有多字节小端」，线上就是 **UTF-16LE**
  （libgphoto2 `ptpip.c:461-466` 也是逐字符写 `htod16a`，即 UCS-2 LE）。
- GUID：16 字节原样传输，没有字节序概念；规范建议跨会话稳定，用于绑定（Annex 5.3 p.21）。
  规范没有规定它必须是 UUIDv4；只要求全局唯一。全 `0xFF` 是特殊匿名值，是否接受由响应方决定。
- 版本字段的字节陷阱：值 0x00010000 按小端写成 `00 00 01 00`，所以「按两个 u16 读」时
  **低偏移处是 minor，高偏移处是 major**。直接按结构体 `{u16 major; u16 minor}` 读会得到
  major=0、minor=1。§3（p.19）定义了版本语义：major 在高 16 位，minor 在低 16 位；
  minor 递增表示向后兼容的小改动，major 递增表示可能不兼容。

#### 4.3.2 Init Command Ack（§2.3.2，p.10）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `8 + 4 + 16 + 2(m+1) + 4` |
| 4 | Packet Type | 4 | 0x00000002 |
| 8 | Connection Number | 4 | UINT32，响应方分配 |
| 12 | Responder GUID | 16 | UINT8[16] |
| 28 | Responder Friendly Name | 2(m+1) | UTF-16LE，NUL 结尾，m ≤ 39 |
| 28+2(m+1) | Responder Protocol Version | 4 | 同 §4.3.1 |

- Connection Number 是「建立阶段的配对号」，不是 PTP SessionID，也不出现在后续操作包里；
  规范允许它在配对成功后复用。
- 发起方如果无法接受响应方的版本，应关闭连接（§2.3.2 p.10）；实际实现通常只校验 major=1。

#### 4.3.3 Init Event Request（§2.3.3，p.10）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | 固定 12 |
| 4 | Packet Type | 4 | 0x00000003 |
| 8 | Connection Number | 4 | 必须等于 Ack 里的值 |

#### 4.3.4 Init Event Ack（§2.3.4，p.11）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | 固定 8 |
| 4 | Packet Type | 4 | 0x00000004 |

没有任何载荷。收到它之后才允许发 Operation Request（§2.2.3.1 第 7 步）。

#### 4.3.5 Init Fail（§2.3.5，p.11）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | 固定 12 |
| 4 | Packet Type | 4 | 0x00000005 |
| 8 | Reason | 4 | 1 / 2 / 3，见 §3.3 |

可以出现在任一条连接上；发出后响应方**应当**关闭整条 PTP/IP 连接（两条 TCP）。

#### 4.3.6 Operation Request（§2.3.6，p.12–13）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `18 + 4n`（n ≤ 5） |
| 4 | Packet Type | 4 | 0x00000006 |
| 8 | Data Phase Info | 4 | 1 / 2 / 0，见下表 |
| 12 | Operation Code | 2 | UINT16，如 0x1001 GetDeviceInfo |
| 14 | Transaction ID | 4 | UINT32 |
| 18 | Parameter 1 | 4 | 可省略 |
| 22 | Parameter 2 | 4 | 可省略 |
| 26 | Parameter 3 | 4 | 可省略 |
| 30 | Parameter 4 | 4 | 可省略 |
| 34 | Parameter 5 | 4 | 可省略 |

`Data Phase Info`（§2.3.6 p.12）：

| 值 | 名称 | 含义（从发起方视角） |
|---|---|---|
| 0x00000001 | No Data or Data In Phase | 我不发数据；响应方可能发数据，也可能只回 Response。**不保证有数据** |
| 0x00000002 | Data Out Phase | 我要发数据；本包之后**必须**紧跟 `Start_Data` |
| 0x00000000 | Unknown Data Phase | 发起方自己也不知道方向。标准操作禁用；规范建议处理不了的响应方直接关连接 |

- 标准 PTP 操作**必须**只用 1 或 2；0 只留给「USB↔PTP/IP 桥接」这类特殊场景（§2.3.6 脚注
  p.12–13 明确说它「会显著增加实现复杂度」）。
- 这条规则解释了为什么 `GetObject`（读数据）也填 **1**：发起方只知道「我不发数据」，
  数据到底有没有、是什么类型，要看响应方下一包。
- 零长度 Data-Out 的两种写法（§2.3.6 的 Note，p.12–13）：
  1. `DataPhaseInfo=1`，完全跳过数据阶段，响应方直接回 Response；
  2. `DataPhaseInfo=2`，发一个 `Start_Data` 且 `TotalDataLength=0`，再发一个空的 `End_Data`，
     不得再发 `Data`。

#### 4.3.7 Operation Response（§2.3.7，p.13–14）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `14 + 4n`（n ≤ 5） |
| 4 | Packet Type | 4 | 0x00000007 |
| 8 | Response Code | 2 | UINT16，如 0x2001 OK、0x201F Transaction Cancelled |
| 10 | Transaction ID | 4 | 必须回显请求的 TID |
| 14 | Parameter 1 | 4 | 可省略 |
| 18 | Parameter 2 | 4 | 可省略 |
| 22 | Parameter 3 | 4 | 可省略 |
| 26 | Parameter 4 | 4 | 可省略 |
| 30 | Parameter 5 | 4 | 可省略 |

注意：Response **不是**「带 ResponseCode 的容器」，它就是自己这一种包；载荷里没有 opcode 回显，
只能靠 TID 关联。

#### 4.3.8 Event（§2.3.8，p.14–15）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `14 + 4n`（n ≤ 3） |
| 4 | Packet Type | 4 | 0x00000008 |
| 8 | Event Code | 2 | UINT16，如 0x4002 ObjectAdded |
| 10 | Transaction ID | 4 | 与具体事务无关时**必须**为 `0xFFFFFFFF` |
| 14 | Parameter 1 | 4 | 可省略 |
| 18 | Parameter 2 | 4 | 可省略 |
| 22 | Parameter 3 | 4 | 可省略 |

- 最多 3 个参数（PTP 1.0 §12.2 Table 21 也是 3 个；USB 事件容器同样 3 个）。
- 规范没有给 PTP/IP 定义事件的 ACK/重传；可靠性由 TCP 提供，断链即丢，靠 `UnreportedStatus`
  （0x400E）让主机重新对齐。

#### 4.3.9 Start Data（§2.3.9，p.15）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | 固定 20 |
| 4 | Packet Type | 4 | 0x00000009 |
| 8 | Transaction ID | 4 | 本次数据阶段所属事务 |
| 12 | Total Data Length | 8 | UINT64 LE；`0xFFFFFFFFFFFFFFFF` = 长度未知 |

没有载荷字段，固定 20 字节。

#### 4.3.10 Data（§2.3.10，p.15–16）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `12 + len(payload)` |
| 4 | Packet Type | 4 | 0x0000000A |
| 8 | Transaction ID | 4 | 必须与 Start 一致 |
| 12 | Data Payload | length-12 | 任意分片大小 |

规范明确：TCP 是可靠字节流，正常情况下不需要分片/重组；但**允许**为了「可取消」而分片，
且**不要求**任何校验。分片大小完全由发送方决定，接收方不得假设「一包 = 整个对象」。

#### 4.3.11 End Data（§2.3.11，p.16）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | `12 + len(payload)` |
| 4 | Packet Type | 4 | **0x0000000C** |
| 8 | Transaction ID | 4 | 必须与 Start 一致 |
| 12 | Data Payload | length-12 | 可为 0，也可携带最后一段数据 |

#### 4.3.12 Cancel（§2.3.12，p.16）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | 固定 12 |
| 4 | Packet Type | 4 | **0x0000000B** |
| 8 | Transaction ID | 4 | 要取消的事务 |

方向只有 I→R；**Command/Data 与 Event 两条连接都要发**（§2.2.1–2.2.2 p.6、§2.7.1 p.18）。

#### 4.3.13 Probe Request / Probe Response（§2.3.13–2.3.14，p.16–17）

| 偏移 | 字段 | 字节 | 说明 |
|---|---|---|---|
| 0 | Length | 4 | 固定 8 |
| 4 | Packet Type | 4 | 0x0000000D / 0x0000000E |

- 两条都**只在 Event 连接**上发送。
- 收到 `Probe_Request` 必须**立即**回 `Probe_Response`；没收到 Request 不得发 Response。
- 发起方发 Request 后建议 10 s 内等到 Response，否则关闭会话。

### 4.4 偏移陷阱汇总

| 陷阱 | 正确值 | 如果按 USB 习惯写会怎样 |
|---|---|---|
| 头长度 | 8 | 把前 8 字节当 12 字节头 → 少读 4 字节，后续全错位 |
| `Type` 宽度 | u32 | 当成 u16 → code 被读成类型的一部分 |
| Operation Request 参数起点 | 18 | 按「12 字节头 + 参数」写成 16 → 前两个字节错位 |
| Operation Response 参数起点 | 14 | 按「12 字节头 + 4」写成 16 → 参数整体偏 2 |
| Event 参数起点 | 14 | 同上 |
| `TotalDataLength` | 8 字节，低 32 位在偏移 12，高 32 位在 16 | 只读低 32 位会丢失 >4 GiB 的总长 |
| `length` 语义 | 含 8 字节头 | 当成载荷长度 → 多读 8 字节 |
| 版本字段 | major 在高 16 位；LE 字节序下 minor 在低偏移 | 结构体直读会得到 major=0 |
| 4 字节对齐 | 不保证（14/18） | 用 `IntArray`/`ByteBuffer.asIntBuffer()` 直接映射会读到错位数据 |

### 4.5 字节级样例

以下字节串按「每行 16 字节、`|` 分隔字段」书写，全部为小端。

**A. `Init_Command_Request`，名称 "PhotoSync"，GUID 00112233-4455-6677-8899-aabbccddeeff**

```
30 00 00 00 | 01 00 00 00 | 00 11 22 33 44 55 66 77 88 99 AA BB CC DD EE FF
50 00 68 00 6F 00 74 00 6F 00 53 00 79 00 6E 00 63 00 00 00 | 00 00 01 00
```

长度 0x30 = 48 = 8 + 16 + 20 + 4；名称 10 个码元（9 字符 + NUL）；版本 0x00010000。

**B. `Init_Command_Ack`，ConnectionNumber=1，名称 "Cam"**

```
28 00 00 00 | 02 00 00 00 | 01 00 00 00
AA BB CC DD EE FF 00 11 22 33 44 55 66 77 88 99
43 00 61 00 6D 00 00 00 | 00 00 01 00
```

长度 0x28 = 40 = 8 + 4 + 16 + 8 + 4。

**C. `Operation_Request`：GetObject(0x1009)，handle 0x00010001，TID 5，DataPhaseInfo=1**

```
16 00 00 00 | 06 00 00 00 | 01 00 00 00 | 09 10 | 05 00 00 00 | 01 00 01 00
```

长度 0x16 = 22 = 18 + 4。

**D. Data-In 响应序列（对象 3 字节，TID 5）**

```
Start:  14 00 00 00 | 09 00 00 00 | 05 00 00 00 | 03 00 00 00 00 00 00 00
Data:   0F 00 00 00 | 0A 00 00 00 | 05 00 00 00 | AA BB CC
End:    0C 00 00 00 | 0C 00 00 00 | 05 00 00 00
Resp:   0E 00 00 00 | 07 00 00 00 | 01 20 | 05 00 00 00
```

另一种同样合法的写法：`Start(3)` + 一个 `End` 携带 `AA BB CC`（不发 Data 包），再 Response。

**E. `ObjectAdded`（0x4002），handle 0x00020002，与事务无关**

```
12 00 00 00 | 08 00 00 00 | 02 40 | FF FF FF FF | 02 00 02 00
```

**F. `Cancel`（TID 5）与 `Probe_Request`**

```
Cancel: 0C 00 00 00 | 0B 00 00 00 | 05 00 00 00
Probe:  08 00 00 00 | 0D 00 00 00
```

### 4.6 长度上限（由规范的 40 字符名称上限与 5/3 参数上限推出）

| 包 | 最小长度 | 最大长度 |
|---|---|---|
| Init Command Request | 8+16+2+4 = 30 | 8+16+80+4 = 108 |
| Init Command Ack | 8+4+16+2+4 = 34 | 8+4+16+80+4 = 112 |
| Init Event Request | 12 | 12 |
| Init Event Ack | 8 | 8 |
| Init Fail | 12 | 12 |
| Operation Request | 18 | 38 |
| Operation Response | 14 | 34 |
| Event | 14 | 26 |
| Start Data | 20 | 20 |
| Data | 12 | 4 GiB−1（受 u32 Length 限制） |
| End Data | 12 | 4 GiB−1 |
| Cancel | 12 | 12 |
| Probe Request / Response | 8 | 8 |

---

## 5. 事务状态机

### 5.1 三阶段

PTP 1.0 §9.3（p.38–41）：每个操作 = Operation Request → 可选 Data Phase → Response，
同一会话同一时刻只能有一个事务。PTP/IP 把这三个阶段映射成 §4.2 的包序列，并且
**响应方/发起方各有一个明确的角色边界**。

### 5.2 三种形态

**无数据（DataPhaseInfo=1，操作本身没有数据阶段）**

```
I → R  Operation_Request(DPI=1, op, tid)
R → I  Operation_Response(code, tid)
```

**Data-In（如 GetDeviceInfo / GetStorageIDs / GetObjectInfo / GetObject）**

```
I → R  Operation_Request(DPI=1, op, tid)
R → I  Start_Data(tid, total=N 或 0xFFFFFFFFFFFFFFFF)
R → I  Data(tid, chunk)        0..k 次，任意分片
R → I  End_Data(tid, tail)     恰好一次
R → I  Operation_Response(code, tid)
```

若操作被拒绝，响应方**直接**回 `Operation_Response`，不发 `Start_Data`；客户端必须能接受
这个分支（仓库已有对应模型：`PtpDataStart.Rejected`，`PtpSession.kt:126-128`）。

**Data-Out（如 SendObject / SendObjectInfo，本仓库目前不用）**

```
I → R  Operation_Request(DPI=2, op, tid)
I → R  Start_Data(tid, total=N 或未知)
I → R  Data(tid, chunk)    ...
I → R  End_Data(tid, tail)
R → I  Operation_Response(code, tid)
```

规范 §5.6.2（p.24）允许响应方在数据还没收完时**提前**回 `Operation_Response`（错误码），
之后必须丢弃发起方继续发来的 Data 包；发起方收到提前响应后必须停止发送。这条对 Data-Out
的客户端是硬要求：不能假设「响应一定在 End 之后」。

### 5.3 零长度与未知长度

- **Data-Out 的零长度**（§2.3.6 Note，p.12–13）：见 §4.3.6 的两种写法。
- **Data-In 的零长度**：规范**没有**规定。两种可辩护的编码是
  (a) `Start_Data(total=0)` + 空 `End_Data` + Response；
  (b) 直接 Response，不发 Start。
  客户端应容忍两种；伪造 Responder 应把两种都做成可配置（§11 列为不确定项）。
- **未知总长**（`TotalDataLength=0xFFFFFFFFFFFFFFFF`，§2.3.9 p.15）：只能读到 `End_Data` 为止，
  不能预分配缓冲，也不能用总长做进度百分比；规范把这限定在「流式、大小未知」的对象上。

### 5.4 错误与提前响应

- 响应码在 PTP 1.0 §11.2（p.71–72）：`0x2001 OK`、`0x2002 General Error`、`0x2003 Session Not Open`、
  `0x2004 Invalid TransactionID`、`0x2005 Operation Not Supported`、`0x2009 Invalid ObjectHandle`、
  `0x2019 Device Busy`、`0x201E Session Already Open`、`0x201F Transaction Cancelled`。
- `Operation_Response` 的 TID 必须回显请求的 TID；错 TID 属于协议错，应当断开。
- 没有 USB 的 `Device_Busy` 轮询机制；`DeviceBusy` 就是一次普通响应，客户端退避后重发。

### 5.5 Cancel

**发起方发起**（§2.7.1 p.18）：

| 阶段 | 发起方动作 | 响应方动作 |
|---|---|---|
| Data-Out | 在两条连接上都发 `Cancel(tid)`，并停止发数据 | 尽快中断；读掉并丢弃该事务剩余的 Data 包；回 `Operation_Response(0x201F)` |
| Data-In | 在两条连接上都发 `Cancel(tid)` | 尽快中断；停止发数据；回 `0x201F` |
| 其他阶段 | 在两条连接上都发 `Cancel(tid)` | 若指向当前事务，回 `0x201F` |

**响应方发起**（§2.7.2 p.18）：不发 `Cancel` 包，而是直接回
`Operation_Response(0x201F)` 或其他错误码；Data-Out 时随后必须丢弃剩余的 Data 包。

**异步操作取消**（§2.7.3 p.18）：用该异步操作（如 `InitiateCapture`）的 TID 发 `Cancel`，
可以在任意时刻发；响应方以 PTP 事件（如 `CaptureComplete` 0x400D）结束该操作，
是否真的中断由响应方应用层决定。

**到达顺序的细节**（Annex 5.6，p.22–24）：规范用 5 个 case 枚举「Cancel 先到哪条连接」：

- Case 1：Cancel 早于 Operation Request。命令连接上「不可能」（包还没发）；事件连接上先收到
  则**忽略**。
- Case 2/3/4：Cancel 在操作请求之后、数据阶段中、或数据刚结束但响应未开始。命令连接先收到 →
  立即中断并回 0x201F，忽略事件连接那份；事件连接先收到 → 响应方**等命令连接那份**到齐
  （期间忽略 Data/Start/End），再回 0x201F。
- Case 5：响应已经开始 → 两份都忽略。

对实现的意义：Cancel 是**两包一对**的协议，客户端不能只发一条连接就假定取消生效；
响应方也要能容忍「只收到一份」的状态（规范只描述了等待，没有定义超时）。

### 5.6 TransactionID 规则

PTP 1.0 §9.3.1（p.38–39）：

- 每个会话内从 `0x00000001` 连续递增，`0x00000000` 只用于 `OpenSession`，
  `0xFFFFFFFF` 保留（不合法）。
- 到 `0xFFFFFFFE` 后回卷到 1。
- PTP/IP 的 `OpenSession` 也用 TID 0；`GetDeviceInfo` 在会话外也用 0（§2.3.6 p.13）。
  仓库当前实现与此一致：关闭态用 0（`PtpSession.kt:231-235`），`activate()` 后从 1 开始
  （`PtpSession.kt:160-163`）。

---

## 6. 与本仓库 USB PTP 栈逐项对比

| # | 维度 | 本仓库 USB（文件:行） | 标准 PTP/IP | 根本差异 |
|---|---|---|---|---|
| 1 | 帧格式 | 12 字节容器头 `Length/Type(u16)/Code(u16)/TID`（`PtpContainer.kt:11-29,67`） | 8 字节包头 `Length/Type(u32)`，code/TID 在载荷内且偏移随包型变 | 头宽度与字段顺序不同；不能共用解析器 |
| 2 | 包种类 | 4 种容器：Command/Data/Response/Event（`PtpContainer.kt:69-72`） | 14 种包：握手 5 + 操作 2 + 事件 1 + 数据 3 + Cancel 1 + Probe 2 | PTP/IP 把「阶段」提升为独立包型 |
| 3 | 方向声明 | 无；由 data 容器是否存在 + opcode 语义推断 | `DataPhaseInfo` 必须由发起方在请求里声明（1/2/0） | PTP/IP 要求「先声明再发」，声明错会直接让对端等错方向 |
| 4 | 数据阶段开始 | 直接一个 Data 容器（长度在头里，`PtpContainer.kt:98-105`） | 先 `Start_Data`（u64 总长或未知），再若干 `Data`，再 `End_Data` | 长度语义、分片、结束标记全不同 |
| 5 | 结束标记 | 短包/ZLP（PIMA Annex D p.133–134） | `End_Data` 包（0x000C） | TCP 没有「短包」概念，必须显式结束包 |
| 6 | 大对象 | 32 位长度、单容器、`openBody` 流式（`PtpTransport.kt:29-30`） | 64 位总长、可未知、任意分片、`remaining` 不能是 Int | 2 GiB/4 GiB 边界与进度模型不同 |
| 7 | 零长度 | 空 Data 容器或直接 Response | Data-Out 有两条合法路径；Data-In 规范沉默 | 边界行为未被规范完全钉死 |
| 8 | 传输可靠性 | USB bulk + ZLP + halt 语义 | TCP 字节流 + 长度前缀 | 没有「包边界丢失」的物理信号，只有长度 |
| 9 | 错误恢复 | `ResetDevice(0x66)` + `ClearHalt` + `Get_Device_Status(0x67)` + drain（`PtpUsbRecovery.kt:21-60`） | **没有**；只能 Cancel + 关两条 TCP + 重新握手 | `resetDevice()` 在 PTP/IP 上无对应物 |
| 10 | Cancel | 类请求 0x64，载荷 `CancellationCode=0x4001` + TID（USB SIC §5.2.1）；设备以 `DeviceBusy` 轮询直到 OK | `Cancel` 包 0x000B，TID 在偏移 8；**两条连接都发**；响应 0x201F | 控制请求 vs 数据包；轮询 vs 直接响应 |
| 11 | 事务 ID | 同一设备隐式会话；关闭态 0，开会话后 1 起 | 相同规则，但会话由 TCP 对标识；`SessionID` 不上线 | 会话身份模型不同 |
| 12 | 事件 | USB 中断端点（PIMA Annex D.4.3）或厂商私有 RPC 轮询（`CameraEventChannel.kt:34-43`） | 独立 TCP 事件连接、推送、无 ACK | 轮询/请求-响应 → 长连接推送 |
| 13 | 事件与命令并发 | 单条 bulk 管道 + 相机互斥锁（`PtpCamera.kt:399-414`） | 事件连接天然并发；命令连接仍单事务 | 事件读取必须离开相机互斥锁 |
| 14 | 设备发现 | USB 枚举 + 权限对话框 | Zeroconf/UPnP/手工；TCP 15740；IANA TXT `guid` | 连接入口与权限模型不同 |
| 15 | 超时 | 每 URI/每次 bulk 5 s / 15 s（`UsbPtpTransport.kt:192-202`） | 握手 30 s、Probe 10 s；其余是 socket 读超时 | 超时对象从「一次 URB」变成「一段时间无字节」 |
| 16 | 认证/安全 | 物理连接 + Android USB 权限 | 明文、无认证；认证/加密不在规范范围（Annex 5.3/5.4 p.21） | 威胁模型完全不同 |
| 17 | 多会话 | 一个 USB 设备一个会话 | 响应方可接受多对 TCP；可用 DeviceBusy 拒绝 | PTP/IP 显式支持并发会话 |
| 18 | 连接关闭 | 释放接口 + 关 fd（`UsbPtpTransport.kt:141-144`） | 两条 TCP 都必须关；任一条断即整连接断 | 「连接」是逻辑概念，不是一条 fd |

补充解释（表格里放不下的三点）：

- **第 3 条的实质**：USB 上主机发 `GetObject` 后只是「等」，相机要么发 Data 容器要么发 Response；
  主机不需要预先声明。PTP/IP 把「我不发数据」写进请求（`DataPhaseInfo=1`），响应方据此按
  「无数据阶段」处理：直接回 Response（或按实现报错）而不读数据；随后主机再发 Start/Data
  就会被当成新事务的包——**流错位**。
- **第 5 条的实质**：USB 的 Data 容器有明确长度，短包/ZLP 只是物理层终止；PTP/IP 的
  `End_Data` 是协议层终止，且**可以携带最后一段数据**。因此「最后一个 Data 包」与
  「End Data 包」都可能带字节，读取循环必须按包型判断，不能按「读到总长就结束」。
- **第 9 条的实质**：USB 的 reset/halt/status 是「同一条物理管道内的重新同步」；PTP/IP 没有
  任何带内重新同步机制。TCP 流一旦读错一个 `Length`，后续字节的边界就永久丢失，
  唯一恢复是关闭并重建两条连接。

---

## 7. 对抽象重构的硬约束

下面分成「规范强制」与「由规范推出的实现约束」；每条都指向仓库里会被影响的位置。

### 7.1 规范强制（不做就无法互操作）

1. **两条连接、固定顺序、事件连接最后建**（§2.2.3.1）。不能只开一条连接复用事件，
   也不能先开事件连接。→ 传输层必须能表达「两个 socket 的生命周期」。
2. **收到 `Init_Event_Ack` 之前不得发 Operation Request**（§2.2.3.1 第 7 步）。
   → 连接状态机必须有 `CommandAcked`/`EventAcked`/`Ready` 三个状态，不能「连上就发」。
3. **Connection Number 必须原样回送**（§2.3.3）。→ 传输层要保存握手结果。
4. **DataPhaseInfo 必须按操作声明，标准操作只能 1/2**（§2.3.6）。
   → 会话层需要一张「操作 → 数据方向」表，不能靠「有没有数据容器」推断。
5. **Data-In 的 Start/Data/End 顺序与 End 的唯一性**（§2.3.9–2.3.11）。
   → 读取端必须以包型驱动，不能以「读到总长」驱动。
6. **Cancel 必须在两条连接上都发，且响应是 0x201F**（§2.7.1）。
   → Cancel 不是「命令通道的一个请求」，而是成对的控制包。
7. **事件连接失败/事件 socket 断 = 整条 PTP/IP 连接断，必须关闭命令连接**（§2.2.3.1 第 8 条、
   §2.2.3.3、§2.5）。→ 不能「事件失败就降级轮询」。
8. **握手总预算 30 s，Probe 响应预算 10 s**（§2.2.3.1、§2.3.13）。
   → 超时策略要按阶段配置，不能沿用 USB 的 5 s/15 s。
9. **所有多字节小端、长度含头、无对齐**（§2.3、§4.4）。→ 解析器必须按字节偏移手写，
   不能把整个包映射成结构体/IntArray。
10. **不携带 SessionID**（§1.6.3、§2.4）。→ 不要在 PTP/IP 包里找/写 SessionID 字段。

### 7.2 由规范推出的实现约束（仓库层面的硬约束）

1. **`PtpContainer` / `PtpContainerHeader` / `PtpResponsePacket` 不可复用**。
   它们把 12 字节头、`Type(u16)+Code(u16)`、参数从 12 开始全部写死
   （`PtpContainer.kt:11-29,47-62`）。PTP/IP 需要独立的 `PtpIpPacket` 编解码；
   能共享的只有 `PtpOp`/`PtpStatus`/`PtpEvent` 常量与数据集解析。
2. **`PtpTransport` 的接口形状不够**。当前只有
   `writeContainer(bytes)` / `readHeader()` / `readBody(n)` / `openBody(n)` / `resetDevice()` /
   `cancelAndResetDevice(tid)`（`PtpTransport.kt:21-56`）。PTP/IP 需要：
   - `sendOperation(opcode, tid, params, dataPhase)`（写 0x0006，含 DPI）；
   - `readPacket()`（返回带类型的包，而不是「容器头」）；
   - `startDataOut(tid, total)` / `writeData(tid, bytes)` / `endData(tid, tail)`；
   - `cancel(tid)`（两条连接都写）；
   - 事件侧的 `readEvent()` / `sendProbe()` / `readProbe()`。
   这些不是「加几个默认方法」能覆盖的，接口需要按传输能力重构。
3. **`PtpSession` 必须显式建模方向**。`transactForData` 假定「命令之后不是 Response 就是
   Data 容器」，`beginData` 只支持 Data-In，`finishData` 假定「响应紧跟数据体」
   （`PtpSession.kt:96-140,178-220`）。PTP/IP 需要：
   - 为每个 opcode 声明 `DataPhase { NONE_OR_IN, OUT }`；
   - Data-In 读 `Start_Data` 的 u64 总长（而不是 32 位 `header.length-12`）；
   - Data-Out 由会话层驱动 Start/Data/End；
   - 允许「请求被拒绝 → 直接 Response」的短路径。
4. **`PtpBody.remaining: Int` 不足**（`PtpTransport.kt:61`）。PTP/IP 的总长是 u64；
   即便照片不会超过 2 GiB，类型上也应改成 `Long` 或在边界处显式截断并校验。
5. **`resetDevice()`/`cancelAndResetDevice()` 不能留在共享抽象里**。它们是 USB 类请求
   （0x66/0x64/0x67）的编排（`UsbPtpRecovery.kt:21-60`），PTP/IP 没有对应语义。
   共享层应只暴露 `abort()`（关连接），USB 实现内部再做 reset/halt/drain。
6. **事件读取必须离开相机互斥锁**。当前 `pollEvents()` 在 `camera.locked { }` 内调用
   （`PtpCamera.kt:293-295`），而 PTP/IP 的事件 socket 是长时间阻塞的独立流；
   放进互斥锁会让一次 `read` 阻塞所有命令。必须改成独立 reader + `Flow`/`Channel`，
   并在 `PtpCamera` 之外暴露。
7. **`CameraEventChannel.poll()` 的拉模型与 PTP/IP 的推模型不兼容**
   （`CameraEventChannel.kt:34-43`）。需要新增推送型接口（或把现有接口泛化为
   `Flow<CameraEvent>`），厂商轮询实现降级为适配器。
8. **`chooseTriggerChannel(eventOperation, operationsSupported)` 的判据失效**
   （`SyncPolicy.kt:21-27`）。PTP/IP 的事件能力是**传输属性**，不是 `DeviceInfo.OperationsSupported`
   里的某个厂商 opcode。触发通道选择应变成「传输是否提供事件通道」。
9. **「事件通道失败 3 次 → 降级列表轮询」在 PTP/IP 上是错的**
   （`CameraSyncEngine.kt:132-157`、`SyncPolicy.kt:44`）。事件 socket 断意味着整条连接断
   （§2.2.3.3），继续在命令 socket 上轮询违反规范，也会读到半关闭的流。应改为「断链 →
   重建连接 → 重新握手 → 重新基线」。
10. **`linkBroken` 的语义可以保留，但触发条件要换**：USB 是「传输/协议异常 → 物理管道不可信」
    （`PtpCamera.kt:399-414`）；PTP/IP 是「任一条 socket 错、帧长错、TID 错 → 两条都关」。
    相同点是「一旦不可信就整体重连」，不同点是 PTP/IP 没有「原地恢复」这个选项。
11. **`connect(usbManager, device)` 的形状是 USB 专属**（`PtpCamera.kt:427-439`）。
    PTP/IP 需要注入「连接工厂 + 地址/发现结果」，不能把 `UsbDevice` 当唯一入口。
12. **安全默认**：PTP/IP 无认证、无加密（Annex 5.3/5.4），GUID/名称可被伪造；
    在 Android 上还要处理「相机 AP 无互联网」的路由绑定。规范不提供任何租户/身份隔离，
    应用层不能把「连上了」当成「是用户那台相机」。

---

## 8. 独立事件通道与 `ObjectAdded`

### 8.1 规范怎么推

- PTP 1.0 §12 开篇：「Event support shall be mandatory.」（p.79）
- §12.1.2（p.79）明确「用独立逻辑连接做中断的传输 = 带外事件」，并说明好处：
  **不必为了插入事件而把长数据传输切碎**。PTP/IP 正是这种传输。
- DC-005 §2.2（p.6）：事件包与操作/数据包分开传输，「因为事件的异步性质」；
  事件连接承载 PTP Event 包与 PTP/IP 专用包（Init、Init_Fail、Cancel、Probe）。
- DC-005 §2.3.8（p.14–15）：Event 包最多 3 个参数；与具体事务无关时 TID = `0xFFFFFFFF`。
- 没有「主机请求事件」的操作：事件由响应方**主动**发，不需要 `GetEvent` 轮询。
  这与仓库 USB 侧依赖厂商 `EosGetEvent 0x9116` / `CheckEvent 0x90C7` 的拉模型相反
  （`VendorProfile.kt:66-139`）。

### 8.2 标准事件与参数（PTP 1.0 §12.5，p.81–86）

| 事件码 | 名称 | Parameter 1 | 对本应用的意义 |
|---|---|---|---|
| 0x4001 | CancelTransaction | 无 | PTP/IP 有自己的 Cancel 包，不用这个事件 |
| **0x4002** | **ObjectAdded** | **ObjectHandle** | **新对象；一个对象一个事件** |
| 0x4003 | ObjectRemoved | ObjectHandle | 相机侧删除；同步簿记要清理 |
| 0x4004 | StoreAdded | StorageID（多逻辑存储时为 0） | 需要重新 `GetStorageIDs` |
| 0x4005 | StoreRemoved | StorageID | 该存储的句柄全部失效 |
| 0x4006 | DevicePropChanged | DevicePropCode | 本应用不读属性 |
| 0x4007 | ObjectInfoChanged | ObjectHandle | 可重新 `GetObjectInfo` |
| 0x4008 | DeviceInfoChanged | 无 | 能力变化；重读 DeviceInfo |
| 0x4009 | RequestObjectTransfer | ObjectHandle | 推送模式；可触发一次 GetObject |
| 0x400A | StoreFull | StorageID | 存储满 |
| 0x400B | DeviceReset | 无 | 多会话时广播；收到即准备关闭 |
| 0x400C | StorageInfoChanged | StorageID | 容量变化 |
| 0x400D | CaptureComplete | TransactionID | 一次 `InitiateCapture` 结束，之后不会再有 0x4002 |
| **0x400E** | **UnreportedStatus** | 无 | **可能漏事件；主机必须自行重同步** |

`ObjectAdded` 的原文（§12.5.2 p.82）：「A new data object was added to the device. The new handle
assigned by the device to the new object should be passed in the Parameter1 field … If more than one
object was added, each new object should generate a separate ObjectAdded event.」
即：不会有一个「批量」事件，客户端要按 handle 逐个入队。

### 8.3 Probe 的通道与触发时机（§2.3.13–2.3.14，p.16–17）

- **通道：Event TCP 连接**（明文写了 "it is sent on the Event TCP connection"）。
- **格式**：只有 8 字节头，无载荷。
- **谁发**：发起方与响应方都可以。
  - 发起方 → 响应方：**推荐只在 PTP 事务进行中**使用（例如对大容量存储执行格式化，
    响应可能很久），用来确认响应方还活着。
  - 响应方 → 发起方：**推荐只在「已有若干活动会话，又收到新会话请求」时**使用，
    用来确认旧连接是否还活着。
- **响应**：收到必须**立即**回 `Probe_Response`；没收到 Request 不得主动发 Response。
- **超时**：建议 10 s；超时则关闭该会话。
- **不是心跳**：规范明确说「should be used with utmost care in order to avoid overloading of
  the LAN」，没有周期性要求。TCP KeepAlive 才是空闲期的存活机制（§2.2.3.2）。

### 8.4 与 `CameraSyncEngine` 的衔接

现状（`CameraSyncEngine.kt`）：

- `run()` 先建基线（`establishBaseline`，46-95），再按
  `chooseTriggerChannel(profile.eventChannelOperation, info.operationsSupported)` 二选一
  （97-104）。
- 事件路径是一个 `while` 循环：`camera.pollEvents(channel)` → `dispatch(events)` →
  `delay(nextEventPollDelay(...))`，失败 3 次切列表轮询（108-177）。
- 列表轮询是固定 2 s 的 `reconcile()`（254-274）。
- `dispatch()` 已经把「新句柄」与「可能漏事件」抽象成 `CameraEvent.newObjectHandle` /
  `reconcileRequested`（185-230），并有 `EventRetryQueue` 处理「事件到了但文件还没写完」（232-250）。

PTP/IP 接入后应保持这四件事不变，只换「事件从哪里来」：

1. **触发通道判定**：PTP/IP 传输在握手成功后就拥有事件通道，与 `DeviceInfo` 的厂商 opcode
   无关；`chooseTriggerChannel` 需要接受「传输能力」而不是「厂商操作码」。
2. **拉 → 推**：`poll()` 换成「事件 socket 的读循环 + `Flow<CameraEvent>`」。
   事件到达即 `dispatch`，不需要 200 ms/3 s 的轮询节奏；`EVENT_POLL_*` 常量在 PTP/IP 上只剩
   「事件读取失败的退避」意义。
3. **断链 ≠ 降级**：事件 socket EOF/读错 → 关闭两条连接 → 重建 → 重新 `OpenSession` →
   重新基线。不要进入 `runPollLoop`（那会在一条已半关闭的命令连接上继续发请求）。
4. **事件不保证 `ObjectAdded`**：连接时的 `establishBaseline` + `reconcile` 必须保留；
   若相机不发 0x4002（PTP 只强制主机触发拍摄的场景），仍要有低频安全轮询或至少
   「重连即对账」。`UnreportedStatus`（0x400E）应映射到 `reconcileRequested=true`，
   现有 `dispatch()` 已经这么做了（`CameraSyncEngine.kt:217-228`）。

另外两个衔接细节：

- **事件与传输并发**：`ObjectAdded` 可能在一次 `GetObject` 数据阶段中间到达。事件 reader 必须
  独立于命令互斥锁；`dispatch` 里的 `importObject` 会发新命令，必须等当前事务结束（现有
  `camera.locked` 天然串行，但事件读取不能也放在锁里）。
- **`Probe_Request` 的处理**：事件 reader 收到 0x000D 必须立即在事件 socket 回 0x000E，
  即使此时命令通道正忙；这也要求事件 reader 独立。

---

## 9. 净室实现与许可

ADR 0002（`docs/adr/0002-ptp-layer-rewrite.md`）要求「按规范重写、MIT、不继承旧类体系」。
PTP/IP 这一层的合规边界如下：

**可以作为规范事实使用的（不构成表达）**

- 包类型编号、字段顺序/宽度、DataPhaseInfo 取值、Fail Reason、端口号、事件码与参数语义、
  超时建议。这些是协议常量与接口事实，ADR 0002 已明确「协议常量是规范事实，不构成表达」。
- 规范正文的**短引文**（用于注释/文档），需注明来源与条款；不要整段复制。

**只能作事实核对、不能作为实现模板的**

- libgphoto2（LGPL-2.1）：它的 `ptpip.c`/`ptp.h` 可以确认「生态里实际怎么写」（例如
  Start 固定 20 字节、名称按 UCS-2 LE、响应参数偏移 14），但**不要**照抄函数结构、注释、
  错误处理流程或命名。若要把净室主张做到最强，事实核对也应优先用规范 + MIT 实现。
- `malc0mn/ptp-ip`（MIT）：可以读，但仍建议只提取常量与行为结论；不要复制代码块。
- gPhoto 的逆向文档属于二手，只能用来发现「规范没写但生态这么做」的线索，不能当规范依据。

**本次调研没有做**：没有复制任何 GPL/LGPL 代码；所有表由规范图表重排并逐项核算偏移；
仓库内没有新增源码。

---

## 10. 构建 JVM 本地伪造 PTP/IP Responder 的最小交互清单

目标：不接真相机，把「客户端线协议 + 状态机 + 错误恢复」全部测在 JVM 上。
建议形态：`ServerSocket(0)` 起在 loopback，暴露实际端口；测试侧实现一个
`PtpIpTransport`（客户端），Responder 负责脚本化应答并记录收到的每个包。

### 10.1 结构

```
FakePtpIpResponder (Closeable)
├── ServerSocket(0)                     // 命令连接 + 事件连接都 accept
├── acceptCommand() / acceptEvent()     // 严格按 §3.2 的顺序
├── Scenario                            // 每个 opcode 的应答脚本
├── recordedPackets: List<Recorded>     // 原始字节 + 解析结果 + 到达通道
└── assertions: 长度/类型/偏移/TID/DPI
```

最小状态：`WAIT_INIT_CMD → WAIT_INIT_EVT → READY`；每个连接一个 reader 线程（或协程）；
命令连接串行处理事务，事件连接只写事件/Probe。

### 10.2 必测交互

| # | 交互 | 客户端应表现出的行为 | 规范依据 |
|---|---|---|---|
| H1 | 先 accept 命令连接，收到 `Init_Command_Request` 后才 accept 事件连接 | 严格两步；不在事件握手前发操作 | §2.2.3.1 |
| H2 | `Init_Command_Ack` 带 ConnectionNumber | 原样回送到 `Init_Event_Request`；不把它当 SessionID | §2.3.2/§2.3.3、§1.6.3 |
| H3 | 命令连接回 `Init_Fail(1/2/3)` | 关闭命令连接；不再发包 | §2.3.5 |
| H4 | 事件连接回 `Init_Fail` | 同时关闭命令连接 | §2.2.3.1 第 8 条 |
| H5 | 握手拖延 > 30 s | 客户端放弃并重试 | §2.2.3.1 |
| H6 | 名称边界：空名（单 NUL）、39 字符（合法上限）、40 字符（超限）、非 ASCII（如「相机」） | 编码为 UTF-16LE、NUL 结尾、≤40 码元；解析不依赖固定长度 | §2.3.1 |
| H7 | 版本字段 `00 00 01 00` | 解析为 1.0（major 在高 16 位） | §3 |
| O1 | `GetDeviceInfo`（TID 0，会话未开） | 回 Start/Data/End/Response；客户端接受 Data-In | §1.6.2、§2.3.6 |
| O2 | `OpenSession`（TID 0，param1=1） | 回 OK；之后 TID 从 1 递增 | §9.3.1（PTP） |
| O3 | `SessionAlreadyOpen` | 走 `CloseSession` → 重开（现有策略） | 仓库 `PtpSession.kt:45-59,142-158` |
| O4 | 无数据操作（`DeleteObject`） | 直接 Response，无 Start | §2.3.6 |
| O5 | Data-In：3 个 Data 包 + End 带尾字节 | 按包型读取；不按总长提前结束 | §2.3.9–11 |
| O6 | Data-In 被拒绝（直接 Response） | 客户端不挂起等 Start | §2.3.6/§2.3.7 |
| O7 | Data-Out：客户端发 Start/Data/End | 包顺序、TID、TotalLength 正确 | §2.3.6 Note |
| O8 | 零长度 Data-Out 的两种写法 | 两种都能完成事务 | §2.3.6 Note |
| O9 | `TotalDataLength=0xFFFFFFFFFFFFFFFF` | 读到 End 为止；不预分配 | §2.3.9 |
| O10 | Data 包 TID 错误 | 客户端断链，不继续解析 | §2.3.10 |
| C1 | 两端都收到 `Cancel` | 回 0x201F；忽略第二份；不再发该 TID 的数据 | §2.7.1、§5.6 |
| C2 | Cancel 时数据仍在发 | 客户端停止读取/丢弃；不把残留当新响应 | §2.7.1.1 |
| C3 | 响应方提前回错误（Data-Out 未收完） | 客户端停止发送并丢弃剩余 | §2.7.2.1、§5.6.2 |
| E1 | 传输中途推 `ObjectAdded` | 事件在独立通道被立刻读出；不阻塞命令 | §2.3.8、PTP §12.5.2 |
| E2 | 事件 TID = `0xFFFFFFFF`，以及 0 的容错变体 | 都能解析；不因 TID 拒绝事件 | PTP §12.2 |
| E3 | `UnreportedStatus` | 映射为 `reconcileRequested`，触发一次对账 | PTP §12.5.14、仓库 `dispatch()` |
| E4 | 事件 socket 直接关闭 | 客户端关命令 socket；**不**进入列表轮询 | §2.2.3.3 |
| P1 | 数据阶段中收到 `Probe_Request` | 立即回 `Probe_Response`（8 字节） | §2.3.13/14 |
| P2 | 10 s 内不回 Probe | 客户端关闭会话 | §2.3.13 |
| F1 | 把包头拆成 3+5 字节两次 write；把两个包合进一次 write | 客户端按 `Length` 正确组帧 | §2.3 |
| F2 | 参数从 14/18 开始（非 4 字节对齐） | 按字节偏移解析，不用 IntArray 直接映射 | §4.4 |
| F3 | `Length` 少 1 / 多 1 / 小于头 | 客户端报协议错并断链，不猜测 | §2.3 |
| S1 | 两个 `Init_Command_Request` | 分配不同 ConnectionNumber；会话互不影响 | §2.3.2、白皮书 §5.3 |
| S2 | 命令 socket 关闭后重连 | 新连接 `OpenSession` 不再 `SessionAlreadyOpen`（旧会话随连接消失） | §1.6.2 |
| T1 | 长操作期间长时间无字节 | 客户端发 Probe；超时后断链 | §2.3.13 |

### 10.3 建议但非最小

- 认证/绑定（`FAIL_REJECTED_INITIATOR`）的完整流程：规范只说「响应方可实现」，没有协议细节。
- 多会话并发（两条命令连接 + 两条事件连接）与 `DeviceBusy` 拒绝。
- TCP KeepAlive / Nagle 的实测（loopback 上不可观测，需抓包）。
- 真实厂商偏差（Canon EOS / Nikon / Sony 的私有握手）——不在 PTP/IP 规范内，需真机。

### 10.4 与现有测试缝的对接

- 现有 `FakeStillImageDevice`（`app/src/test/.../ptp/transport/FakeStillImageDevice.kt`）
  实现的是 `PtpTransport`，其 12 字节容器/ZLP/reset 语义与 PTP/IP 不兼容；**不能直接复用**。
- 需要新建 `PtpIpTransport`（客户端）+ `FakePtpIpResponder`（服务端）；测试放在
  `app/src/test/.../ptp/ip/` 下，纯 JVM（`ServerSocket`、`Socket`、`SO_TIMEOUT`）。
- 断言应覆盖「原始字节」而不只是「解析后的对象」：至少对 `Init_Command_Request`、
  `Operation_Request`（DPI 偏移 8）、`Start_Data`（u64 偏移 12）、`Cancel`（0x0B）、
  `Event`（0x4002，TID `0xFFFFFFFF`）各留一组 golden bytes。

---

## 11. 不确定项与需要真机验证的点

1. **零长度 Data-In**：规范没有规定。`Start(0)+End(0)` 与「直接 Response」都可能；
   客户端应容忍两者，伪造 Responder 应可配置。置信度：低（规范沉默）。
2. **事件是否可在 `OpenSession` 之前推送**：事件连接先于 PTP 会话建立，规范没有把事件
   与 `OpenSession` 绑定（PTP 的 SessionID 在 PTP/IP 里被丢弃）。实践上客户端必须在
   `Init_Event_Ack` 后就启动 reader。置信度：中（推断）。
3. **Connection Number 不匹配**时响应方的行为：规范只说「SHOULD 用它关联」，没有规定
   拒绝方式（`Init_Fail` 还是直接关）。置信度：低。
4. **`DataPhaseInfo=Unknown` 的数值**：DC-005 写 `0x00000000`；`malc0mn/ptp-ip` 的
   `DP_Unknown` 写 `0x00000003`。没有第二份规范佐证，且标准操作禁用 0，所以**永远不要发**。
   置信度：中（分歧已记录，不影响实现）。
5. **分片大小/策略**：规范只说 MAY，未规定 MTU、最大包、是否按 64 KiB 对齐。
   客户端不得假设任何固定大小。置信度：高（规范确实没写）。
6. **真实相机是否实现 Probe**：libgphoto2 从不发 Probe；没有第一方证据表明主流机型支持。
   它只是「可用」而不是「必用」。置信度：中。
7. **厂商私有偏差**：`malc0mn/ptp-ip` 的 README 明确说 Fuji X-T1「takes lots of bits and
   pieces from the standard but extends and drops just as much」；Canon/Nikon 的 Wi-Fi
   PTP/IP 细节没有公开第一方文档。本次调研不覆盖。置信度：低（无一手来源）。
8. **ISO 15740:2013 正文**：付费，未逐页核对；只能确认它把 DC-005 列为参考文献、
   且没有把 PTP/IP 并入正文。若未来要做 PTP 1.11 的高级特性（如 streaming），需要另购标准。
9. **真实机型抓包**：本次所有字节布局来自规范 + 两个客户端实现，没有真实相机抓包。
   `ObjectAdded` 在「机身本地拍摄」时是否真的推送，仍与仓库既有调研的结论一致：
   不保证，需真机抽样。
10. **CIPA 最终标准的获取**：`download_e.html?CIPA_DC-005-2005` 需要接受免责声明并 POST；
    直接静态路径 404。本文记录了 PDF 的页数/字节数/SHA-256，便于复现。
11. **FriendlyName 的「Unicode」具体编码**：规范只写 "Unicode string"，没有点名 UTF-16；
    结合 §2.3「所有多字节值小端」推出 UTF-16LE，libgphoto2 也按 UCS-2 LE 处理，未发现反例。
    若遇到只发 UTF-16BE 的机型，名称会乱码，但不影响包长度（码元数相同）。置信度：中高。

---

## 12. 引用清单

### 规范（第一方，承载结论）

1. CIPA DC-005-2005，《"Picture Transfer Protocol" over TCP/IP networks (PTP-IP)》，2005-11-08，
   30 页。引用：§1.6.3（p.2）、§1.6.4–1.6.5（p.2–3）、§1.7（p.3）、§2.2–2.2.3（p.5–7）、
   §2.2.3.1（p.6–8）、§2.3（p.8–9）、§2.3.1（p.9–10）、§2.3.2（p.10）、§2.3.3（p.10）、
   §2.3.4–2.3.5（p.11）、§2.3.6（p.12–13）、§2.3.7（p.13–14）、§2.3.8（p.14–15）、
   §2.3.9（p.15）、§2.3.10（p.15–16）、§2.3.11–2.3.13（p.16）、§2.3.14（p.17）、
   §2.4–2.6（p.17）、§2.7（p.18）、§3–§4（p.19）、Annex 5.2（p.20）、Annex 5.3–5.4（p.21）、
   §5.6（p.22–24）。
   <https://www.cipa.jp/std/documents/download_e.html?CIPA_DC-005-2005>
   （PDF 352,175 B，SHA-256 `75e1a2b748bbe7578907e7fe25ba2276223664ed1ee9ecb38f6fe40577331966`）
2. CIPA DC-X005-2005（草案），2005-07-28，28 页。仅用于对照「隐藏值」与章节结构：
   §2.3（p.9–17）、§2.3.11–2.3.14（p.16–17）。
   <https://www.cipa.jp/std/documents/e/DC-X005.pdf>
   （768,970 B，SHA-256 `224989c89b25f463c8eee29747f687d3ba81a8ed2e2cfdfbb4f3ab48af32b921`）
3. CIPA，《White Paper of CIPA DC-005-2005》，2005-11-08。引用：§5.3–5.4（双连接、7 步握手、
   多会话）。
   <https://www.cipa.jp/std/documents/e/CIPA_DC-005_Whitepaper_ENG.pdf>
4. PIMA 15740:2000，《Picture Transfer Protocol (PTP) for Digital Still Photography Devices》，
   2000-07-05。引用：Clause 7（p.31）、§9.3.1（p.38–39）、§9.3.2（p.39）、§9.3.3（p.40）、
   §9.3.4（p.40–41）、§11.2（p.71–72）、§12/§12.1.2/§12.2（p.79–80）、§12.5.2（p.82）、
   §12.5.4–12.5.14（p.82–86）、Annex D.4（p.133–134）。
   <https://staroceans.org/documents/pima15740-2000.pdf>
5. USB-IF，《Universal Serial Bus Still Image Capture Device Definition》rev 1.0，2000-07-11。
   引用：§5.2.1 Cancel Request、§5.2.3 Device Reset、§7.2.1.1（取消与状态轮询）。
   <https://staroceans.org/documents/usb_still_img10.pdf>
6. IANA，《Service Name and Transport Protocol Port Number Registry》，相邻两条条目
   `ptp / 15740 / tcp` 与 `ptp / 15740 / udp` / Picture Transfer Protocol /
   [Petronel Bigioi] / 2004-11 / `Defined TXT keys: guid=<Device guid>`。
   <https://www.iana.org/assignments/service-names-port-numbers/service-names-port-numbers.csv>
7. IS&T，《Picture Transfer Protocol (PTP)》标准页（列出 USB 与 TCP/IP 两条传输实现）。
   <https://imaging.org/IST/ist/standards/PTP_Standards.aspx>
8. CIPA 标准列表（DC-005-2005 的发布/确认日期与白皮书入口）。
   <https://www.cipa.jp/e/std/std-sec.html>

### 规范谱系（旁证）

9. ISO 15740:2013 目录/参考文献预览（第 14 条引用 CIPA DC-005-2005）。
   <https://jis.eomec.com/iso/iso-15740_2013-37/page/6>（二手镜像，仅用于确认引用关系）

### 实现（仅交叉验证；未抄代码）

10. libgphoto2 `master`（LGPL-2.1）：
    `camlibs/ptp2/ptp.h:167-180`（包类型 1–14，11=Cancel、12=End Data、13=Ping、14=Pong）、
    `camlibs/ptp2/ptpip.c`（`ptpip_cmd_dataphase/code/transid/param*` 偏移、名称 UCS-2 LE、
    Start 固定 20 字节、响应/事件偏移、`ptp_ptpip_check_event` 的拉取方式）。
    <https://github.com/gphoto/libgphoto2>
11. `malc0mn/ptp-ip`（MIT）：`ip/packets.go`（PacketType/DataPhase/FailReason 常量；
    注意其 `DP_Unknown=3` 与规范不一致，见 §11）。
    <https://github.com/malc0mn/ptp-ip>
12. libpict `ptp.h`（旁证 0x000B/0x000C/0x000D/0x000E 与 15740 端口）。
    <http://danielc.dev/libpict/ptp_8h_source.html>

### 二手（仅作旁证，不承载结论）

13. gPhoto，《PTP/IP documentation》（逆向文档：11=Cancel、12=End Data、GUID 常取 MAC、
    早期机型列表）。<http://gphoto.sourceforge.net/doc/ptpip.php>
14. `OpenZCine`《PTP-IP packet》（包类型表只列 1–5，不完整，仅用于说明二手资料常缺项）。
    <https://opencapture.org/openzcine/docs/protocol/ptpip-packet/>
15. 仓库既有调研：`docs/research/2026-11-16-generic-ptp-event-channel.md`
    （USB 事件端点的强制性与「ObjectAdded 不保证」的结论）。
16. 仓库 ADR：`docs/adr/0002-ptp-layer-rewrite.md`（MIT 净室、协议常量是事实）。
