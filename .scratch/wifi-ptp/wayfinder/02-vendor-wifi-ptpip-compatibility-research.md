# Canon / Nikon / Sony 真机 Wi-Fi PTP/IP 接入、发现与认证差异调研

Type: research
Status: resolved

## Question

1. **Canon**（EOS DSLR 如 6D/5D4/80D 与无反 EOS R/R5/R6/R6II/R8 等）、**Nikon**（D750/D850/Z6/Z6II/Z8/Zf 等）、**Sony**（旧款 A7III/A7RIII 与新款 A7IV/A7RV/FX3/ZV-E1 等）在机内开启 Wi-Fi PTP/IP（TCP 15740）的前置菜单模式分别是什么？哪些机型只开放 HTTP/CCAPI 或私有协议而不支持标准 PTP/IP？
2. 三大品牌在 Wi-Fi 下的发现协议（UPnP/SSDP 的 ST/URN 与 XML 描述、mDNS/DNS-SD 服务名、相机热点默认网关 IP）和 `Init_Command_Request` 的 GUID/FriendlyName 配对机制（是否需机身屏幕确认、GUID 持久化要求、重复连接与拒绝码）分别是什么？
3. **Sony 新机身（如 A7IV/A7RV/ZV-E1 等）Wi-Fi PC Remote 的认证/加密壁垒**具体是什么（TLS 加密、Access Authentication、配对码、或特定 SDIO over PTP/IP 握手），能否在不依赖闭源 SDK 的前提下以公开标准方式接入？
4. 在 Wi-Fi PTP/IP 连接上，三大品牌的厂商私有操作（Canon `0x9114/0x9115/0x9116`、Nikon `0x90C7`、Sony `0x9201/0x9202`）与标准 PTP/IP 异步 Event Channel 的真实表现如何？在没有 USB `vendorId` 时，应如何可靠识别 `VendorProfile`（如 `PtpDeviceInfo.manufacturer`、`vendorExtensionId` 或发现阶段元数据）？

## Answer

[`docs/research/2026-11-29-vendor-wifi-ptpip-compatibility.md`](../../../docs/research/2026-11-29-vendor-wifi-ptpip-compatibility.md)

### 1. 机型与模式的「分水岭」（Q1）

- **Canon 看菜单项，不看年份**：Wi-Fi 菜单里有 `Remote control (EOS Utility)`（新命名 `Connect to EOS Utility`）才暴露明文 PTP/IP + 15740。EOS 6D（2012）有，EOS R100（2023）也有；R5/R6/R6II/R8/R/RP/80D/5D4 等同代菜单均支持。
  - 无内置 Wi-Fi、需 WFT 附件才有该 lane：5D Mark III+WFT-E7、7D Mark II（WFT-E7/W-E1）、5DS/5DS R（W-E1）、1D X 系列（WFT-E6/8/9）、R5 C（WFT-R10）。
  - **没有 EOS Utility 模式**的 Wi-Fi 机型（PowerShot G5 X II / G7 X III / SX70 HS / V10 / ZOOM 等）只有 Camera Connect 的 Canon 私有服务或 **CCAPI（HTTP，默认 8080，部分机型需一次性 USB 激活）**；CCAPI 是**附加 lane**，不是 PTP/IP 的替代品。
- **Nikon 看有没有 `Connect to computer`**：Z9/Z8/Z6III/Z7II/Z6II/Z7/Z6/Z5/Zf/Z50/Z30/Zfc/ZR/D780/D6 的内置 Wi-Fi 可与电脑配对（mDNS `_ptp._tcp` + PIN）；**D850/D750/D500/D7200 的内置 Wi-Fi 不能配电脑**（PC 控制要 WT-7），但 SnapBridge/智能手机模式下**仍暴露 PTP/IP 传图**（gphoto `--port ptpip:` 实测）；D5300/D5500/D5600 等消费 DSLR 同样只在该模式提供 PTP/IP。
- **Sony 是三条 lane 而非「新款一律锁死」**：A. `Send to Computer`（A7 III/A7R III/A6400 等，**仅传图**，且首次必须用 USB 把主机 GUID 预注册进机身，窗口约 2 分钟）；B. `PC Remote` over Wi-Fi（A7R IV 及之后：A9 II/A7S III/A1/A7 IV/A7R V/A6700/FX3/FX30/ZV-E1/A7C II/A9 III/A1 II），**A7 III/A6400 不支持**；C. ScalarWebAPI（HTTP 64321/10000，此模式下 **15740 关闭**）。
- **负例清单**：Canon 无 Wi-Fi 老 DSLR（5D Mark II/1D Mark IV）只有 USB；Nikon 无 Wi-Fi 入门机（D3500 只有蓝牙）与部分 Coolpix；Sony ZV-1 等只支持 ScalarWebAPI；A7 III/A6400 的 PC Remote 只有 USB。

### 2. 发现协议与 GUID 配对（Q2）

- **Canon（SSDP 为主 + mDNS 双向）**：组播 `239.255.255.250:1900`；EOS Utility 模式公告 `urn:schemas-canon-com:service:ICPO-WFTEOSSystemService:1`（Camera Connect 模式为 `ICPO-SmartPhoneEOSSystemService:1`），`LOCATION: http://<camera-ip>:49152/upnp/CameraDevDesc.xml`，`SERVER: Camera OS/1.0 UPnP/1.0 Canon Device Discovery/1.0`。相机还会**反向**发 `M-SEARCH`(upnp:rootdevice) 找主机、查询 `_ptp-init._tcp.local`，并要求主机以**稳定 UUID** 回 UPnP 响应 + 描述 XML，否则「Add a Device」列表里不出现本机。
  - 配对：主机用 16 B GUID + FriendlyName 发 `Init_Command_Request`，**机身屏幕按 OK** 确认；相机以 GUID 为键保存 connection setting（6D 最多 3 个），FriendlyName 只显示、不参与校验；同一 GUID 之后自动重连。未配对 GUID → `Init_Fail` **reason 1**（EOS 80D 实测，2019 gphoto-devel 推翻了 2013 年「无条件成功」的说法）。同一时间只允许一个 PTP/IP 客户端。
  - 热点 IP 常见 `192.168.1.2`（也见 `192.168.1.10`、`192.168.1.1` 个例）——**不要硬编码**，优先取 SSDP `LOCATION`。
- **Nikon（mDNS + PIN）**：TCP 15740 + UDP 5353（官方防火墙说明逐字写明）；现代 Z 机身服务类型 **`_ptp._tcp`**，实例名 `ZR_<serial>`，TXT 含 `apps=PAIR`（未配对）/`apps=$DSC`（已配对）、`ver=1`、`seq`、`pid=458` 与 `guid=04b00458-…`（`vid` 在两处口径不同：`A` 与 `04b0`）。直连电脑模式的相机 IP **官方固定 `192.168.1.1`**。
  - 配对：WTU 认证码 / 机身显示 PIN（ZR 实测 **4 位**）→ 机身 OK；**一个 network profile 只保存一个已配对主机**，只认 `Init_Command_Request` 的 GUID（换 FriendlyName 仍可连）；已配对 profile 对其它 GUID 直接回 `Init_Fail reason 1`；未配对 profile 接受任意 GUID。
- **Sony（SSDP + `dd.xml`/DID）**：ST 为 `urn:schemas-sony-com:service:ScalarWebAPI:1`（老 HTTP lane）与 `urn:schemas-sony-com:service:DigitalImaging:1`（`DigitalImagingDesc.xml`，社区称 DID）；Wi-Fi Direct 下相机常为 `192.168.122.1`，端口 64321（描述）/10000（JSON-RPC）/60152（LiveView）/15740/22。Sony **没有统一 `_ptp._tcp`**，alpha2go 的做法是 ARP + `ssdp:all`（过滤含 sony 的响应/描述）+ 本地 /24 扫 15740，再逐个握手确认。
  - 配对：Send to Computer 只接受 **USB 预注册 GUID**（规则 `00×8 + FF FF + MAC`，主机名不校验，换主机需重新 USB 注册，未注册 → `Init_Fail`）；PC Remote 走机身 `Pairing` 画面按 OK，**没有配对码、没有 TLS**；SSH lane 另加一层凭据。

### 3. Sony 新机身的真实壁垒：SSH，不是 TLS/配对码/SDK（Q3）

- `Access Authen. = On`（A7 IV/A7R V 固件 v2.00+ 默认 On）时：**TCP 15740 关闭、只开 22**；banner `SSH-2.0-OpenSSH_7.9`，ECDSA host key，机身显示 `SHA256:` 指纹（与 `ssh-keygen -lf` 一致）；登录**只接受 keyboard-interactive**，每个 prompt 都填密码；`direct-tcpip` 到 **`localhost:15740`** 可用，`127.0.0.1:15740` 被拒（administratively prohibited）；Command 与 Event **各开一个 SSH channel、同属一个 SSH session**；LiveView 端口同法转发。
- `Access Authen. = Off` 时回到**明文 PTP/IP + 机身 Pairing**（FX30 fw6.00 社区项目已打通）；`On` 时未走 SSH 的症状是 `cmd:init-ack-timeout`（TCP 连上了但 PTP/IP 不响应）。
- 结论：**不依赖闭源 SDK 可以接入**，两条路径——① 要求用户把机身切到 `Off`；② 自行实现 SSH 客户端（host key 指纹校验 + keyboard-interactive + `direct-tcpip` 双 channel）。alpha2go 已在 ILCE-6700 fw2.00 上证明②可行，这属于使用官方公开的 SSH 服务而非破解。提示：Sony Camera Remote SDK 需申请许可证、Camera Remote Command 只对企业开放，**「只能用闭源 SDK」是错误结论**；但密码/指纹**绝不能进日志**，Android 侧应放 Keystore。

### 4. 厂商操作、Event 通道表现与 `VendorProfile` 识别（Q4）

- **Canon**：Event TCP 仍要建立并完成 `Init_Event_Request/Ack`，但 EOS 固件**不通过它推标准事件**；实际事件来自命令通道轮询 `EOS_GetEvent (0x9116)` 的 `0xC1xx` TLV。初始化顺序：`OpenSession` → `SetRemoteMode (0x9114, 1)` → `SetEventMode (0x9115, 1)` → 轮询 `0x9116`（非阻塞，无事件返回空块）；`0x9114/0x9115/0x9116` 与 USB 同 opcode 同语义，现有 `VendorProfile.kt` 大概率可复用（R5/R6 之后是否仍接受 `0x9114/0x9115` 需逐机型实测）。`0x4002` 部分机身广告但不投递。
- **Nikon**：`0x90C7`/`0x941C` 轮询 + Event 通道（`0x4008` 配对完成等）；老机身（D5300）**握手后立刻关闭 Event 连接**，只能靠 `GetObjectHandles` 兜底。
- **Sony**：Event 通道发 `0xC2xx`（α6700 实测 `C203/C209/C214/C228/C240/C20F/C221/C234`，`C240` 内容变化可作提示）；**不广告 `0x4002`**；抓拍信号仍靠 `0xD215 ObjectInMemory`（bit15=ready，固定句柄 `0xFFFFC001`）轮询。`0x9201/0x9202` 是 **SDIO 握手不是事件**；α6700 实测顺序 `0x9201(1)→0x9201(2)→0x9202(0x12C,1)→0x9201(3)`，`0x9202` 首参是**请求的协议版本**（`0xC8`=2.00、`0x12C`=3.00），现有 `VendorProfile` 写死 `0xC8`，需按相机返回版本解析属性/控制表。
- **无 USB `vendorId` 时的识别顺序**：① `DeviceInfo.vendorExtensionId`（Nikon **0x0A** / Canon **0x0B** / Sony **0x11**）+ `operationsSupported` 交叉确认（`0x9201/0x9202` 三家都用但语义不同，不能单独当判据）；② `manufacturer` 归一化（`Canon.Inc`/`Nikon Corporation`/`Sony Corporation`）；③ `model` 特判；④ 发现层元数据（mDNS TXT `vid/pid`、SSDP `dd.xml` 的 `manufacturer/modelName`、Canon `SERVER`）。**例外**：Nikon ZR/Z8 返回 `vendorExtensionId=0xFFFFFFFF`、仅 9 个操作、`VendorExtensionDesc` 为 `Microsoft.com/DeviceServices: 1.0`，只能靠 manufacturer+model+TXT 判定，**不能因缺 `0x90C7` 就落 Generic**。另：`vendorExtensionDescription` 目前被解析后丢弃（`PtpDeviceInfo.kt:32`），建议保留作诊断兜底。
- **口径注记**：本报告 §2.1 的包类型表按 `DC-X005` 草案把 `Start_Data` 的总长写成 4 字节；以 [标准 PTP/IP（CIPA DC-X005）双通道线协议与异步事件机制事实调研](01-ptpip-wire-protocol-and-event-channel-research.md) 按 **DC-005-2005 正式规范**核对的 **u64（偏移 12，8 字节）** 为准。包类型 1–14 与 `11=Cancel`/`12=End Data` 两份报告一致。

**仍存不确定（需真机回归）**：

- Canon 新机身（R50/R100/R5 II/R6 III）首次配对是否仍只认 GUID、是否仍要求主机 SSDP 响应；热点 IP 分配策略随固件/机型的变化；R5/R6 之后 `0x9114/0x9115` 与 `0x911D` 的必要性。
- Nikon 认证码长度是否跨代际一致（仅 ZR 实测 4 位）；老 WT 附件是否用同一 `_ptp._tcp` 服务名；`0x2004` 解密在更多机型上的复现。
- Sony A7R IV/A9 II 是否真的明文 PTP/IP（官方帮助页无 `Access Authen.` 菜单，属推断）；A1/A9 III 在 Wi-Fi 下是否也强制 SSH；`0xC240` 是否覆盖机身快门新文件；老机 Send to Computer 的完整操作集与 Android 侧 USB GUID 注册可行性。
- 本次无新增真机实验，全部为公开一手文档 + 公开实机日志/抓包 + 参考实现交叉核对；凡单一二手来源的结论已标中/低置信度。
