# 标准 PTP/IP（CIPA DC-X005）双通道线协议与异步事件机制事实调研

Type: research
Status: resolved

## Question

1. 标准 PTP/IP（CIPA DC-X005-2005 / ISO 15740 Annex）双 TCP 通道（Command/Data + Event，默认端口 15740）的完整握手流程（`Init_Command_Request/Ack`、`Init_Event_Request/Ack`）、全部包类型（`0x0001..0x000D`）帧布局（含 `DataPhaseInfo`、64-bit `TotalDataLength`、`Start_Data`/`Data`/`End_Data` 分片、`Cancel`、`Probe_Request/Response`、`Event`）与字节序细节是什么？
2. 与 PhotoSync 现有 USB PTP 栈（`PtpTransport.kt`、`PtpContainer.kt`、`PtpSession.kt`）相比，线格式、事务状态机与错误恢复机制有哪些根本差异（无 USB 12 字节容器头、无 ZLP、无 `ResetDevice`/`ClearHalt`、双 Socket 并发读 Event 通道、大对象 64-bit 长度与取消语义）？
3. PTP/IP 的独立 Event Channel 在标准规范中如何推送 `ObjectAdded`（`0x4002`）与其他事件，和现有 `CameraSyncEngine.kt` 的事件轮询/列表轮询双路径如何衔接？
4. 遵循 MIT 净室实现原则（`ADR 0002`），有哪些公开一手规范文档可作依据？构建 JVM 本地伪造 PTP/IP Responder（用于无真机单测）需要覆盖哪些最小协议交互？

## Answer

[`docs/research/2026-11-29-ptpip-wire-protocol-and-event-channel.md`](../../../docs/research/2026-11-29-ptpip-wire-protocol-and-event-channel.md)

### 1. 规范谱系、握手与 14 种包型

- **口径先纠正**：PTP/IP 的唯一正式标准是 **CIPA DC-005-2005**（2005-11-08，30 页，352,175 B，SHA-256 `75e1a2b7…331966`），不是 ISO 15740 的 Annex——ISO 15740 正文没有 PTP/IP 章节，只在参考文献里列 DC-005。公开可下载的 `DC-X005-2005`（2005-07-28，28 页）是**征求意见草案**，其包类型表与 `DataPhaseInfo` 数值全部写成 `0x0000NNNN*` 隐藏值，封面写明「不得据此设计产品」，**不能作为实现依据**。
- **双通道与角色**：Initiator 是 TCP 客户端，Responder 在 **TCP 15740** 监听（UDP 15740 只是 IANA 发现注册项，TXT 键 `guid`）。一个 PTP/IP 连接 = 一对 TCP 连接（Command/Data + Event）；PTP/IP 包内**不携带 SessionID**，连接对本身就是会话身份。
- **7 步握手（§2.2.3.1，p.6–8）**：连命令连接 → `Init_Command_Request`（GUID 16 B + FriendlyName UTF-16LE ≤40 码元 + 版本 4 B）→ `Init_Command_Ack`（ConnectionNumber 4 B + Responder GUID/名称/版本）或 `Init_Fail` → **收到 Ack 后**才连事件连接 → `Init_Event_Request` 原样回送 ConnectionNumber → `Init_Event_Ack` → 连接建立。建议总预算 **30 s**；**事件连接失败/握手失败必须关闭命令连接**，不得退化成单连接。版本字段是 `(major<<16)|minor`，小端下 `00 00 01 00` 即 1.0，按结构体直读会得到 major=0 的经典陷阱。
- **包型是 14 种 `0x0001`–`0x000E`**（工单原文的 `0x0001..0x000D` 少一种）。最容易踩的编号坑：**`0x000B = Cancel`、`0x000C = End_Data`**，而规范正文章节顺序恰是 §2.3.11 End Data、§2.3.12 Cancel，按章节号推数值会把两者写反；两份独立客户端实现（libgphoto2、ptp-ip）的常量表均与数值表一致。
- **帧布局**：头是 **8 字节** `Length(u32，含头) + PacketType(u32)`，全多字节**小端**，无对齐填充、无校验和。由此的参数偏移错位：**Operation Request 参数起于 18**（8+4 DPI+2 opcode+4 TID），**Operation Response / Event 参数起于 14**，都**不是 4 字节对齐**，不能用 `IntArray`/`asIntBuffer` 直接映射。
- **`DataPhaseInfo` 是发起方声明而非观测**：`1` = No Data or Data In（我不发数据，但**不保证**响应方发；`GetObject` 也填 1，响应方可以只回错误 Response）、`2` = Data Out（本包后必须紧跟 `Start_Data`）、`0` = Unknown（标准操作**禁用**）。
- **数据阶段**：Data-In = `Start_Data`（固定 20 B：TID 4 B + **`TotalDataLength` u64**，`0xFFFFFFFFFFFFFFFF` 表示未知）+ 0..n 个 `Data` + **恰好一个** `End_Data`（可携带最后一段尾字节）+ `Operation_Response`；Data-Out 由发起方发 Start/Data/End；零长度 Data-Out 有「DPI=1 跳过」与「DPI=2 + Start(0)+End(0)」两种合法写法；Data-In 零长度规范未规定。
- **Cancel 与 Probe**：`Cancel`（0x000B，12 B，TID 在偏移 8）**必须在两条连接上都发**，响应方回 `0x201F Transaction Cancelled` 并丢弃该 TID 剩余数据；响应方发起取消则只回错误码不发 Cancel。`Probe_Request/Response`（0x000D/0x000E，各 8 B 无载荷）**只在 Event 连接**上发，仅在长事务或「已有会话又来新会话」时触发，响应预算 **10 s**，**不是周期心跳**——空闲存活由 TCP KeepAlive 负责，规范要求开 KeepAlive、关 Nagle。
- **错误恢复退化**：没有 ZLP、没有 `ResetDevice`(0x66)、没有 `ClearHalt`、没有 `Get_Device_Status`。TCP 是字节流，包边界只由 `Length` 定义；一旦读错长度，边界永久丢失，唯一恢复是 **Cancel + 关闭两条连接 + 重新握手**。传输层明文、无认证（Annex 5.3/5.4 明确认证与加密不属于 PTP/IP）。

### 2. 与现有 USB PTP 栈的根本差异（归纳为 6 组仓库级硬约束）

| 维度 | 现有 USB 实现 | 标准 PTP/IP |
|---|---|---|
| 帧 | 12 B 头 `Length/Type(u16)/Code(u16)/TID`（`PtpContainer.kt:11-29`） | 8 B 头 `Length/Type(u32)`，code/TID 在载荷内且偏移随包型变 |
| 包种类 | 4 种容器（Command/Data/Response/Event） | 14 种包（握手 5 + 操作 2 + 事件 1 + 数据 3 + Cancel + Probe 2） |
| 方向 | 由容器存在与 opcode 语义推断 | 必须先在请求里声明 `DataPhaseInfo` |
| 数据结束 | 短包 / ZLP（PIMA Annex D） | `End_Data` 包，且可携带尾字节 |
| 大对象 | 32 位长度、单容器（`PtpTransport.kt:29-30`） | u64 总长、可为未知、任意分片 |
| 错误恢复 | `ResetDevice` + `ClearHalt` + `Get_Device_Status` + drain（`PtpUsbRecovery.kt:21-60`） | 无带内重同步，只能整体重连 |

报告 §7.2 逐条对照仓库代码后，可收敛为 6 组必须遵守的约束：

1. **容器解析器不可复用**：`PtpContainer`/`PtpContainerHeader`/`PtpResponsePacket` 把 12 B 头、`Type(u16)+Code(u16)`、参数从 12 开始写死，PTP/IP 需要独立的 `PtpIpPacket` 编解码；可共享的只有 `PtpOp`/`PtpStatus`/`PtpEvent` 常量与数据集解析。
2. **`PtpTransport` 接口形状不够**：需要 `sendOperation(opcode, tid, params, dataPhase)`、`readPacket()`（返回带类型的包）、`startDataOut/writeData/endData`、双连接 `cancel(tid)`、事件侧 `readEvent/sendProbe`。`resetDevice()`/`cancelAndResetDevice()` 是 USB 类请求编排，**不能留在共享抽象**，共享层只暴露 `abort()`（关连接）。
3. **`PtpSession` 必须显式建模方向**：需要「操作 → `DataPhase`」表；Data-In 读 `Start_Data` 的 u64 总长（而非 `header.length-12`）；允许「请求被拒 → 直接 Response」的短路径；`PtpBody.remaining: Int` 不足（`PtpTransport.kt:61`），类型上应为 `Long` 或边界显式截断校验。
4. **事件读取必须离开相机互斥锁**：`pollEvents()` 现在在 `camera.locked { }` 内（`PtpCamera.kt:293-295`），PTP/IP 的事件 socket 是长阻塞独立流，放进锁里会让一次 `read` 阻塞所有命令；改成独立 reader + `Flow`/`Channel`。`CameraEventChannel.poll()` 的拉模型（`CameraEventChannel.kt:34-43`）需换成推送型接口或泛化为 `Flow<CameraEvent>`，厂商轮询降级为适配器。
5. **触发通道判据改为传输能力**：`chooseTriggerChannel(eventOperation, operationsSupported)`（`SyncPolicy.kt:21-27`）在 PTP/IP 上失效——事件能力是**传输属性**，不是 `DeviceInfo.OperationsSupported` 里的厂商 opcode。
6. **禁止「事件失败 → 列表轮询」降级**：`CameraSyncEngine.kt:132-157` 的「连续失败 3 次切列表轮询」在 PTP/IP 上违反规范（事件 socket 断 = 整条连接断），继续在命令 socket 上轮询会读到半关闭的流；应改为**断链 → 重建 → 重新握手 → 重新基线**。另：`connect(usbManager, device)` 形状是 USB 专属（`PtpCamera.kt:427-439`），需注入「连接工厂 + 地址/发现结果」。

### 3. Event Channel 与 `CameraSyncEngine` 的衔接

- **带外推送，无 ACK**：`Event`（0x0008，最长 26 B）在事件连接上异步到达，由响应方主动发，不存在 `GetEvent` 轮询；参数最多 3 个，与具体事务无关时 TID **必须**为 `0xFFFFFFFF`。`ObjectAdded`（0x4002）参数 1 = ObjectHandle，**一个对象一个事件**，不会批量。`UnreportedStatus`（0x400E）表示可能漏事件，主机必须自行重同步。
- **断链语义是硬约束**：事件连接 EOF/读错 = 整条 PTP/IP 断（§2.2.3.3、§2.5），必须关命令连接；**不能**降级为列表轮询。正确链路：关两连接 → 重建 → 重新 `OpenSession` → 重新 `establishBaseline`。
- **但 `ObjectAdded` 不被保证**：PTP 1.0 只对主机发起的 `InitiateCapture` 强制逐对象发 0x4002，机身本地拍摄没有逐字条款；因此连接时的基线 reconcile 与低频安全轮询必须保留（与 `docs/research/2026-11-16-generic-ptp-event-channel.md` 结论一致）。
- **并发细节**：`ObjectAdded` 可能落在一次 `GetObject` 数据阶段中间，事件 reader 必须独立于命令互斥锁；`dispatch()` 里的导入会发新命令，须等当前事务结束（现有 `camera.locked` 天然串行，但事件读取不能也在锁内）。事件 reader 收到 `Probe_Request` 必须**立即**在事件 socket 回 `Probe_Response`（即使命令通道忙）。
- **可保留不动的部分**：`dispatch()` 已把「新句柄」与「可能漏事件」抽象成 `newObjectHandle` / `reconcileRequested`（`CameraSyncEngine.kt:185-230`），并有 `EventRetryQueue`；`UnreportedStatus` 映射 `reconcileRequested=true` 即可复用，`EVENT_POLL_*` 常量在 PTP/IP 上只剩「事件读取失败退避」的意义。

### 4. MIT 净室依据与 JVM 伪造 Responder 的最小边界

- **可承载结论的一手材料**：CIPA **DC-005-2005**（唯一规范依据）、DC-005 白皮书（双连接/7 步握手的官方旁证）、**PIMA 15740:2000**（事务、响应码、事件语义）、USB SIC 1.0（仅用于对照 USB 侧差异）、IANA 端口注册表。ISO 15740:2013 付费未逐页核对，只用于确认谱系。
- **只能作事实交叉验证、不能当实现模板**：libgphoto2（**LGPL-2.1**，只核对常量/偏移/名称编码）、`malc0mn/ptp-ip`（**MIT**，其 `DP_Unknown=3` 与规范 `0` 不一致）、libpict（二手）。gPhoto 的 PTP/IP 逆向文档属二手，只能用于发现「规范没写但生态这么做」的线索。协议常量（包号、偏移、DPI、FailReason、事件码、端口）是规范事实，不构成表达。
- **JVM Responder 形态**：`ServerSocket(0)` 起在 loopback，暴露实际端口；状态 `WAIT_INIT_CMD → WAIT_INIT_EVT → READY`；命令连接串行处理事务，事件连接只写事件/Probe；记录每个包的原始字节 + 解析结果 + 到达通道，断言覆盖长度/类型/偏移/TID/DPI。
- **§10.2 列 32 条最小必测交互**（8 组）：H1–H7 握手顺序/Ack 回送/`Init_Fail` 双侧/30 s 超时/名称与版本边界；O1–O10 `GetDeviceInfo`(TID 0)、`OpenSession`、`SessionAlreadyOpen` 重开、无数据操作、多 Data 包 + End 尾字节、Data-In 被拒、Data-Out、零长度 Data-Out 两写法、未知总长、TID 错→断链；C1–C3 双连接 Cancel/取消中仍在发数据/响应方提前回错；E1–E4 传输中途 `ObjectAdded`、事件 TID `0xFFFFFFFF`、`UnreportedStatus` → 对账、事件 socket 关闭后**不进列表轮询**；P1–P2 Probe 立即应答与 10 s 超时；F1–F3 拆包/合包组帧、14/18 非对齐偏移、`Length` 少1/多1/小于头；S1–S2 双 `Init_Command_Request` 分配不同 ConnectionNumber、命令 socket 重连后会话随连接消失；T1 长操作无字节时发 Probe 并超时断链。
- **golden bytes 必留**：`Init_Command_Request`、`Operation_Request`（DPI 在偏移 8）、`Start_Data`（u64 在偏移 12）、`Cancel`（0x0B）、`Event`（0x4002，TID `0xFFFFFFFF`）。现有 `FakeStillImageDevice` 实现的是 12 B 容器/ZLP/reset 语义，**不能复用**；新建 `PtpIpTransport` + `FakePtpIpResponder`，放在 `app/src/test/.../ptp/ip/`，纯 JVM。

**仍存不确定（横跨四问，需真机或规范补证）**：

- Data-In 零长度编码（规范沉默，客户端应容忍 `Start(0)+End(0)` 与「直接 Response」两种）；事件是否可在 `OpenSession` 之前推送；ConnectionNumber 不匹配时响应方的规定行为。
- `DataPhaseInfo=Unknown` 的数值分歧（DC-005 写 `0`、ptp-ip 写 `3`），标准操作永远不发 0 即可回避。
- 分片大小/策略（规范只说 MAY，不得假设任何固定值）；真实相机是否实现 Probe（libgphoto2 从不下发）；本次未做真机抓包，`ObjectAdded` 在机身本地拍摄时是否推送仍需抽样。
- 厂商私有偏差（Canon/Nikon/Sony 的 Wi-Fi 细节不在 PTP/IP 规范内）；ISO 15740:2013 正文未逐页核对。
