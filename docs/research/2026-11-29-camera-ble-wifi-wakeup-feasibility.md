# Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性调研

**日期**: 2026-11-29
**状态**: 调研完成（可支撑规范取舍；本文不含实现代码）
**工单**: Wayfinder Research — Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性
**只读上下文**: `app/build.gradle`（`minSdk 24`、`targetSdk 36`、`compileSdk 36`）、`app/src/main/AndroidManifest.xml`（当前无任何 Bluetooth 权限）
**结论适用范围**: 是否值得把「BLE 唤醒相机并拿到 Wi-Fi 凭证」纳入 PhotoSync 的相机连接规范

---

## 1. 结论摘要

### 1.1 一句话结论

**Canon 的 BLE→Wi-Fi 凭证交换有完整、可独立复现的公开协议事实，且官方支持「关机状态下连 Wi-Fi」；Nikon 协议公开，但被「BLE + 经典蓝牙双栈绑定 + Blowfish 加密凭证」显著抬高成本，且社区实测 BLE 只能待机重连、不能唤醒机身；Sony 官方支持关机唤醒，但只公开了 BLE 遥控/定位，Wi-Fi handoff 的 GATT 细节没有公开到可净室实现的程度。**

#### 1.1.1 对工单三问的直接回答

1. **协议盘点**：Canon 有完整公开 GATT（握手 + Wi-Fi 服务 + SSID/密码 + 启动 AP 命令）；Nikon 有 LSS 服务 + Blowfish 认证 + 加密 Wi-Fi 配置 + `0x2005` 启动 AP，但需 BR/EDR 安全绑定；Sony 只公开 BLE 遥控/定位，`CC00` 的 Wi-Fi handoff 只有服务表、没有公开命令序列。
2. **可行性分级**：**Canon 绿**（BLE 段 MIT 净室可行、无应用层私钥；Wi-Fi 传输段需另验）；**Nikon 黄**（可净室但成本高，且 BLE 不能唤醒机身）；**Sony 红**（Wi-Fi wake 无公开协议；BLE 遥控/GPS 可行但属另一能力）。
3. **Android 代价**：API ≤30 需要 `BLUETOOTH`/`BLUETOOTH_ADMIN` + `ACCESS_FINE_LOCATION`；API 31+ 需要 `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT`（可加 `neverForLocation`）；API 33+ 加入相机 Wi-Fi 需要 `NEARBY_WIFI_DEVICES`；API 34+ 后台常驻需要 `connectedDevice` FGS；API 36 有 bond loss 新行为。工程上 BLE 框架 + 厂商协议 + 机型回归至少是 M 级，且 Wi-Fi 传输层才是大头。

### 1.2 可行性矩阵

| 厂商 | BLE→Wi-Fi 唤醒能力（官方口径） | 公开协议完整度 | 私有密钥 / 强绑定壁垒 | Android 净室可实现性 | 证据置信度 | 规范建议 |
|---|---|---|---|---|---|---|
| **Canon EOS R/M** | **官方明确**：BLE 配对后「只用手机即可连 Wi-Fi」，且**关机状态下**仍可通过 BLE 让手机连 Wi-Fi 浏览图像 | **高**：握手服务、Wi-Fi 服务、SSID/密码特征、启动 AP 命令均有社区逐字节记录 | **无应用层私有密钥**；仅标准 BLE「Just Works」bond + 16 字节设备 ID（可为随机值） | **高**：多款 Android/ESP32/iOS 项目已验证配对与快门；Wi-Fi 启动在 EOS M6 上验证，T7i 仅确认服务表 | **高（能力）/ 中高（R 系 Wi-Fi 启动细节）** | **纳入（Tier A，可选能力）** |
| **Nikon Z / DSLR（SnapBridge 智能设备模式）** | **官方明确** BLE 常连，关机时仍可自动传 2MP 图；但社区实测（Z50II/Z8）BLE 在熄屏/待机时**只能重连、不能唤醒机身**（需半按快门），「由 BLE 启动 Wi-Fi AP」只在相机清醒时被验证 | **中高**：LSS 服务、认证挑战-响应、Wi-Fi 配置加密、`0x2005` 启动 AP 均有公开记录 | **无每机私有密钥**，但使用**静态 Blowfish key/salt**（已被公开逆向）+ **BR/EDR 安全绑定**；不完成经典蓝牙绑定则 Wi-Fi AP 不启动 | **中**：Tagalong 在 D780 上完整跑通 BLE 认证→解密凭证→启动 AP→加入 Wi-Fi；但仅单机型验证，且需双栈绑定 | **高（协议存在）/ 中低（关机唤醒 Wi-Fi）/ 中（跨机型）** | **暂缓（Tier B，观察名单）** |
| **Sony Alpha** | **官方明确**：Camera Remote Power ON/OFF 依赖蓝牙，可在关机时临时开机并通过 Wi-Fi 浏览/传图 | **低（Wi-Fi handoff）**：BLE 遥控 `FF00`、定位 `DD00`、配对 `EE00` 已公开；`CC00` 的 CC05/CC06/CC07（Wi-Fi 状态/SSID/密码）仅有服务表，无公开启动 AP 的命令序列 | 未知；可能存在 BLE 绑定 + Wi-Fi「访问认证」双层凭证；无公开证据证明可绕过 | **低**：BLE 快门/GPS 可做；Wi-Fi 唤醒仅有闭源第三方 App 的存在性证明，无公开协议可复现 | **高（遥控/GPS）/ 中（官方唤醒能力）/ 低（协议可复现）** | **明确排除（Tier C）** |

### 1.3 明确建议

1. **Canon 纳入规范，但仅作为「可选加速路径」**：能力名 `ble_wifi_wake`，范围限定 EOS R/M 的「智能手机模式」，必须以扫码/手动 Wi-Fi 作为兜底。
2. **Nikon 暂不纳入 v1 规范**：协议虽可净室实现，但双栈绑定、Blowfish、加密 Wi-Fi 配置、旋转 BLE 地址、单机型验证，以及**BLE 不能唤醒机身**（熄屏只能重连、需半按快门）共同导致「投入高、产品价值低」；列入观察名单，等有明确用户需求与设备实验室后再单独立 ADR。
3. **Sony 明确排除 BLE Wi-Fi 唤醒**：只保留扫码/手动 Wi-Fi；BLE 遥控快门与 GPS 是另一个独立能力，不应与「唤醒 Wi-Fi」捆绑。注意：这不是「密码学上不可行」，而是「公开协议不足」；闭源 AlphaLuma 已证明工程上有人做到，但净室复现需要新的逆向投入，且受固件/访问认证影响。
4. **不要为了「协议完整性」而引入 BLE**：BLE 唤醒只是连接前置步骤，真正的工作量在 Wi-Fi 传输层（PTP/IP 或 CCAPI）。若 Wi-Fi 导入不在路线图内，BLE 唤醒没有可交付价值。

---

## 2. 方法与证据分级

### 2.1 证据分级

| 级别 | 定义 | 本文用法 |
|---|---|---|
| **官方一手** | 厂商帮助文档、产品手册、官方 SDK/API 文档 | 用于确认「能力存在」与用户可见行为；不用于推断未公开的 GATT 字节 |
| **社区实测** | 有真机、有操作记录、可复现的逆向项目/文章 | 用于确认 GATT 服务、特征、命令和限制；标注测试机型 |
| **社区文档** | 仅整理他人结论、未独立实测 | 用于补足服务表/广播字段；降低置信度 |
| **推断** | 由官方行为 + 社区事实推导，未直接验证 | 明确标注「推断」，不作为规范依据 |

### 2.2 调研限制

- 本次**没有真机、没有 HCI snoop 抓包、没有固件镜像**；所有协议结论来自公开来源，未做独立硬件复现。
- 厂商固件会变；本文的字节级结论按「来源发布时点」有效，落地前必须做目标机型 PoC。
- 本文只引用协议**事实**（UUID、命令、字节布局、行为），**不抄录任何 GPL/AGPL 或许可证不明项目的代码**。来源许可证见附录 C。

### 2.3 为什么「MIT 净室」是硬约束

PhotoSync 仓库本身是 MIT（`LICENSE`）。因此：

- **AGPL-3.0**（如 `hurui200320/nsg`）和 **GPL** 代码不能进入实现；
- **无许可证**的项目（如 `3bl3gamer/canon-bluetooth-control`、`robot9706/CanonBLEIntervalometer`、`whc2001/ILCE7M3ExternalGps`）默认「保留所有权利」，只能引用其**协议事实**，不能复制代码；
- MIT/Apache-2.0 项目（`gkoh/furble`、`attilaolah/birdcam`、`mbartsch/tagalong`、`coral/freemote`、`finfinack/alphaloc`）可在保留版权与许可声明的前提下复用；但更稳妥的做法仍是按公开事实独立实现（clean-room）。
- 「净室」在这里指：**只读取协议文档/公开事实，不阅读厂商二进制反编译代码，不复制第三方实现代码**。协议事实（UUID、opcode、字段偏移）通常不受版权保护，但需自行评估当地法律与厂商条款；本文不是法律意见。

---

## 3. Canon（Camera Connect / EOS R、M 系列）

### 3.1 官方能力事实（高置信度）

Canon EOS R6 产品手册明确写了两件关键事：

1. **BLE 配对后，仅用手机即可建立 Wi-Fi 连接**：
   > "After pairing the camera with a smartphone supporting Bluetooth low energy technology (hereafter, "Bluetooth"), you only need to use the smartphone to connect via Wi-Fi."
   >
   > — [Canon EOS R6 手册：Connecting to a Smartphone](https://cam.start.canon/en/C004/manual/html/UG-06_Network_0040.html)

2. **相机电源开关关闭时，只要 BLE 仍配对，手机仍可连 Wi-Fi 浏览图像**：
   > "Even when the camera power switch is set to [OFF], as long as it is paired to a smartphone via Bluetooth, you can use the smartphone to connect via Wi-Fi and browse images on the camera or perform other operations."
   >
   > — 同上，章节 "Maintaining a Wi-Fi Connection When the Camera Is Off"

这两条直接回答了工单的核心问题：**Canon 的 BLE 不是只能做快门遥控，而是官方支持的 Wi-Fi 唤醒/连接入口**。同页还给出三个重要限制：

- **配对不能从手机系统蓝牙设置里做**，必须在相机菜单进入「Connect to smartphone → Pair via Bluetooth」，再由 App 侧完成：
  > "Note that pairing with the camera is not possible from the smartphone's Bluetooth settings screen."
- **相机同一时间只能连一个 BLE 设备**：
  > "The camera cannot be connected to two or more devices at the same time via Bluetooth."
- **BLE 在相机自动关机后仍耗电**：
  > "Bluetooth connection consumes battery power even after the camera's auto power off is activated."

这三条对工程实现的影响分别是：**首次配对必须做应用内引导**、**必须处理「Camera Connect 占着 BLE」的冲突**、**必须向用户说明待机耗电**。

### 3.2 公开 GATT 协议（社区实测，高置信度）

Canon 的 BLE 协议被多个独立项目记录；其中 Wi-Fi 读写序列在 EOS M6 上逐字节验证，Rebel T7i 上独立列出了同一套「手机接口」服务表。核心服务族使用 Canon 自定义 128 位 UUID 基址 `0000xxxx-0000-1000-0000-d8492fffa821`。

#### 3.2.1 发现与配对

- **扫描过滤**：Canon BLE 广播包含握手服务 UUID `00010000-0000-1000-0000-d8492fffa821`。Web Bluetooth 示例直接用该服务作为 `filters`：
  ```js
  filters: [{ services: [HANDSHAKE_SERVICE_UUID] }]
  ```
  — [3bl3gamer/canon-bluetooth-control `main.js`](https://github.com/3bl3gamer/canon-bluetooth-control/blob/master/main.js)
- **先做标准 BLE bond**：相机只与已绑定设备通信；首次连接需要操作系统级配对（LE bonding），不是应用层 challenge-response。
  — [3bl3gamer README](https://github.com/3bl3gamer/canon-bluetooth-control)、[robot9706/CanonBLEIntervalometer](https://github.com/robot9706/CanonBLEIntervalometer)
- **Furble 对 Canon Smart 的注释**进一步确认是「Just Works」BLE bonding：
  > "The EOS uses the 'just works' BLE bonding to pair, all bond management is ..."
  — [gkoh/furble `CanonEOSSmart.cpp`](https://github.com/gkoh/furble/blob/master/lib/furble/CanonEOSSmart.cpp)

#### 3.2.2 握手服务 `00010000-0000-1000-0000-d8492fffa821`

| 特征（16 位短写） | 完整 UUID | 操作 | 语义 |
|---|---|---|---|
| `0xf102` | `00010005-...` | Read | 返回 `01`，用途未知 |
| `0xf104` | `0001000a-...` | Write | 设备信息 + 结束握手：`03`+16 字节设备 ID；`04`+设备名；`05`+设备类型（`01` iOS / `02` Android / `03` Remocon）；`01` 结束 |
| `0xf106` | `0001000b-...` | Read | 返回 `07000000`，用途未知 |
| `0xf108` | `00010006-...` | Write / Notify | 开始握手：`01`+设备名；相机弹窗确认后 notify `02`（OK）或 `03`（Cancel） |

关键事实：

- **16 字节「设备 ID」可以是随机值**；不写也能工作，但相机断电后会忘记该设备：
  > "write `03`+16 bytes — sort of device ID, may be random; not required but without it handshaken device will be forgotten by camera after turning off and on"
- 首次配对需要用户在相机上按 OK；这是物理确认，不可绕过。
- 已配对设备重连时，可以只做步骤 4（Wi-Fi 初始化）和 5（结束握手），省略前面的设备信息写入；但如果连这两步也省略，除启动 Wi-Fi AP 外的功能仍可用，**AP 启动会失败**：
  > "If they are omitted, everything (except starting Wi-Fi AP) seems still working."

以上均来自 [3bl3gamer README](https://github.com/3bl3gamer/canon-bluetooth-control) 与 [iandouglasscott 的 T7i 记录](https://iandouglasscott.com/2017/09/04/reverse-engineering-the-canon-t7i-s-bluetooth-work-in-progress/)。

#### 3.2.3 Wi-Fi 服务 `00020000-0000-1000-0000-d8492fffa821`

| 特征（16 位短写） | 完整 UUID | 操作 | 语义 |
|---|---|---|---|
| `0xf202` | `00020001-...` | Read | 返回 `0f000000`，用途未知 |
| `0xf204` | `00020002-...` | Write / Notify | **Wi-Fi 初始化 / 信息**：写 `0a` 会填充 SSID/密码特征；notify 19 字节（`[10:16]` 为 BSSID）；写 `01` **启动 Wi-Fi AP 并断开 BLE** |
| `0xf207` | `00020003-...` | Notify | 写 `01` 到 `0xf204` 且 AP 启动成功后 notify `0103` |
| `0xf20a` | `00020004-...` | Read | **Wi-Fi SSID**（如 `"EOSM6-858_Canon0A"`，尾部补 0） |
| `0xf20c` | `00020005-...` | Read | 返回 `09000000`，用途未知 |
| `0xf20e` | `00020006-...` | Read | **Wi-Fi 密码**（8 位数字字符串，如 `"12345678"`） |

**这就是 Canon 方案的核心可行性**：先写 `0x0a` 让相机填充凭证 → 读 `0xf20a`/`0xf20e` 拿到 SSID 和密码 → 写 `0x01` 启动 AP（BLE 随即断开）→ 手机加入该 AP。

SSID/密码是**明文读取**，没有额外的应用层加密或签名；这也是 Canon 协议最适合净室实现的原因。

#### 3.2.4 电源/模式服务 `00030000-0000-1000-0000-d8492fffa821`

| 特征（16 位短写） | 完整 UUID | 操作 | 语义 |
|---|---|---|---|
| `0xf307` | `00030010-...` | Write | `01` 播放模式；`02` 拍摄模式；**`03` 从 suspend 唤醒**；`04` 用途未知；`05` 进入 suspend |
| `0xf309` | `00030011-...` | Notify | 模式切换结果；`04` 拍摄模式、`03` 播放模式、`01` 进入 suspend 前 |
| `0xf311` | `00030030-...` | Write | 快门/视频：`0001`/`0002` 快门按下/释放；`0010` 开始录像；`0011` 停止 |

`0xf307` 的 `03` 是**从相机 suspend（自动关机/省电）唤醒**的公开命令。这与 Canon 官方「关机仍可连 Wi-Fi」的行为互相印证：BLE 子系统在待机时仍存活，应用可以通过 BLE 唤醒机身并启动 AP。

> 注意：`03` 唤醒的是 **suspend/auto power off**，不是「电池拔出/物理断电」。官方手册的「电源开关 OFF」仍保持 BLE，这与 `0x03` 的语义一致。

### 3.3 配对与加密要求

- **BLE 层**：标准 LE bonding（据 Furble 注释为「Just Works」），无应用层 challenge-response，无 Canon 私钥。
- **应用层**：握手 + 用户相机端确认（`0xf108` notify `02`）。
- **设备身份**：16 字节 device ID，可为随机值；相机用它记住已握手设备。它不是加密密钥，也不参与认证。
- **结论**：**不存在不可绕过的私有密钥/强绑定壁垒**；唯一的强绑定是「相机只连已 bond 的设备」这一标准 BLE 行为，以及相机端的一次物理确认。

### 3.4 实测覆盖与缺口

| 能力 | 已验证机型 | 来源 | 置信度 |
|---|---|---|---|
| BLE 配对 + 握手 + 快门 | EOS M6 | 3bl3gamer | 高 |
| BLE 配对 + 握手 + 快门 | EOS R6、R6 Mark II、RP、M6、PowerShot G9 X Mark II | [Furble README 支持列表](https://github.com/gkoh/furble#supported-cameras) | 高 |
| BLE 配对 + 快门 + GPS | EOS R6 | [jerroder/remote-lens](https://github.com/jerroder/remote-lens) | 高 |
| 手机接口 GATT 服务表 | Rebel T7i | iandouglasscott | 高 |
| **Wi-Fi SSID/密码读取 + 启动 AP** | **EOS M6**（3bl3gamer 主测试机）；T7i 记录到同一服务表 | 3bl3gamer / iandouglasscott | **中高** |
| **R 系（R5/R6/R6 II 等）`0xf204` 启动 AP** | 未见公开逐字节复现；官方手册证明 Camera Connect 在 R6 上确实能做到 | Canon 官方 + 推断 | **中** |

**缺口**：公开资料对 EOS M6 的 Wi-Fi 启动路径最完整；R 系虽然官方证明能力存在，但「写 `0x0a` → 读 `0xf20a`/`0xf20e` → 写 `0x01`」这一具体序列在 R 系上的逐字节验证不足。落地前必须用目标机型做 HCI snoop 对照。

### 3.5 Canon 可行性结论

- **能力**：官方支持，且是三家当中唯一同时具备「官方关机 Wi-Fi 连接」+「公开 Wi-Fi 凭证 GATT 协议」的厂商。
- **壁垒**：无应用层私有密钥；标准 BLE bond + 相机端确认即可。
- **可实现性**：高。Android 侧只需标准 GATT + `createBond()`；协议是纯 GATT 读写，无加密算法。
- **主要风险**：机型/固件差异、Camera Connect 占用 BLE、相机只允许一个 BLE 设备、BLE 待机耗电、Wi-Fi 传输层尚未实现。
- **模式区分（重要）**：BLE 唤醒进入的是 **「Connect to smartphone」** 模式，而不是 **「Remote control (EOS Utility)」** 模式。两者都可能走 PTP/IP，但发现服务、配对方式、操作集不同；Camera Connect 的智能手机模式使用 Canon 私有 PTP/IP 服务，公开资料没有给出完整操作集（据同仓库并行调研 `2026-11-29-vendor-wifi-ptpip-compatibility.md` 与 Camera Connect/SSDP 社区旁证，置信度中）。**BLE 唤醒本身不能替代用户在相机上切到 EOS Utility 模式**；它的产品价值是「相机在包里 → 自动开 AP → 传图」，前提是你能实现 Camera Connect 式的智能手机传图。
- **建议**：纳入规范（Tier A），作为可选加速路径；以扫码/手动 Wi-Fi 兜底。

---

## 4. Nikon（SnapBridge 智能设备模式，Z / DSLR）

### 4.1 官方能力事实（高置信度）

Nikon 官方 SnapBridge 页面写明：

> "Automatic picture transfer continues uninterrupted ... even if the camera is turned off."
> "Connection between camera and smart device remains live as long as the camera battery is installed and devices remain in close proximity."
>
> — [Nikon SnapBridge 官方产品页](https://imaging.nikon.com/imaging/lineup/software/snapbridge/)

Nikon 的 SnapBridge 帮助页进一步说明「关机连接」依赖相机设置：

> "If the camera 'send while off' option is disabled, SnapBridge will be unable to connect when the camera is off."
>
> — [Nikon SnapBridge Connection Issues](https://nikonimglib.com/snbr/onlinehelp/en/connection_issues_48.html)

这两条证明 **Nikon 的 BLE 链路在相机「关机」状态下仍可工作**（至少用于 2MP 自动传输）。但要注意：**官方没有逐字说「关机状态下可以由 BLE 启动 Wi-Fi AP 并传原图」**；官方口径的关机传输主要是 BLE 2MP 缩图。Wi-Fi 原图传输需要相机进入 Wi-Fi 模式，是否能在完全关机时由 BLE 拉起，公开资料没有明确结论。

更关键的是，社区实测（天空 Blond，Z50II/Z8）给出了相反方向的证据：

> "相机熄屏时，BLE 连接会断开，但很快相机会在熄屏状态重新广播。此时握手重连大约要花费 22 到 30 秒……熄屏状态下重连也可以下发时间和位置信息，并且半按快门唤醒相机后，BLE 连接会保持。"
>
> — [天空 Blond：用 ESP32 替代 SnapBridge（协议篇）](https://skyblond.info/archives/1115.html)

也就是说，Nikon 的 BLE 在待机时**可以重连、可以写时间/GPS，但不能把机身从熄屏/待机唤醒**；要唤醒机身仍需半按快门。**因此「Nikon BLE 唤醒 Wi-Fi」只在相机已经清醒时被验证，不能按 Canon/Sony 的「关机唤醒」语义来承诺。**

### 4.2 LSS GATT 协议（社区实测，高置信度）

Nikon 使用自定义服务 `0000DE00-3DD4-4255-8D62-6DC7B9BD5561`（SnapBridge 内部称 LSS）。UUID 来自 SnapBridge APK 反编译，并被多个独立项目复现：

| 特征 | UUID | 语义 |
|---|---|---|
| `AUTHENTICATION` | `00002000-3DD4-4255-8D62-6DC7B9BD5561` | 认证挑战-响应写入点 |
| `POWER_CONTROL` | `00002001-...` | 电源状态；读取值 `03` 被社区标为 `VALID_WAKE`（相机清醒）；**写入语义未公开验证** |
| `CLIENT_DEVICE_NAME` | `00002002-...` | 写入手机/客户端名称 |
| `SERVER_DEVICE_NAME` | `00002003-...` | 相机侧名称（通常等于 Wi-Fi SSID） |
| `CONNECTION_CONFIGURATION` | `00002004-...` | **Wi-Fi 配置（加密）：SSID / 密码 / 安全模式** |
| `CONNECTION_ESTABLISHMENT` | `00002005-...` | **写 `0x01` 启动 Wi-Fi AP** |
| `CURRENT_TIME` | `00002006-...` | 时间同步 |
| `LOCATION_INFORMATION` | `00002007-...` | GPS 写入 |
| `LSS_CONTROL_POINT` | `00002008-...` | 控制点/通知 |
| `LSS_FEATURE` | `00002009-...` | 功能位图 |
| `LSS_SERIAL_NUMBER_STRING` | `0000200B-...` | 相机序列号 |
| `BATTERY_LEVEL` | `00002A19-...` | 电量 |

来源：[attilaolah 的 SnapBridge UUID gist](https://gist.github.com/attilaolah/d5daddbc76a9600039a4541604bcab61)、[birdcam coolpix 文档](https://pkg.go.dev/github.com/attilaolah/birdcam/nikon/coolpix)、[lilting 的 A1000 实测](https://lilting.ch/en/articles/nikon-coolpix-a1000-pc-connection)。

### 4.3 认证与 Wi-Fi 凭证加密（社区实测，高置信度）

Nikon 的认证不是标准 BLE bonding 就够，而是 **BLE 层 challenge-response + 经典蓝牙安全绑定** 两层：

1. **BLE 认证**：17 字节消息、4 个核心 stage 的挑战-响应（stage1–4；部分实现把最后的完成通知计为 stage5）；使用 **Blowfish** 与一组静态 key/salt。字段布局的社区解读存在两种版本：
   - 天空 Blond 的 Z50II/Z8 抓包与测试向量：`stage(1) + timestamp(8) + deviceId(4) + nonce(4)`（例如 stage1 `timestamp=0x677da144ec13e1db, device=0x3c3ae501, nonce=0x3fdaa451`）；
   - attilaolah gist / birdcam 代码：按 `stage(1) + nonce(8) + deviceId(8)` 打包。
   两者总长都是 17 字节，但字段语义不同；**落地前必须用目标机型抓包确认，不要在规范里写死**。
   - [birdcam `a900.go` 的 `Authenticate()`](https://github.com/attilaolah/birdcam/blob/main/nikon/coolpix/a900.go)
   - [lilting 的 5-stage 实测](https://lilting.ch/en/articles/nikon-coolpix-a1000-pc-connection)
   - [天空 Blond 的 4-stage 记录](https://skyblond.info/archives/1115.html)
2. **Wi-Fi 配置解密**：`0x2004` 返回的是 Blowfish 加密的 SSID/密码/安全模式；认证完成后用会话密钥解密。
   - [birdcam `a900_connection.go` 的 `DecodeConnectionConfiguration`](https://github.com/attilaolah/birdcam/blob/main/nikon/coolpix/a900_connection.go)
   - [Tagalong README：LssCrypto 解密 Wi-Fi 凭证](https://github.com/mbartsch/tagalong)
3. **启动 AP**：向 `0x2005` 写 `0x01`。
   - [birdcam `SetWiFi`](https://github.com/attilaolah/birdcam/blob/main/nikon/coolpix/a900.go)

**是否有专有加密/签名壁垒？** 公开资料显示：有**专有加密**（Blowfish 挑战-响应 + 加密的 Wi-Fi 配置），但**没有发现每机唯一私钥或数字签名**。Blowfish key/salt 是固化在 App/固件中的静态常量，已被多个 MIT 项目公开；因此它属于「逆向/混淆壁垒」，不是「不可绕过的密钥壁垒」。真正的强绑定来自 **BR/EDR 安全绑定** 与相机端确认。

**关键壁垒**：Nikon Z/DSLR 的智能设备模式还要求 **Bluetooth Classic（BR/EDR）安全绑定**。只做 BLE 的实现会在认证最后一步停住：

> "The camera is waiting for Bluetooth Classic secure bonding."
>
> — [lilting 的 A1000 实测](https://lilting.ch/en/articles/nikon-coolpix-a1000-pc-connection)

Furble 的 Nikon Smart 实现直接放弃：

> "For some reason Nikon smart device pairing swaps to Bluetooth Classic to establish secure bond and our Bluetooth stack is LE only."
> "Nikon smart device pairing not fully functional"
>
> — [gkoh/furble `NikonSmart.cpp`](https://github.com/gkoh/furble/blob/master/lib/furble/NikonSmart.cpp)

第三方 ESP32 替代项目（天空 Blond 的 NSG）也明确：**ESP32-S3/C6 只有 BLE，没有 Classic，无法完成绑定；必须用原版 ESP32**：

> "智能设备首先需要配对，配对过程涉及 BLE 和传统蓝牙双栈……你必须购买原版的 ESP32，不能带任何后缀"
>
> — [天空 Blond：用 ESP32 替代 SnapBridge](https://skyblond.info/archives/1115.html)

**配对细节（易踩坑）**：

- **不能对 BLE 地址调用 `createBond()`**。Nikon 相机每次的 BLE 地址都是随机的，只有经典蓝牙地址固定；BLE 握手成功后相机会暴露经典蓝牙地址，App 必须启动**经典蓝牙 discovery**，按与 BLE 广播相同的设备名找到设备，再发起 SSP 配对。
- ESP32 侧还需要一个**非空的经典蓝牙 profile**（如 SPP slave），否则相机在用户确认安全码后仍可能因为找不到对方 profile 而失败。Android 手机通常有系统 profile，但 OEM 差异需要在目标机型上验证。
- 配对成功后可保存 BLE 名称、device ID、nonce 用于重连；经典蓝牙地址可不保留（对纯 BLE 数据场景）。
  — [天空 Blond](https://skyblond.info/archives/1115.html)、[Tagalong README](https://github.com/mbartsch/tagalong)

### 4.4 Android 实证

**Tagalong（Kotlin + Jetpack Compose，Apache-2.0）是目前最直接的 Android 证据**：

- 仅测试 **Nikon D780**；
- 流程：BLE 扫描 → BLE 认证 → 写时间/GPS → 读 `0x2004` 解密 Wi-Fi 凭证 → 写 `0x2005` 启动 AP → `WifiNetworkSpecifier` 加入相机 AP → PTP/IP 浏览/下载；
- 配对流程：**先 BLE 认证 + 写时间/位置（注册 client id），再做经典蓝牙 bond**；
- 相机使用**旋转随机 BLE 地址**，所以不能固定 MAC，必须按名称扫描；
- 每次加入相机 Wi-Fi 都会弹系统 `WifiNetworkSpecifier` 对话框；
- 相机自动关机后 BLE 断开，靠退避重连；
- 必须先禁用 SnapBridge，否则 SnapBridge 占着 BLE，相机不再广播。
  — [mbartsch/tagalong README](https://github.com/mbartsch/tagalong)

另一个 Android 实现 `hurui200320/nsg`（**AGPL-3.0，禁止复制代码**）声称 Android 端完整可用，已在 Z7 II 上验证配对、连接、GPS 注入；其 README 同样确认双栈绑定是硬需求。— [nsg README](https://github.com/hurui200320/nsg)

### 4.5 Nikon 可行性结论

- **能力**：官方支持 BLE 常连与关机传输；Wi-Fi AP 启动在社区协议中存在，但「完全关机时由 BLE 拉起 Wi-Fi 原图」未被官方逐字确认。
- **唤醒语义有限**：社区实测（Z50II/Z8）显示 BLE 在熄屏/待机时可以重连、写时间/GPS，但**不能唤醒机身**；熄屏重连需 22–30 秒，需半按快门唤醒。也就是说，Nikon 的 BLE 更像「待机保持/重连」，不是「远程唤醒」。这一点直接降低了 Nikon 在「BLE 唤醒 Wi-Fi」场景的产品价值。
- **壁垒**：不是「一把不可绕过的私钥」，而是**工程复杂度**：
  1. BLE 认证（Blowfish 静态 key/salt，公开但需正确实现）；
  2. **经典蓝牙（BR/EDR）安全绑定**（Android 可做，但要处理系统配对 UI、bond 丢失；API 24–36 还不能用公开 API 强制 transport，只能依赖 `createBond()` 的 auto 选择）；
  3. `0x2004` 的加密 Wi-Fi 配置解密；
  4. 相机旋转 BLE 地址、只能按名称扫描；
  5. 机型/固件差异大，公开验证只有 D780 / Z7 II / A900 / A1000 等少数机型。
- **可实现性**：**技术上可行，但不是「低成本可选能力」**。Tagalong 已经证明 Android 端能跑通，但它自己标注「仅 D780、其他机型 expect to debug」。
- **建议**：**暂缓纳入 v1 规范**；若未来纳入，必须：
  - 单独立 ADR，明确只支持「SnapBridge 智能设备模式」的 Z/DSLR 机型；
  - 建立至少 3 台真机（不同代际）的回归矩阵；
  - 把「经典蓝牙绑定失败」作为一等失败态，提供清晰回退；
  - 不复制 AGPL 的 nsg 代码；Blowfish key/salt 若复用 birdcam 的 MIT 表，保留版权声明。

---

## 5. Sony（Imaging Edge / Creators' App，Alpha 系列）

### 5.1 官方能力事实（高置信度）

Sony 官方帮助明确：**Camera Remote Power ON/OFF 依赖蓝牙，可以在相机「关机」时临时开机，然后用手机浏览/传图**：

> "Even if the camera is turned off, you can temporarily turn it on using the remote power-control function, and browse/transfer images in the camera with a smartphone."
> "The remote power-control function requires a Bluetooth connection."
>
> — [Sony Imaging Edge Mobile：Transferring while the camera is off](https://support.d-imaging.sony.co.jp/app/iemobile/en/instruction/6_1_remote_power.php)

Sony DSC-RX0M2 帮助页也给出同样的配对/开关机流程：
— [DSC-RX0M2 Help Guide：Turning the camera on/off from a smartphone using the Bluetooth function](https://helpguide.sony.net/dsc/1910/v1/en/contents/TP0002088227.html)

**但 Sony 官方没有公开 BLE GATT 协议**。官方开发者入口 Camera Remote SDK 只支持 USB / 有线 LAN / Wi-Fi：

> "Supported Interface: USB, Wired LAN, Wireless LAN (Wi-Fi)"
>
> — [Sony Camera Remote SDK](https://support.d-imaging.sony.co.jp/app/sdk/en/)

SDK 的 Wi-Fi 设置文档甚至建议关闭蓝牙以减少干扰：
— [Camera Remote SDK Environment Setup](https://amarburg.github.io/sony_remote_camera_sdk/other/environment_setup.html)

**结论**：Sony 官方确认「BLE 能开机/唤醒，然后走 Wi-Fi」，但没有公开 BLE→Wi-Fi 的 GATT 协议；官方 API 不覆盖 BLE。

### 5.2 广播与 GATT（社区实测，高置信度）

#### 5.2.1 广播

Sony 使用 Bluetooth SIG 公司 ID `0x012D`（Little Endian 呈现为 `2d 01`）。典型 Manufacturer Data：

```
2d 01 03 00 64 00 45 31 22 EF 00 ...
```

| 偏移 | 含义 |
|---|---|
| `[0:1]` | 公司 ID `0x012D` = Sony |
| `[2:3]` | 设备类型 `0x0003` = Camera |
| `[4:5]` | BLE 协议版本（如 `0x64`） |
| `[6:7]` | 型号代码 ASCII（E-mount `"E1"`，A-mount `"A1"`） |
| `[8:10]` | 状态 tag `0x22`：bit7 支持配对、bit6 已配对、bit5 支持定位、bit4 定位启用 |
| `[11:13]` | 状态 tag `0x21`：bit7 Remote Power On 启用、bit6 相机当前开机、bit5 支持 Wi-Fi Handover、bit4 Wi-Fi Handover 启用 |
| `[14:]` | 其他/未知 |

来源：[Hypoxic：Sony Camera BLE Control Interface](https://gethypoxic.com/blogs/technical/sony-camera-ble-control-protocol-di-remote-control)、[whc2001 PROTOCOL_EN.md](https://github.com/whc2001/ILCE7M3ExternalGps/blob/main/PROTOCOL_EN.md)、[coral/freemote](https://github.com/coral/freemote)。

`0x21` 的 `WifiHandoverSupported/Enabled` 位是 Sony 官方 BLE→Wi-Fi handoff 的广播层证据；它与官方「Remote Power ON/OFF」行为一致。

#### 5.2.2 GATT 服务

Sony 使用 `8000xxxx-xxxx-FFFF-FFFF-FFFFFFFFFFFF` 形式的 128 位 UUID：

| 服务 | UUID | 特征 | 用途 |
|---|---|---|---|
| **Pairing** | `8000EE00-EE00-FFFF-FFFF-FFFFFFFFFFFF` | `EE01` | 配对/关机命令（社区记录，部分未实测） |
| **Location** | `8000DD00-DD00-FFFF-FFFF-FFFFFFFFFFFF` | `DD01` notify、`DD11` 写位置、`DD21` 读配置、`DD30`/`DD31` 锁定/启用（新固件） | GPS/时间同步 |
| **Remote** | `8000FF00-FF00-FFFF-FFFF-FFFFFFFFFFFF` | `FF01` 写命令、`FF02` notify | BLE 遥控快门/对焦/录像/变焦 |
| **Camera Control** | `8000CC00-CC00-FFFF-FFFF-FFFFFFFFFFFF` | `CC01` notify、`CC02` 控制、`CC05` Wi-Fi 状态、`CC06` SSID、`CC07` 密码 | **Sony App 用于 BLE→Wi-Fi handoff**（社区判断，未公开验证） |

来源：[Hypoxic 的服务表](https://gethypoxic.com/blogs/technical/sony-camera-ble-control-protocol-di-remote-control)、[whc2001 的配对/定位协议](https://github.com/whc2001/ILCE7M3ExternalGps/blob/main/PROTOCOL_EN.md)、[coral/freemote](https://github.com/coral/freemote)。

配对命令（社区记录；长度存在 6/7 字节两种写法，需以真机抓包为准）：

```
EE01 <- 06 08 01 00 00 00 00     // 发起配对（whc2001 记录，7 字节）
EE01 <- 06 08 02 00 00 00 00     // 配对并断开
EE01 <- 03 08 13                 // 关机
```

- [whc2001 PROTOCOL_EN.md](https://github.com/whc2001/ILCE7M3ExternalGps/blob/main/PROTOCOL_EN.md) 记录 7 字节版本，并注明「必须在配对状态发送，否则相机会断开」；
- [Hypoxic](https://gethypoxic.com/blogs/technical/sony-camera-ble-control-protocol-di-remote-control) 记录 6 字节版本，并标注部分命令「untested」。

### 5.3 Sony BLE 遥控：公开且成熟（高置信度）

Sony 的 BLE 遥控协议有多个独立项目逐字节验证：

- `FF01` 写命令，`FF02` 通知状态；
- 命令：半按 `0x0106/0x0107`、全按 `0x0108/0x0109`、录像 `0x010E/0x010F`、AF-ON `0x0114/0x0115`、C1 `0x0120/0x0121`、变焦 `0x0244–0x0247`、对焦 `0x026A–0x026D`；
- 状态：`02 3F 00/20`（对焦丢失/合焦）、`02 A0 00/20`（快门就绪/激活）、`02 D5 00/20`（录像停止/开始）。

来源：[coral/freemote](https://github.com/coral/freemote)、[Hypoxic](https://gethypoxic.com/blogs/technical/sony-camera-ble-control-protocol-di-remote-control)、[jackulau/camctl（A7 V 实测）](https://github.com/jackulau/camctl)。

**但这是「BLE 遥控」，不是「BLE 唤醒 Wi-Fi」**。两者使用不同服务（`FF00` vs `CC00`），且 Hypoxic 明确指出：

> "Camera Control Service is disabled if the 'Bluetooth Rmt Cnt' is activated."

也就是说，**相机菜单里开启「Bluetooth 遥控」会关闭 `CC00` 服务**；要使用 Wi-Fi handoff，必须让相机处于「连接智能手机」模式，而不是「蓝牙遥控器」模式。这一点直接决定了产品交互：不能既想要 BLE 快门，又想要 BLE 唤醒 Wi-Fi，除非做模式切换。

### 5.4 Sony Wi-Fi handoff 的灰区（低置信度）

目前公开资料的状态：

1. **官方能力存在**：Remote Power ON/OFF + Wi-Fi 传图是官方功能。
2. **广播层证据存在**：`0x21` tag 的 `WifiHandoverSupported/Enabled` 位。
3. **GATT 服务表存在**：`CC05` Wi-Fi 状态、`CC06` SSID、`CC07` 密码。
4. **但没有任何公开项目给出「写 `CC02` 的什么命令 → 启动 AP → 读 `CC06`/`CC07`」的完整序列**；Hypoxic 只说「Sony App 用它做 handoff」，并明确很多特征「not confirmed」。
5. **存在闭源第三方 App 的「存在性证明」**：AlphaLuma 的帮助页声称「蓝牙配对后 App 自动让相机开热点，或扫相机 Wi-Fi Direct 二维码」；「通过蓝牙读出热点名和密码，自动连进去」；并列出 α7 V、α7R V 已实测，α7 IV、α7C II、α6700 等用户连接成功。
   — [AlphaLuma 无线连接帮助](https://alphaluma.com/zh-Hans/help/wireless-connection)
   但 AlphaLuma 是闭源商业 App，未公开协议；这只能证明「有人做到了」，不能证明「公开事实足以净室实现」。
6. **Sony 可能还有第二层凭证**：部分机型有「访问认证（Access Authen.）」用户名/密码，显示在相机屏幕上；AlphaLuma 也提到第一次需要输入相机「访问认证信息」屏上的用户名/密码。即使 BLE 能拿到 SSID/密码，也可能还需要用户手动输入这一层。
   — [Sony 支持：Could not establish Wi-Fi connection](https://www.sony.com/electronics/support/articles/CCCA99013)、[AlphaLuma 无线连接帮助](https://alphaluma.com/zh-Hans/help/wireless-connection)

**因此 Sony 的准确结论是**：

- **BLE 遥控 / GPS**：公开、成熟、可净室实现；
- **BLE 唤醒 Wi-Fi**：官方能力存在，但**协议没有公开到可独立复现**；要么依赖闭源 App 的行为做逆向（成本高、法律与固件风险高），要么只能做「扫码/手动 Wi-Fi」；
- **准确表述**：Sony 不是「加密不可行」，而是「公开事实不足以净室实现」；闭源 App 的存在性证明说明物理/工程上可行，但不构成规范依据；
- **不建议**把 Sony 纳入 BLE Wi-Fi 唤醒规范。

### 5.5 Sony 可行性结论

| 子能力 | 可行性 | 建议 |
|---|---|---|
| BLE 遥控快门/对焦/录像 | 高（公开协议 + 多项目验证） | 如未来做「蓝牙快门」可单独立项，不与 Wi-Fi 唤醒捆绑 |
| BLE GPS/时间同步 | 高（`DD00` 公开） | 同上 |
| BLE 唤醒 → Wi-Fi AP + 凭证 | 低（无公开协议；闭源存在性证明） | **明确排除** |
| 扫码/手动 Wi-Fi | 高（官方 Wi-Fi Direct 信息屏/二维码） | 保留为 Sony 的唯一配网路径 |

---

## 6. Android 7–16（API 24–36）BLE 权限与工程代价

> 说明：工单写作「Android 7–15」，但 API 36 对应 Android 16；本节按 API 24–36 覆盖，权限模型的分界线是 API 31 / 33 / 34，而不是营销版本。PhotoSync 当前 `minSdk 24`、`targetSdk 36`、`compileSdk 36`。

### 6.1 权限矩阵

| API 级别 | 扫描（Central） | GATT 连接 / 读写 | 绑定 `createBond()` | 加入相机 Wi-Fi AP | 备注 |
|---|---|---|---|---|---|
| **24–30**（Android 7–11） | `BLUETOOTH` + `BLUETOOTH_ADMIN`（normal）+ **`ACCESS_FINE_LOCATION`**（dangerous，运行时） | `BLUETOOTH` | `BLUETOOTH_ADMIN` | `ACCESS_FINE_LOCATION`（`WifiNetworkSpecifier`/Wi-Fi API） | Android 10–11 后台扫描还需 `ACCESS_BACKGROUND_LOCATION` |
| **31–32**（Android 12–12L） | **`BLUETOOTH_SCAN`**（dangerous，运行时；可加 `neverForLocation`） | **`BLUETOOTH_CONNECT`**（dangerous，运行时） | `BLUETOOTH_CONNECT` | `ACCESS_FINE_LOCATION`（API ≤32 的 Wi-Fi API 仍需要） | 旧权限加 `maxSdkVersion=30`；`BLUETOOTH_SCAN` 加 `neverForLocation` 时系统会过滤部分 BLE beacon |
| **33**（Android 13） | 同上 | 同上 | 同上 | **`NEARBY_WIFI_DEVICES`**（dangerous，运行时；可加 `neverForLocation`） | `BluetoothAdapter.enable()/disable()` 对 target 33+ 恒返回 `false`，必须用系统 `ACTION_REQUEST_ENABLE` 对话框 |
| **34**（Android 14） | 同上 | 同上 | 同上 | 同上 | 后台常驻需 FGS 类型 `connectedDevice` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` |
| **35–36**（Android 15–16） | 同上 | 同上 | 同上 | 同上 | Android 16 改进 bond loss 处理：`ACTION_KEY_MISSING`、`ACTION_ENCRYPTION_CHANGE`；CDM 新增 `removeBond(int)` |

**来源**：

- [Android Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)：API 31+ 的 `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT`/`BLUETOOTH_ADVERTISE`、`neverForLocation`、旧权限 `maxSdkVersion=30`。
- [Android 12 behavior changes — Bluetooth permissions](https://developer.android.com/about/versions/12/behavior-changes-12#bluetooth-permissions)。
- [Android Wi-Fi permissions](https://developer.android.com/develop/connectivity/wifi/wifi-permissions)：Android 13+ 的 `NEARBY_WIFI_DEVICES`，以及 API ≤32 仍需 `ACCESS_FINE_LOCATION`；官方明确提到「Receive AP information out of band, such as through BLE」正是本场景。
- [Android 13 behavior changes — New runtime permission for nearby Wi-Fi devices](https://developer.android.com/about/versions/13/behavior-changes-13)。
- [Android 13 behavior changes — BluetoothAdapter#enable()/disable()](https://developer.android.com/about/versions/13/behavior-changes-13)。
- [Foreground service types — Connected device](https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device)：Android 14+ `connectedDevice` 类型、`FOREGROUND_SERVICE_CONNECTED_DEVICE`，运行时前提包含 `BLUETOOTH_CONNECT`/`SCAN`/`BLUETOOTH_ADVERTISE` 等。
- [Android 16 behavior changes — Improved bond loss handling](https://developer.android.com/about/versions/16/behavior-changes-16)。
- [`BluetoothDevice#createBond()`](https://developer.android.com/reference/android/bluetooth/BluetoothDevice#createBond())：异步、系统 UI 处理确认；API ≤30 需要 `BLUETOOTH_ADMIN`，API 31+ 需要 `BLUETOOTH_CONNECT`。`createBond(int transport)` 的**公开 API 级别是 37**（此前为 `@hide`），所以 API 24–36 无法由 App 指定 transport。

### 6.2 三个最容易踩的版本差异

#### 6.2.1 API 31+ 的「Nearby devices」是一次性权限组

`BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT`、`BLUETOOTH_ADVERTISE`、`NEARBY_WIFI_DEVICES` 都属于 **Nearby devices** 权限组；系统只弹一次「允许访问附近设备」的对话框。用户拒绝一次，BLE 扫描、GATT 连接、Wi-Fi 加入会一起失效。工程上必须：

- 把「附近设备」权限作为**一个整体**做 rationale 与拒绝回退；
- 不要假设用户会分别授予蓝牙/Wi-Fi；
- 在设置页提供「去系统设置」的修复入口。

— 来源：[Android Wi-Fi permissions — Permission is part of the nearby devices group](https://developer.android.com/develop/connectivity/wifi/wifi-permissions)

#### 6.2.2 `neverForLocation` 会过滤部分 BLE beacon

官方原文：

> "If you include `neverForLocation` in your `android:usesPermissionFlags`, some BLE beacons are filtered from the scan results."

Canon/Sony/Nikon 的广播不是 iBeacon/Eddystone 这类定位 beacon（Canon 用服务 UUID，Sony 用 `0x012D` manufacturer data，Nikon 用 `0xDE00` 服务 UUID / `0x0399` manufacturer data），因此**理论上不会被过滤**；但这是系统实现细节，落地前要在目标 ROM 上验证。若不使用 `neverForLocation`，API 31+ 仍可能需要 `ACCESS_FINE_LOCATION`，且用户拒绝定位就扫不到——对「相机配网」这个场景不划算。

#### 6.2.3 Android 16 的 bond loss 处理

Android 16 起，远端 bond 丢失不再由系统静默重配对，而是断开链路、保留本地 bond 并弹系统对话框；App 可通过 `ACTION_KEY_MISSING` 与 `ACTION_ENCRYPTION_CHANGE` 感知。对相机场景尤其重要：

- 用户在相机菜单「删除配对信息」、恢复出厂、换机后，手机侧 bond 会 stale；
- 旧实现常见的 `CBError 14 "Peer removed pairing information"` 类错误会变成可诊断事件；
- 规范必须定义「bond stale → 提示用户在相机与手机两侧都删除配对 → 重新配对」的恢复路径；
- Android 16 还允许通过 CompanionDeviceManager 的 `removeBond(int)` 主动清 bond。

— 来源：[Android 16 behavior changes](https://developer.android.com/about/versions/16/behavior-changes-16)

### 6.3 扫描 / GATT / bonding 的工程要点

| 要点 | 事实 | 工程含义 |
|---|---|---|
| **扫描配额** | AOSP `AppScanStats`：同一 App 30 秒内最多 5 次扫描；单次扫描超过 30 分钟会被降级为 opportunistic | 不要循环 `startScan/stopScan`；用 `ScanFilter` + 单次长扫描或 `PendingIntent` 扫描 |
| **后台扫描** | 官方：App 不在前台也可以扫描/连接，但**进程必须存活**；推荐 `startScan(PendingIntent)` 而不是周期扫描；「Scheduling periodic scans ... is discouraged」 | 若做后台自动导入，需要 FGS + `connectedDevice`；否则只做前台「一键连接」 |
| **屏幕关闭** | Android 8.1 起，**未设置 ScanFilter** 的扫描在熄屏时会暂停；设置 filter 可继续 | 必须用服务 UUID / manufacturer data 过滤，不能裸扫 |
| **扫描超时** | 30 分钟（AOSP 常量）；部分 OEM 5 分钟就降级 | 长连接场景要在超时前重启扫描，或直接连已绑定设备 |
| **GATT 连接** | `BluetoothDevice.connectGatt()`；API 31+ 需要 `BLUETOOTH_CONNECT`；连接是异步的，`autoConnect=true` 会慢且不可靠 | 用 `autoConnect=false` + 明确超时/重试；不要在 `onScanResult` 里直接连 |
| **绑定** | `createBond()` 异步，系统弹确认；**`createBond(int transport)` 直到 API 37 才成为公开 API**（此前是 `@hide`） | API 24–36 只能调用 `createBond()`（内部 `TRANSPORT_AUTO`），**无法强制 LE 或 BR/EDR**；transport 由系统/设备类型决定。Canon（LE-only）通常走 LE；Nikon（双模）可能走 BR/EDR，但不可由 App 保证 |
| **MAC 地址** | Nikon 使用旋转随机 BLE 地址，经典蓝牙地址固定；Canon/Sony 也可能使用随机 BLE 地址 | 不能持久化 BLE MAC 作为唯一键；Nikon 必须用经典蓝牙 discovery 按名字找设备再 `createBond()`；通用键用「相机名称 + 服务 UUID + bond 信息」 |
| **权限被撤销** | Android 12+ 权限可被用户/系统自动重置；Android 16 有 bond loss | 每次连接前检查权限与 bond 状态，失败时给可操作提示 |

来源：

- [Communicate in the background — BLE](https://developer.android.com/develop/connectivity/bluetooth/ble/background)
- [AOSP `AppScanStats.java`](https://android.googlesource.com/platform/packages/apps/Bluetooth/+/refs/heads/android11-release/src/com/android/bluetooth/gatt/AppScanStats.java)（`EXCESSIVE_SCANNING_PERIOD_MS = 30s`、`NUM_SCAN_DURATIONS_KEPT = 5`、`SCAN_TIMEOUT_MS = 30min`）
- [ScanSettings](https://developer.android.com/reference/android/bluetooth/le/ScanSettings)（`SCAN_MODE_OPPORTUNISTIC`、`SCAN_MODE_LOW_POWER` 在非前台被强制）
- [Silicon Labs：Android BLE known issues](https://docs.silabs.com/btmesh/latest/bluetooth-mesh-for-android-and-ios-adk/04-resources)（8.1 熄屏暂停未过滤扫描；二次来源，置信度中）
- [AltBeacon `CycledLeScanner` 注释](https://github.com/AltBeacon/android-beacon-library/blob/master/lib/src/main/java/org/altbeacon/beacon/service/scanner/CycledLeScanner.java)（OEM 把 30 分钟缩短到 5 分钟；二次来源，置信度中）

### 6.4 工程量级估算（非排期承诺）

> 假设：已有可用的 Wi-Fi 传输层（PTP/IP 或 CCAPI）；若没有，见 6.5。估算为「达到可发布质量」的工程量级，不是人日承诺。

| 工作项 | Canon | Nikon | Sony |
|---|---|---|---|
| 权限/设置/引导/回退 UX | S（~1 周） | S–M | S |
| GATT 框架（扫描、连接、bond、队列、超时、取消、重试、状态机） | M（~2 周） | M–L | M |
| 厂商协议适配 | S–M（~1–2 周） | L（~3–5 周：Blowfish + BR/EDR bond + 经典 discovery + 加密配置 + 旋转地址 + transport 不可控 + 22–30 秒重连） | XL（~4–8+ 周逆向，不确定） |
| 机型回归（每品牌 2–3 台） | M（~1–2 周） | L（~2–3 周） | L |
| 维护/固件漂移 | 中 | 高 | 极高 |
| **合计量级** | **M（约 4–6 周）** | **L–XL（约 7–11 周）** | **XL（不建议）** |

这些估算刻意排除了「Wi-Fi 传输层」；如果 PhotoSync 还没有 Wi-Fi 导入能力，BLE 唤醒的投入会被传输层淹没。

### 6.5 隐藏成本：Wi-Fi 传输层才是大头

BLE 只负责「让相机开 AP + 给凭证」。之后要真正导入照片，还需要：

- **Canon**：BLE 唤醒进入的「Connect to smartphone」模式使用 **Canon 私有 PTP/IP 服务**（Camera Connect 那一条 lane），与「Remote control (EOS Utility)」模式的 PTP/IP 操作集/发现服务不同。两者都需要 Init Command/Event、OpenSession、Canon 私有 opcode（`0x9114` SetRemoteMode、`0x9115` SetEventMode、`0x9116` GetEvent 等），但**智能手机模式的完整操作集没有公开文档**，需要真机抓包/对照 Camera Connect。CCAPI 是第三条 Wi-Fi lane（Advanced connection，HTTP 默认 8080，需相机端激活与可选的用户认证），**不能假定 BLE 唤醒后 CCAPI 自动可用**。
  — [Canon CCAPI 操作指南（PDF）](https://downloads.canon.com/sdk/CameraControlAPI_OperationGuide_EN.pdf)、[Canon CCAPI 开发者入口](https://asia.canon/en/campaign/developerresources/camera/cap)、[PTP/IP 配对与初始化（Julian Schroden）](https://julianschroden.com/post/2023-05-10-pairing-and-initializing-a-ptp-ip-connection-with-a-canon-eos-camera/)
- **Nikon**：PTP/IP（Tagalong 已实现列表/缩略图/下载）。
  — [Tagalong README](https://github.com/mbartsch/tagalong)
- **Sony**：Wi-Fi 传输通常走 PTP/IP（官方 Camera Remote SDK 为 ISO-PTP；第三方项目多用 PTP/IP），需按机身确认。
  — [Sony Camera Remote SDK](https://support.d-imaging.sony.co.jp/app/sdk/en/)

如果 PhotoSync 的 Wi-Fi 导入尚未实现，那么 **BLE 唤醒的 ROI 必须把 PTP/IP 客户端的 4–8 周也计入**；否则就是「只做了门铃，没建门」。

---

## 7. 与「扫码配网」的投入产出比

### 7.1 两条路径的本质差异

| 维度 | 扫码/手动 Wi-Fi | BLE 唤醒 + 凭证 |
|---|---|---|
| 用户动作 | 打开相机菜单 → 显示 SSID/密码/二维码 → 手机扫码/输入 | 首次：相机菜单配对 + 手机确认；之后：App 内一键 |
| 相机状态 | 必须开机并进入 Wi-Fi 菜单 | Canon/Sony 官方支持关机唤醒；Nikon 仅证实待机重连，未证实关机唤醒 |
| 权限 | 相机权限/本地网络（iOS）；Android 只需 Wi-Fi 相关 | BLE 扫描/连接 + Wi-Fi 附近设备（Android 12/13+） |
| 系统配对 | 无 | 有；系统弹窗、bond 管理、bond 丢失恢复 |
| 厂商协议 | 标准 Wi-Fi；二维码只是凭证载体 | 每家私有 GATT；固件漂移 |
| 机型覆盖 | 只要相机能显示凭证，几乎全覆盖 | 仅经过验证的机型/固件 |
| 失败模式 | 用户可重试；失败原因直观 | bond 丢失、厂商 App 占用、BLE 被关、相机休眠、权限被拒 |
| 工程量级 | S | M（Canon）/ L–XL（Nikon/Sony） |
| 适用场景 | 首次配网、借来的相机、旧机型 | 高频用户、相机在包里、需要「无感导入」 |

> 注：Canon 手册里的二维码主要用于安装 Camera Connect；Wi-Fi 凭证是相机屏幕上的 SSID/密码文本。是否有机型直接显示「凭证二维码」需按机型确认。Sony 的 Wi-Fi Direct 信息屏可以切到 QR Code（见 AlphaLuma 说明），Nikon SnapBridge 的配对也有二维码流程；不同机型不一致，不能假设「所有相机都能扫码配网」。

### 7.2 什么时候 BLE 才有正收益

BLE 唤醒只有在同时满足以下三条时才有正收益：

1. **Wi-Fi 导入是已承诺的路线图**（否则 BLE 只是孤立能力）；
2. **目标用户高频使用无线导入**，且「从包里拿出相机 → 开菜单 → 扫码」的摩擦是真实痛点；
3. **只做协议最完整、壁垒最低的那一家**（Canon），而不是三家一起上。

反之：

- 如果用户主要用 USB 导入，BLE 唤醒的收益接近 0；
- 如果只做「首次配网」，扫码更便宜、更稳、覆盖更广；
- 如果为了「支持三家」而做 Nikon/Sony 的逆向，维护成本会超过产品收益。

### 7.3 建议的产品分层

```
Layer 0（基线，所有厂商）：USB PTP（现有）
Layer 1（通用无线，所有厂商）：扫码/手动 Wi-Fi + PTP/IP（若做无线导入）
Layer 2（可选加速，仅 Canon）：BLE 唤醒 + 自动拿凭证 + 自动加入 AP
Layer 3（不建议 v1）：Nikon BLE（双栈 + Blowfish）
Layer 4（明确排除）：Sony BLE Wi-Fi handoff
```

**结论**：BLE 是 Layer 2 的「锦上添花」，不是 Layer 1 的替代。先把 Layer 1 做扎实，再考虑 Canon 的 Layer 2。

---

## 8. 规范建议（可直接落地）

### 8.1 能力建模

建议在领域层定义**能力标志**，而不是把「厂商」写死到 UI：

```kotlin
// 示意，不是实现代码
enum class CameraWakeCapability {
    NONE,           // 只能扫码/手动
    BLE_WAKE_WIFI,  // Canon：BLE 唤醒 + 凭证 + 启动 AP
    BLE_WAKE_WIFI_EXPERIMENTAL // 预留位：v1 不启用（Nikon 观察名单）
}
```

配套的端口接口（六边形架构意义上的 port）：

```kotlin
interface CameraWifiProvisioner {
    val capability: CameraWakeCapability
    suspend fun wakeAndGetCredentials(device: CameraIdentity): WifiCredentials
}
```

约束：

- `WifiCredentials` 是**敏感 DTO**：`toString()` 必须脱敏；不得进入日志、崩溃上报、分析事件；
- 所有厂商适配器实现同一个 port，UI 不感知 GATT/Blowfish；
- 失败必须返回**可分类的错误**（权限拒绝、bond 丢失、相机未响应、厂商 App 占用、固件不支持），而不是吞异常；
- 任何 BLE 失败都自动回退到扫码/手动路径，且保留用户已输入的状态。

### 8.2 纳入 / 排除清单

| 厂商/能力 | 规范状态 | 范围 | 前置条件 | 验收口径 |
|---|---|---|---|---|
| **Canon EOS R/M：BLE 唤醒 Wi-Fi** | **纳入（可选，Tier A）** | 「Connect to smartphone」智能手机模式；不含 BR-E1 遥控模式 | Camera Connect 式智能手机 Wi-Fi 传输层已验证；目标机型 PoC 通过 | 关机/待机状态下，App 能在 30 秒内拿到 SSID/密码并加入 AP；失败可回退扫码 |
| **Canon：BLE 快门** | 不纳入本能力 | 独立能力 | — | 不在本工单范围 |
| **Nikon Z/DSLR：BLE 唤醒 Wi-Fi** | **暂缓（Tier B，观察名单）** | SnapBridge 智能设备模式；不含 Coolpix | 单独立 ADR；3 台真机；双栈 bond 方案确定；接受「不能唤醒机身」 | 仅 D780/Z7 II 级证据，不足以承诺 |
| **Nikon：BLE GPS/时间** | 不纳入 | 独立能力 | — | 不在本工单范围 |
| **Sony：BLE Wi-Fi handoff** | **明确排除（Tier C）** | — | — | 无公开协议；闭源 App 存在性证明不算规范依据 |
| **Sony：BLE 遥控/GPS** | 不纳入 | 独立能力 | — | 不在本工单范围 |
| **所有厂商：扫码/手动 Wi-Fi** | **基线，必须保留** | 全机型 | — | 作为 BLE 失败的回退路径 |

### 8.3 验收标准（Canon Tier A）

1. **首次配对**：App 引导用户在相机菜单进入「Connect to smartphone → Pair via Bluetooth」，App 侧 `createBond()`；相机端按 OK；App 收到 bond 成功。
2. **握手**：写 `0xf108` 设备名 → 等 `02`；写 `0xf104` 设备 ID/名称/类型；写 `0xf204 0x0a`；读 `0xf20a`/`0xf20e`；写 `0xf104 0x01` 结束握手；写 `0xf204 0x01` 启动 AP。
3. **唤醒**：若相机处于 suspend，先写 `0xf307 0x03`，再执行第 2 步。
4. **加入 AP**：用 `WifiNetworkSpecifier`（API 29+）或 `WifiNetworkSuggestion`（API 29+，需用户批准）加入；Android 13+ 检查 `NEARBY_WIFI_DEVICES`；API ≤32 检查 `ACCESS_FINE_LOCATION`。
5. **失败回退**：任何一步超时/失败 → 提示「改用扫码/手动 Wi-Fi」，并保留相机型号与错误码（不含凭证）。
6. **清理**：连接结束后释放 GATT、停止扫描、清空内存中的 SSID/密码；不把凭证写入 Room/SharedPreferences。
7. **冲突处理**：检测到 Camera Connect 已占用 BLE（相机不广播/连接失败）时，提示用户关闭 Camera Connect 或删除其配对。
8. **bond 丢失**：Android 16 的 `ACTION_KEY_MISSING` / 旧版的 `ACTION_BOND_STATE_CHANGED` → 引导用户在相机与手机两侧删除配对后重配。

### 8.4 测试矩阵（最低要求）

| 品牌 | 机型 | 固件 | 场景 | 必须验证 |
|---|---|---|---|---|
| Canon | EOS M6（协议基线） | 最新 | 开机/待机/关机；首次配对/重连 | SSID/密码读取、AP 启动、BLE 断开时机 |
| Canon | EOS R6 或 R6 Mark II | 最新 | 同上 | R 系 `0xf204` 序列是否一致 |
| Canon | EOS RP（可选） | 最新 | 同上 | 跨代际差异 |
| Nikon（若立项） | D780 | 最新 | 开机/待机/熄屏/关机；SnapBridge 已禁用 | BLE 认证、经典 discovery + bond、解密凭证、AP 启动；确认「熄屏时不能唤醒」 |
| Nikon（若立项） | Z7 II 或 Z6 III | 最新 | 同上 | 跨机型差异；熄屏重连耗时 |
| Sony（仅参考） | A7 V / A7R V | 最新 | 配对/唤醒 | 仅验证官方 Remote Power ON/OFF 行为，不做协议承诺 |

### 8.5 安全与隐私要求

- **凭证不落盘**：SSID/密码只存在于内存，连接成功后立即清零；不写日志、不写崩溃上报、不写分析事件。
- **最小权限**：只申请 BLE 扫描/连接与 Wi-Fi 加入所需权限；`ACCESS_FINE_LOCATION` 仅在 API ≤32 且 Wi-Fi API 强制要求时声明（`maxSdkVersion=32`），API 33+ 改用 `NEARBY_WIFI_DEVICES`；`BLUETOOTH_SCAN` 加 `neverForLocation`。
- **用户可见**：后台扫描/连接必须有 FGS 通知（Android 14+ `connectedDevice`），不得静默常驻。
- **多用户/多设备**：相机 bond 与凭证按「相机身份」隔离；切换相机时清理上一个会话的状态；不共享可变全局。
- **失败安全**：BLE 失败不得降级为「不安全的开放 Wi-Fi」或跳过用户确认；不得自动连接未知 SSID。
- **合规**：只在用户主动触发的「连接相机」流程中扫描；不做持续位置推断；遵守 Google Play 的附近设备/前台服务政策。

---

## 9. 风险登记

| # | 风险 | 影响 | 可能性 | 缓解 | 状态 |
|---|---|---|---|---|---|
| R1 | Canon R 系 `0xf204` 序列与 M6 不同 | 功能在目标机型失效 | 中 | 目标机型 HCI snoop PoC；失败回退扫码 | 未验证 |
| R2 | Canon 只允许一个 BLE 设备，Camera Connect 占用 | 连接失败 | 高 | 检测 + 引导关闭 Camera Connect/删除配对 | 已知 |
| R3 | Nikon 双栈 bond 在 Android 上不稳定 | 认证后无法启动 AP | 高 | 仅 D780/Z7 II 级灰度；清晰失败态；不承诺全系 | 已知 |
| R4 | Nikon Blowfish/字段布局版本差异 | 解密失败/认证失败 | 中 | 抓包对照；不写死字段；机型白名单 | 未验证 |
| R4b | Nikon BLE 不能唤醒机身；熄屏重连 22–30 秒 | 「唤醒 Wi-Fi」价值不成立；用户体验差 | 高（社区实测） | 不承诺关机唤醒；只支持相机清醒时启动 AP；UI 明确提示「请半按快门」 | 已知 |
| R5 | Sony CC 服务需要未知认证 | 无法启动 AP/读凭证 | 高 | 排除；仅扫码 | 已决策 |
| R6 | Android 16 bond loss 导致旧 bond 失效 | 连接失败/反复重配 | 中 | 监听 `ACTION_KEY_MISSING`；提供清 bond 指引 | 已知 |
| R7 | `neverForLocation` 过滤相机广播 | 扫描不到 | 低 | 目标 ROM 验证；必要时改用 `ACCESS_FINE_LOCATION` 并说明理由 | 未验证 |
| R8 | 后台扫描被 OEM 降级/杀死 | 自动导入失效 | 高 | 只做前台一键连接；后台用 FGS + PendingIntent 扫描 | 已知 |
| R9 | 相机固件升级改变 UUID/命令 | 功能失效 | 中 | 版本探测 + 能力缓存 + 回退；CI 无法覆盖真机，需人工回归 | 长期 |
| R10 | 逆向协议的法律/条款风险 | 下架/法律风险 | 低–中 | 只用公开事实、不复制代码、保留来源与许可；必要时咨询法务 | 长期 |
| R11 | 凭证泄露（日志/崩溃） | 隐私/安全事件 | 中 | DTO 脱敏、日志审查、禁止持久化 | 规范要求 |
| R12 | Wi-Fi 传输层缺失导致 BLE 无价值 | ROI 为负 | 高 | 先做 Layer 1；BLE 作为 Layer 2 | 路线图依赖 |
| R13 | API 24–36 无法强制 BLE/BR/EDR transport | Canon 可能走错 transport；Nikon 的经典 bond 不可保证 | 中 | 目标机型验证 `createBond()` 的 auto 行为；必要时按设备类型/地址引导；API 37+ 再用 `createBond(transport)` | 未验证 |

---

## 10. 未验证项与后续实验

1. **Canon EOS R6/R6 II 的 `0xf204` 端到端**：用 Camera Connect 的 HCI snoop 对照「写 `0x0a` → 读 `0xf20a`/`0xf20e` → 写 `0x01`」是否完全一致；确认 BLE 断开时机与 AP 启动时延。
2. **Canon 关机唤醒的边界**：物理断电/换电池后 BLE 是否仍广播；「电源开关 OFF」与「自动关机」是否都可由 `0xf307 0x03` 唤醒。
3. **Nikon 关机 Wi-Fi**：在 D780/Z7 II 上，相机「关机」但 BLE 仍广播时，写 `0x2005 0x01` 是否能启动 AP；与「send while off」设置的关系。
4. **Nikon 字段布局**：用 HCI 抓包确认 17 字节是 `8+8` 还是 `8+4+4`；确认 Blowfish 会话密钥派生细节。
5. **Sony CC 服务**：用 Creators' App 的 HCI snoop 观察 `CC02` 写入序列、`CC05/CC06/CC07` 读取权限、是否需要额外认证；在未获得明确公开事实前不投入实现。
6. **Android 16 bond loss**：在 Pixel/三星/小米上验证 `ACTION_KEY_MISSING` 的广播差异；确认相机端删除配对后的恢复流程。
7. **`neverForLocation` 兼容性**：在目标 ROM 上验证 Canon/Sony/Nikon 广播是否被过滤；记录厂商/系统版本。
8. **后台策略**：验证 `startScan(PendingIntent)` 在目标 ROM 上的唤醒率；评估是否值得做「相机在范围内自动提示」。
9. **Wi-Fi 传输层**：确认 Canon 智能手机模式 AP 暴露的是 PTP/IP 还是 CCAPI；确认 Nikon D780/Z7 II 的 PTP/IP 对象列表/缩略图/下载性能；确认 Sony 是否只支持 PTP/IP。

---

## 11. 参考来源

### 11.1 厂商官方

1. Canon EOS R6 手册 — Connecting to a Smartphone：https://cam.start.canon/en/C004/manual/html/UG-06_Network_0040.html
2. Canon EOS R6 手册 — Wi-Fi/Bluetooth Connection：https://cam.start.canon/en/C004/manual/html/UG-06_Network_0030.html
3. Canon EOS R6 Mark III 手册 — Using Camera Control API (CCAPI)：https://cam.start.canon/en/C022/manual/html/UG-07_Network_0080.html
4. Canon CCAPI Operation Guide（PDF）：https://downloads.canon.com/sdk/CameraControlAPI_OperationGuide_EN.pdf
5. Canon Developer Resources — Camera API Package（EDSDK & CCAPI）：https://asia.canon/en/campaign/developerresources/camera/cap
6. Nikon SnapBridge 官方产品页：https://imaging.nikon.com/imaging/lineup/software/snapbridge/
7. Nikon SnapBridge Help — Connection Issues：https://nikonimglib.com/snbr/onlinehelp/en/connection_issues_48.html
8. Nikon SnapBridge Help — Bluetooth Pairing：https://www.nikonimglib.com/snbr/onlinehelp/en/bluetooth_pairing_4.html
9. Sony Imaging Edge Mobile — Transferring while the camera is off（Camera Remote Power ON/OFF）：https://support.d-imaging.sony.co.jp/app/iemobile/en/instruction/6_1_remote_power.php
10. Sony DSC-RX0M2 Help Guide — Turning the camera on/off from a smartphone using the Bluetooth function：https://helpguide.sony.net/dsc/1910/v1/en/contents/TP0002088227.html
11. Sony Camera Remote SDK：https://support.d-imaging.sony.co.jp/app/sdk/en/
12. Sony Camera Remote SDK API Reference — Compatibility（官方 API Reference 的公开镜像）：https://amarburg.github.io/sony_remote_camera_sdk/other/compatibility.html
13. Sony Camera Remote SDK API Reference — Environment Setup（官方 API Reference 的公开镜像）：https://amarburg.github.io/sony_remote_camera_sdk/other/environment_setup.html
14. Sony 支持 — [Creators' App] Could not establish Wi-Fi connection：https://www.sony.com/electronics/support/articles/CCCA99013
15. Sony Creators' App Help — Connecting the camera via an access point：https://helpguide.sony.net/di-app/ca/v1/en/contents/CA_ap_connect.html

### 11.2 Canon 社区实测/协议文档

16. 3bl3gamer/canon-bluetooth-control（**无许可证，仅引用事实**）：https://github.com/3bl3gamer/canon-bluetooth-control
17. 3bl3gamer `main.js`（Web Bluetooth 过滤/服务）：https://github.com/3bl3gamer/canon-bluetooth-control/blob/master/main.js
18. Ian Douglas Scott — Reverse engineering the Canon T7i's Bluetooth：https://iandouglasscott.com/2017/09/04/reverse-engineering-the-canon-t7i-s-bluetooth-work-in-progress/
19. Ian Douglas Scott — Canon DSLR Bluetooth Remote Protocol：https://iandouglasscott.com/2018/07/04/canon-dslr-bluetooth-remote-protocol/
20. robot9706/CanonBLEIntervalometer（**无许可证，仅引用事实**）：https://github.com/robot9706/CanonBLEIntervalometer
21. gkoh/furble（MIT）：https://github.com/gkoh/furble
22. Furble 支持机型/能力表：https://github.com/gkoh/furble#supported-cameras
23. Furble `CanonEOSSmart.cpp`：https://github.com/gkoh/furble/blob/master/lib/furble/CanonEOSSmart.cpp
24. jerroder/remote-lens（MIT）：https://github.com/jerroder/remote-lens
25. Julian Schroden — Pairing and Initializing a PTP/IP Connection with a Canon EOS Camera：https://julianschroden.com/post/2023-05-10-pairing-and-initializing-a-ptp-ip-connection-with-a-canon-eos-camera/

### 11.3 Nikon 社区实测/协议文档

26. attilaolah — SnapBridge UUID gist：https://gist.github.com/attilaolah/d5daddbc76a9600039a4541604bcab61
27. attilaolah/birdcam（MIT）：https://github.com/attilaolah/birdcam
28. birdcam `nikon/coolpix` 文档：https://pkg.go.dev/github.com/attilaolah/birdcam/nikon/coolpix
29. birdcam `a900.go`（认证/SetWiFi）：https://github.com/attilaolah/birdcam/blob/main/nikon/coolpix/a900.go
30. birdcam `a900_connection.go`（Wi-Fi 配置解密）：https://github.com/attilaolah/birdcam/blob/main/nikon/coolpix/a900_connection.go
31. lilting — Investigating PC Control for the Nikon COOLPIX A1000：https://lilting.ch/en/articles/nikon-coolpix-a1000-pc-connection
32. mbartsch/tagalong（Apache-2.0）：https://github.com/mbartsch/tagalong
33. hurui200320/nsg（**AGPL-3.0，禁止复制代码**）：https://github.com/hurui200320/nsg
34. 天空 Blond — 用 ESP32 替代尼康 SnapBridge（协议篇）：https://skyblond.info/archives/1115.html

### 11.4 Sony 社区实测/协议文档

35. Hypoxic — Sony Camera BLE Control Interface：https://gethypoxic.com/blogs/technical/sony-camera-ble-control-protocol-di-remote-control
36. whc2001/ILCE7M3ExternalGps — PROTOCOL_EN.md（**无许可证，仅引用事实**）：https://github.com/whc2001/ILCE7M3ExternalGps/blob/main/PROTOCOL_EN.md
37. coral/freemote（Apache-2.0）：https://github.com/coral/freemote
38. jackulau/camctl（MIT）：https://github.com/jackulau/camctl
39. finfinack/alphaloc（Apache-2.0）：https://github.com/finfinack/alphaloc
40. AlphaLuma — 无线连接帮助（闭源第三方，存在性证明）：https://alphaluma.com/zh-Hans/help/wireless-connection

### 11.5 Android 官方文档 / AOSP

41. Bluetooth permissions：https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
42. Android 12 behavior changes — Bluetooth permissions：https://developer.android.com/about/versions/12/behavior-changes-12#bluetooth-permissions
43. Wi-Fi permissions（`NEARBY_WIFI_DEVICES`）：https://developer.android.com/develop/connectivity/wifi/wifi-permissions
44. Android 13 behavior changes：https://developer.android.com/about/versions/13/behavior-changes-13
45. Foreground service types — Connected device：https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device
46. Android 16 behavior changes (apps targeting 16)：https://developer.android.com/about/versions/16/behavior-changes-16
47. `BluetoothDevice#createBond()`：https://developer.android.com/reference/android/bluetooth/BluetoothDevice#createBond()
48. Communicate in the background — BLE：https://developer.android.com/develop/connectivity/bluetooth/ble/background
49. AOSP `AppScanStats.java`：https://android.googlesource.com/platform/packages/apps/Bluetooth/+/refs/heads/android11-release/src/com/android/bluetooth/gatt/AppScanStats.java
50. `ScanSettings`：https://developer.android.com/reference/android/bluetooth/le/ScanSettings
51. AOSP — Bluetooth Low Energy（location/scanning）：https://source.android.com/docs/core/connect/bluetooth/ble

### 11.6 二次来源（仅用于补充，置信度中）

52. Silicon Labs — Android BLE known issues：https://docs.silabs.com/btmesh/latest/bluetooth-mesh-for-android-and-ios-adk/04-resources
53. AltBeacon `CycledLeScanner` 注释（OEM 扫描超时差异）：https://github.com/AltBeacon/android-beacon-library/blob/master/lib/src/main/java/org/altbeacon/beacon/service/scanner/CycledLeScanner.java
54. Android Issue Tracker — Android 16 work profile + `neverForLocation`：https://issuetracker.google.com/issues/438364199
55. 同仓库并行调研（内部交叉参考，不作为一手来源）：`docs/research/2026-11-29-vendor-wifi-ptpip-compatibility.md`、`docs/research/2026-11-29-ptpip-wire-protocol-and-event-channel.md`

---

## 附录 A：三家协议速查

### A.1 Canon（EOS M6 基线）

```
Service 00010000-0000-1000-0000-d8492fffa821  (Handshake)
  00010006 (f108) W/N  01+name -> notify 02 OK / 03 Cancel
  0001000a (f104) W    03+16B deviceId | 04+name | 05+type | 01 finish
Service 00020000-0000-1000-0000-d8492fffa821  (Wi-Fi AP)
  00020002 (f204) W/N  0a -> populate creds; 01 -> start AP + BLE disconnect
  00020003 (f207) N    0103 = AP started
  00020004 (f20a) R    SSID
  00020006 (f20e) R    8-digit password
Service 00030000-0000-1000-0000-d8492fffa821  (Power/Mode)
  00030010 (f307) W    03 = wake from suspend; 05 = suspend
```

### A.2 Nikon（LSS）

```
Service 0000DE00-3DD4-4255-8D62-6DC7B9BD5561
  2000 Authentication (17-byte stages, Blowfish)
  2001 PowerControl (read 03 = VALID_WAKE; write semantics unverified)
  2004 ConnectionConfiguration (encrypted SSID/password/security)
  2005 ConnectionEstablishment (write 01 = start Wi-Fi AP)
  2006 CurrentTime
  2007 LocationInformation
  200B SerialNumber
  (Classic BR/EDR secure bond required for Wi-Fi AP)
```

### A.3 Sony（Alpha）

```
Adv: 2d 01 | 03 00 | 64 | 00 | model(2) | tag22 | tag21
Services:
  8000EE00-EE00-FFFF-FFFF-FFFFFFFFFFFF  Pairing (EE01)
  8000DD00-DD00-FFFF-FFFF-FFFFFFFFFFFF  Location (DD01/DD11/DD21/DD30/DD31)
  8000FF00-FF00-FFFF-FFFF-FFFFFFFFFFFF  Remote  (FF01 write / FF02 notify)
  8000CC00-CC00-FFFF-FFFF-FFFFFFFFFFFF  Camera Control (CC01/CC02/CC05/CC06/CC07)
    - CC06 SSID, CC07 password: service table only; activation sequence not public
```

---

## 附录 B：Android 权限清单示意（仅权限，不是实现代码）

> 目标：`targetSdk 36`、`minSdk 24`。具体是否申请 `ACCESS_FINE_LOCATION` 取决于是否在 API ≤32 上使用 Wi-Fi API 加入相机 AP。

```xml
<!-- API ≤30 的旧蓝牙权限 -->
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />

<!-- API 31+ 的附近设备权限 -->
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
                 android:usesPermissionFlags="neverForLocation" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />

<!-- API ≤32 的 Wi-Fi 加入仍需要精确定位；API 33+ 用 NEARBY_WIFI_DEVICES -->
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"
                 android:maxSdkVersion="32" />
<uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
                 android:usesPermissionFlags="neverForLocation" />

<!-- 仅当做后台常驻自动导入时需要 -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
```

> 注意：`BLUETOOTH_ADVERTISE` 只在手机作为外设广播时需要；PhotoSync 作为 Central 不需要。

---

## 附录 C：来源许可证与清洁室边界

| 来源 | 许可证 | 可否复用代码 | 本文用法 |
|---|---|---|---|
| `gkoh/furble` | MIT | 可以（保留声明） | 协议事实；Nikon 双栈限制 |
| `attilaolah/birdcam` | MIT | 可以（保留声明） | Nikon LSS 事实；Wi-Fi 配置解密 |
| `mbartsch/tagalong` | Apache-2.0 | 可以（保留 NOTICE） | Android Nikon 端到端证据 |
| `jerroder/remote-lens` | MIT | 可以 | Canon R 系 BLE 证据 |
| `coral/freemote` | Apache-2.0 | 可以 | Sony BLE 遥控事实 |
| `finfinack/alphaloc` | Apache-2.0 | 可以 | Sony 定位/广播事实 |
| `jackulau/camctl` | MIT | 可以 | Sony BLE 遥控在 A7 V 的实测 |
| `hurui200320/nsg` | **AGPL-3.0** | **不可以**（与 MIT 仓库不兼容） | 仅作「Android 可配对」的存在性参考 |
| `3bl3gamer/canon-bluetooth-control` | **无许可证** | **不可以** | 仅引用协议事实 |
| `robot9706/CanonBLEIntervalometer` | **无许可证** | **不可以** | 仅引用协议事实 |
| `whc2001/ILCE7M3ExternalGps` | **无许可证** | **不可以** | 仅引用协议事实 |
| Sony/Canon/Nikon 官方文档 | 厂商版权 | 不可以复制大段文本/代码 | 引用行为描述与链接 |

**清洁室操作建议**：

1. 实现者只读本文的「协议事实表」与官方行为描述，不打开第三方源码；
2. 如需复用 MIT/Apache 的常量表（例如 Nikon Blowfish key/salt），由法务/维护者确认 NOTICE 与归属；
3. 在 ADR 中记录「协议事实来源」与「未复制代码」的声明；
4. 不把厂商 App 的反编译代码、固件镜像、HCI 抓包原始数据提交到仓库。

---

## 附录 D：决策记录（建议写入 ADR）

**ADR 草案：相机 BLE 唤醒 Wi-Fi 的能力边界**

- **背景**：Canon 官方支持关机 Wi-Fi 连接且有公开 GATT 协议；Nikon 协议公开但需双栈绑定 + Blowfish；Sony 官方能力存在但协议未公开。
- **决策**：
  1. 仅在 Canon EOS R/M 的「智能手机模式」实现 `ble_wifi_wake`，作为可选加速路径；
  2. Nikon 暂缓，列入观察名单；
  3. Sony 明确排除 BLE Wi-Fi 唤醒；
  4. 扫码/手动 Wi-Fi 永远是基线回退。
- **后果**：
  - 正向：Canon 用户可以「相机在包里」一键导入；不需要三家逆向；
  - 负向：Nikon/Sony 用户仍需扫码；Canon 功能受机型/固件/Camera Connect 冲突影响；
  - 技术债：Canon R 系的 `0xf204` 序列需真机验证；Wi-Fi 传输层仍是独立大工程。
- **复查条件**：Nikon 出现 3 台以上机型的稳定 Android 实现；Sony 公开 CC 服务协议；或 PhotoSync 的 Wi-Fi 导入成为核心功能。

---

**文档结束。**
