# PTP 机型排障的关键观测字段与 Android USB 采集约束

**日期**: 2026-11-30
**状态**: 调研（对应 GitHub issue #39，地图 #37）

本文只回答「要定位各机型 USB/PTP 连接与同步问题，必须观测什么、Android 允许多观测什么、观测结果怎么送出去」，不做采集架构或 UI 方案设计。所有结论尽量落在四类一手材料上：

1. **协议标准**：PIMA 15740:2000（PTP 1.0，CIPA/PIMA 公开 PDF 副本，下称 PIMA）与 USB *Still Image Capture Device Definition 1.0*（USB-IF，2000-07-11，下称 SIC）；
2. **参考实现源码**：`gphoto/libgphoto2`（commit `f089f1c0f7cbe88fce5798237103f19636c53df7`，2026-11-29）的 `camlibs/ptp2/` 与 `libgphoto2_port/libusb1/libusb1.c`；
3. **Android 平台源码**：AOSP `android15-release`（`UsbDevice` / `UsbManager` / `UsbDeviceConnection` / `UsbSerialReader` / `UsbHostManager` / `UsbUserPermissionManager` / `PendingIntentRecord` / `Intent`），以及 `frameworks/base/mime/java-res/android.mime.types`；
4. **Android 官方文档与行为变更**：API 参考、USB host 指南、FileProvider / SAF / Sharesheet 文档、Android 12–15 行为变更页。

二手材料（厂商 App 行为、国产 ROM 实测、博客）只作旁证，承重结论逐条标注其能否由一手材料直接支持。

> 仓库现状基线：`app/src/main/java/cn/devcxl/photosync/ptp/`（`UsbPtpTransport`、`PtpSession`、`PtpDeviceInfo`、`PtpCameraInitializer`、`PtpUsbRecovery`、`CameraDetector`、`CameraTraits`）。当前 `targetSdk = 36`、`minSdk = 24`（`app/build.gradle:9-14`），因此 Android 12/13/14 的 target 化变更全部生效。

---

## 1. 结论摘要

1. **最小充分观测集可以分成三层，且不随机型变化**：USB 枚举快照（描述符与端点拓扑）、PTP 事务流水（opcode / TransactionID / ResponseCode / 参数 / 耗时 / 数据相长度）、`DeviceInfo` 全表（PIMA 5.5.1 Table 6 共 14 项）。三层各自能排除一类故障：枚举层排除“认错接口/端点”，事务层排除“哪一步被相机拒绝”，`DeviceInfo` 层解释“相机自己声明支持什么”。
2. **`SessionAlreadyOpen 0x201E` 不是死胡同，它本身带诊断信息**：PIMA 10.4.2 规定单会话设备的响应参数 1 必须回填“已打开会话的 SessionID”；libgphoto2 则把 0x201E 直接当成功继续（`library.c:9993`），完全不 `CloseSession`。两种策略都依赖“记录响应参数”，当前仓库没有记录。
3. **恢复能力的上限由 SIC 规定**：端点 STALL 后，主机要先用 `GetDeviceStatus 0x67` 查出原因与端点号，再 `ClearFeature(ENDPOINT_HALT)`，最后轮询到 `0x2001 OK`（SIC 7.2.1.1）。libgphoto2 的补充实测是：类 `DeviceReset 0x66` 会被部分设备拒绝，被拒后必须做**真实 USB reset + 500 ms 重新枚举**，否则“每次读都晚一个事务”的错位无法清除（`library.c:10006-10030`）。
4. **`DeviceInfo` 是机型兼容判断的主证据**：`VendorExtensionID` 决定厂商扩展命名空间（Canon/Nikon/Sony/Panasonic 私有 opcode 集），`FunctionalMode` 说明当前是否处于睡眠/厂商模式，`OperationsSupported` 里的 `0x1002/0x1003/0x100B` 决定握手与删除策略。libgphoto2 在连接时会把这份表**整表打印**（`library.c:142-167`），并依据 `Manufacturer` 字符串反推厂商扩展（`library.c:295-315`）。
5. **Android 侧真正的授权红线只有一条字符串属性**：`UsbDevice.getSerialNumber()` 在 `targetSdk >= 29` 且未授权时抛 `SecurityException`（`UsbDevice.java:147-162`、`UsbSerialReader.java:71-111`、官方 API 参考）。`manufacturerName` / `productName` / `version` / 全部描述符与接口/端点属性都是枚举期缓存，未授权可读；`rawDescriptors` 则只能从已打开的 `UsbDeviceConnection` 取。
6. **未授权时不要期望异常**：`UsbManager.openDevice()` 把系统抛出的 `SecurityException` 吞掉并返回 `null`（`UsbManager.java:867-883`）；`claimInterface()` 失败返回 `false`；`controlTransfer`/`bulkTransfer` 失败返回负数，且 Android **无法区分 timeout / 断连 / STALL**。诊断代码必须显式记录权限状态与每一步返回值，否则故障会被压缩成一个 null。
7. **导出分发没有“通吃”通道**：FileProvider + `ACTION_SEND` 覆盖邮件/聊天/系统 Sharesheet，SAF `CreateDocument` 覆盖系统文件管理器；两者都是零存储权限。关键坑点：`ACTION_SEND` 的 URI 授权依赖 `FLAG_GRANT_READ_URI_PERMISSION`（`EXTRA_STREAM` 会在 `startActivity` 时被系统自动迁移进 `ClipData`，`Intent.java` 的 `EXTRA_STREAM` 文档）；`CreateDocument` 必须给**具体** MIME，无参构造已废弃（wildcard 会破坏扩展名自动处理）。
8. **微信不是可靠的文件分享目标**：微信官方文件分享走 `WXFileObject`（需集成 OpenSDK）；系统 Sharesheet 对非媒体文件是否出现微信、以及微信能否接收 `application/zip`，没有被官方文档确认，只能算 best-effort，需真机核对（置信度见 §6）。

---

## 2. 最小充分观测字段

### 2.1 USB 枚举快照（未授权即可采集）

**标准要求什么。** SIC §4.1 规定设备级 `bDeviceClass/bDeviceSubClass/bDeviceProtocol` 全为 0，类型信息在接口层；§4.2 规定 Still Image 接口必须是 `class 0x06 / subclass 0x01 / protocol 0x01`；§4.3 要求至少 4 个端点（默认控制端点、Data-In、Data-Out、Interrupt）。PIMA Annex D 给出了这些描述符的字段级定义：设备描述符含 `bcdUSB`、`idVendor`、`idProduct`、`bcdDevice`、`iManufacturer/iProduct/iSerialNumber`、`bNumConfigurations`（Table D.9）；接口描述符含 `bInterfaceNumber`、`bAlternateSetting`、`bNumEndpoints`、class/subclass/protocol、`iInterface`（Table D.11）；Data-In/Out 为 bulk（`bmAttributes=0x02`），Interrupt 为 IN（`0x03`）；字符串描述符按厂商/产品/序列号各有约定（D.6.1.7.1–D.6.1.7.3）。

**为什么这些字段能定位故障。**

- `bcdDevice` / `UsbDevice.getVersion()`：同型号不同固件行为不同，libgphoto2 的机型补丁表以 VID/PID 为键（条目同时带机型名，`library.c:2442` 起）；固件串是区分同 PID 不同批次的唯一静态信号。
- `bDeviceClass` 与接口 class 列表：PTP 相机存在三种形态（设备级 6；设备级 0 + 接口级 6；厂商私有 class），仓库 `CameraTraits.kt:32-40` 已按这个并集判断；但**判断依据本身没有落日志**。
- 接口 index / alternateSetting / 端点地址 / `wMaxPacketSize` / `bInterval`：仓库 `UsbPtpTransport.findEndpoints`（`UsbPtpTransport.kt:283-315`）选择“第一个同时具备 bulk IN/OUT 的 Still Image 接口”，否则回退到“第一个具备双向 bulk 的接口”。这正是需要观测的决策点：多接口相机（尤其带 UVC/PTP-IP/厂商私有接口的机型）究竟选中了哪个接口、哪个端点、包长多少。包长还直接决定 ZLP（零长度包）行为（`UsbPtpTransport.kt:78-85`），而 SIC 时代的 64 字节假设与今天 512 字节 bulk 端点不同，必须实测值。
- `bNumConfigurations` / `UsbConfiguration`：多配置设备在 `getInterface()` 语义上容易误读（API 参考明确建议多配置时用 `UsbConfiguration.getInterface()`）。
- 枚举过滤的旁证：libgphoto2 枚举 USB 设备时排除 HID/Printer/COMM/无线类，但**故意不排除 mass storage**，因为 Ricoh 会错误地同时上报 MTP 与 mass storage 接口（`libusb1.c:275-314`）。这解释了为什么“被 `CameraDetector` 过滤掉的设备”也应留一行记录（当前 map 已把这点列为缺口）。

**逐字段清单（P0=排障必需，P1=高价值，P2=可选）。**

| 字段 | Android 读取方式 | 用途 | 级别 |
|---|---|---|---|
| 设备路径 `deviceName` | `UsbDevice.getDeviceName()` | 关联 attach/detach、`/dev/bus/usb` 定位 | P0 |
| `vendorId` / `productId` | `getVendorId()` / `getProductId()` | 机型识别、厂商补丁匹配 | P0 |
| `deviceClass/subclass/protocol` | 同名 getter | 判断 PTP 形态（SIC §4.1 应为 0） | P0 |
| `version`（bcdDevice） | `getVersion()`（API 23+） | 固件/批次区分 | P0 |
| `manufacturerName` / `productName` | 同名 getter（可能为 null） | 人读机型名、`Manufacturer` 反推厂商 | P0 |
| `interfaceCount` + 每个接口的 id/alternateSetting/class/subclass/protocol/endpointCount | `getInterface(i)` | 判断是否 Still Image 6/1/1、是否存在多接口歧义 | P0 |
| 每个端点的 address/direction/type/`maxPacketSize`/`interval` | `UsbEndpoint` getter | 端点选择正确性、ZLP/包对齐、事件端点可用性 | P0 |
| `configurationCount` + 每个配置的 id/`maxPower`/接口数 | `getConfiguration(i)`（API 21+） | 供电/多配置歧义 | P1 |
| `serialNumber` | `getSerialNumber()`（授权后，见 §3） | 同一机型多机身区分、复现同一台相机 | P1（需脱敏） |
| `rawDescriptors` | `UsbDeviceConnection.getRawDescriptors()`（打开后） | 上述字段之外的厂商/类特定描述符 | P1 |
| 权限状态与 `openDevice`/`claimInterface` 结果 | `hasPermission` / 返回值 | 区分“没授权”与“设备异常” | P0 |

**仓库缺口（枚举层）：** `UsbPtpTransport` 只保留 `bulkOut/bulkIn` 与 `maxPacketSize`（`UsbPtpTransport.kt:22-59`），`open()` 的成功/失败仅以一行异常文本结束（`:229-268`）；没有记录接口/端点候选集、最终选择、`bcdDevice`、设备/配置描述符，也没有记录 `UsbDevice` 侧的 `manufacturer/product/version` 快照。

### 2.2 PTP 事务层：每笔事务一行

**标准字段。** USB 上的 PTP 容器是 12 字节头 + 负载：`Container Length`、`Container Type`（1=Command / 2=Data / 3=Response / 4=Event）、`Code`、`TransactionID`（PIMA Annex D Table D.20）。注意 USB 传输**没有 SessionID 字段**；`SessionID` 只在 PIMA 的抽象数据集（Table 16/17）里出现，USB 上会话是由 `OpenSession` 建立、由传输通道隐含的。PIMA 9.3.1 规定 `OpenSession` 的 TransactionID 必须为 0，其后第一笔操作从 1 开始、逐笔递增；响应必须回填请求的 TransactionID（PIMA 9.3.4/Table 17）。

**为什么单笔事务记录是“最小充分”的下限。**

- 没有 opcode/tid，就无法证明“相机拒绝了哪一步”，只能看到上层抛出的笼统异常。当前仓库的 `PtpSession`（`PtpSession.kt:165-206`）只在事务 ID 不匹配时抛 `PtpProtocolException`，成功路径完全静默；`exchange()` / `transactForData()` / `beginData()` 都没有日志。
- `0x201E` 的响应参数 1 是已打开会话的 SessionID（PIMA 10.4.2），`0x2004` 是 TransactionID 错位（PIMA 11.3.4），`0x2005` 是相机声称支持但实际拒绝的操作（PIMA 11.3.5），`0x2019` 是 Device Busy（PIMA 11.3.25），`0x201F` 是设备侧取消（PIMA 11.3.31 / SIC 5.2.4.2 的 DeviceStatus code）。这些码只有逐笔记录才可区分。
- **数据相**：`beginData` 打开了 `declaredLength`（`PtpSession.kt:121-134`），但从未记录实际读了多少、是否提前收到 response、是否触发 drain（`UsbPtpTransport.drainPendingInput` 只在 `Timber.w` 记录字节数，`:107-117`）。传输中断的典型证据是“声明长度 vs 实收长度”和 drain 字节数。

**建议的最小行格式（仅作采集口径示例，不是实现设计）：**

```
op=0x1002 OpenSession tid=1 -> 0x201E SessionAlreadyOpen p1=0x00000001 12ms iface=0 epOut=0x01 epIn=0x81
op=0x1001 GetDeviceInfo tid=0 -> 0x2001 OK 34ms data=1248B
op=0x1007 GetObjectHandles tid=7 -> 0x2004 InvalidTransactionID (expected 6) 5ms
op=0x1009 GetObject tid=12 -> 0x2001 OK 820ms declared=24576000B read=24576000B
evt=0x4002 ObjectAdded tid=0xffffffff p1=0x00000042
```

另外必须记录：
- **事件容器**（Type=4）：事件码 + 最多 3 个参数；PIMA 12.2 规定“不针对具体事务”时 TransactionID 为 `0xFFFFFFFF`、“面向所有会话”时 SessionID 为 `0xFFFFFFFF`，因此原样记录 tid 才有区分意义。PIMA 9.4 还要求主机随时准备在数据相期间收到事件。
- **USB 控制请求**：`CancelRequest 0x64`（SIC 5.2.1，payload 为 `0x4001` + TransactionID）、`DeviceReset 0x66`（5.2.3）、`GetDeviceStatus 0x67`（5.2.4）、`ClearFeature(HALT)`（5.1.1/7.2.1.1）。仓库已实现这些原语（`PtpRecoveryControl.kt`、`UsbPtpTransport.kt:124-170`），但只在失败时打一行 `Timber.w`，成功的恢复步骤没有结构化记录。

### 2.3 `DeviceInfo` 关键字段（PIMA 5.5.1 Table 6）

`GetDeviceInfo` 可以在 `OpenSession` 之前调用（PIMA 5.5.1 明确“without opening a session”），因此它是最适合在“连接建立但尚未侵入相机状态”时抓取的全量能力快照。

| # | 字段 | 排障价值 | 当前仓库 |
|---|---|---|---|
| 1 | `StandardVersion` | 设备声称支持的 PTP 版本（如 100 = 1.00）；解释为何某些设备拒绝标准操作 | **丢弃**（`PtpDeviceInfo.kt:29` 注释“no consumer”） |
| 2 | `VendorExtensionID` | 决定厂商扩展命名空间；libgphoto2 的 `fixup_cached_deviceinfo` 全靠它分流 | 保留 |
| 3 | `VendorExtensionVersion` | 厂商扩展版本，固件差异信号 | **丢弃** |
| 4 | `VendorExtensionDesc` | 人类可读的扩展描述 | **丢弃** |
| 5 | `FunctionalMode` | 0=标准、1=睡眠、bit15=厂商定义（PIMA Table 7）；睡眠态下能力表与正常态不同 | **丢弃** |
| 6 | `OperationsSupported` | 是否支持 `0x1002/0x1003`（决定 0x201E 恢复路径）、`0x100B` 删除、厂商私有 opcode | 保留 |
| 7 | `EventsSupported` | 相机是否真的声称 `0x4002/0x4003`；厂商事件 opcode 是否在表内 | 保留 |
| 8 | `DevicePropertiesSupported` | 判断属性读写是否可能（如曝光/存储属性） | **丢弃** |
| 9 | `CaptureFormats` | 相机可拍摄的格式（RAW/JPEG 等） | **丢弃** |
| 10 | `ImageFormats` | 相机可解释的格式（RAW 转换与预览能力） | **丢弃** |
| 11 | `Manufacturer` | libgphoto2 用字符串包含关系反推厂商扩展（`library.c:295-315`）；也是人读机型名 | 保留 |
| 12 | `Model` | 同上；机型补丁常按 Model 字符串特判 | 保留 |
| 13 | `DeviceVersion` | 固件版本（厂商自定义编码），与 USB `bcdDevice` 互补 | 保留 |
| 14 | `SerialNumber` | 同型号多机身的唯一区分；PIMA 规定不支持时为空串 | **丢弃** |

**为什么必须整表而不是摘要。** libgphoto2 的实测证据显示，`DeviceInfo` 本身会被参考实现**按厂商改写**：对 Panasonic GH5（PID `0x2382`），libgphoto2 在内存里追加 9 个厂商 opcode（`library.c:200-214`）；Panasonic 在 MTP `SessionInitiatorInfo` 被设为 Windows 字符串后，`DeviceInfo` 会变化（例如多出 `DeleteObject`，`library.c:218-236`）；未识别的相机则由 `Manufacturer` 字符串反推 `VendorExtensionID`（`library.c:295-315`）。因此“相机原始表 + 主机实际使用的表”之间的差异本身就是兼容性问题的证据。参考实现的打印函数（`library.c:142-167`）恰好把上述字段按组打印，可作为“最小充分集”的现成定义。

**仓库缺口（DeviceInfo 层）：** `PtpDeviceInfo` 只保留 6 个字段，解析时显式跳过 8 项（`PtpDeviceInfo.kt:13-47`），连接成功日志只输出 manufacturer/model/version/vendorExtID/两个计数（`PtpCameraInitializer.kt:60-68`）。`toString()` 也只含 3 个字段（`:23-24`）。

### 2.4 会话、恢复与事件通道：需要观测的状态点

| 场景 | 一手依据 | 应记录的内容 |
|---|---|---|
| `OpenSession` 返回 `0x201E` | PIMA 10.4.2 / 11.3.30：单会话设备必须回填已打开会话的 SessionID 到响应参数 1；多会话设备已存在同 ID 会话 | tid、响应参数 1、恢复动作（CloseSession 后重试 / 直接继承 / 最终失败） |
| `CloseSession` 之后相机开始拒绝后续操作 | libgphoto2：2016 年后 EOS “do not like that and report 0x2005 on all following opcodes”，故 `DEVICE_FLAG_DONT_CLOSE_SESSION`（`library.c:3374-3378`、`device-flags.h:277-281`） | `CloseSession` 的响应码；若未声明 `CloseSession` 则记录“未关闭直接继承” |
| `InvalidTransactionID 0x2004` | PIMA 11.3.4；libgphoto2 每次失败递增 sessionid 重试，失败累计到第 10 次时发 `DeviceReset 0x66` 并回到 session 1（`library.c:9998-10009`） | 期望 tid、实际 tid、sessionid 序号、是否触发 DeviceReset |
| `DeviceBusy 0x2019` | PIMA 11.3.25；仓库已有 GetDeviceInfo 退避重试（`PtpCameraInitializer.kt:38-99`） | 每次尝试的延迟、是否最终成功、相机是否恢复 |
| IO / 超时 | SIC 7.2.1.1：设备侧取消会 STALL bulk 端点，主机需 `GetDeviceStatus` 查原因与端点号，再 `ClearFeature`，再轮询 OK；主机侧取消用 `CancelRequest` 后轮询 | 每一步的返回值：drain 字节数、`0x64` 结果、`0x66` 结果、`0x67` 的 code 与端点参数、ClearFeature 结果 |
| `0x66` 被拒（STALL/管道错误） | libgphoto2 实测：Ricoh GR IV 拒绝类 reset；被拒后相机仍继续推旧数据，导致“每次读都晚一个事务”，只能靠真实 USB reset + 500 ms 重新枚举（`library.c:10013-10030`） | `0x66` 返回值（负数=被拒/STALL）、是否执行 USB reset、重枚举等待时长 |
| 设备侧取消出现在 DeviceStatus 里 | SIC 5.2.4.2：status code 可为 `0x2001/0x2019/0x201F`，`0x201F` 时参数含端点号 | 原样记录 status 的 `wLength/code/参数` |
| 标准事件流 | PIMA 12.4：`0x4001 CancelTransaction`、`0x4002 ObjectAdded`、`0x4003 ObjectRemoved`、`0x4004/0x4005 Store Added/Removed`、`0x4006 DevicePropChanged`、`0x4007 ObjectInfoChanged`、`0x4008 DeviceInfoChanged`、`0x4009 RequestObjectTransfer`、`0x400A StoreFull`、`0x400B DeviceReset`、`0x400C StorageInfoChanged`、`0x400D CaptureComplete`、`0x400E UnreportedStatus` | 事件码、tid、参数 1–3；并记录“该机型是否声明了这些事件” |
| 厂商事件通道失效 | 仓库既有调研（`docs/research/2026-11-16-vendor-event-channels.md`）：Nikon 1 系列禁用 `0x90C7`；Sony 收到 `0xC201` 后立刻读对象会让相机崩溃；Canon EOS 没有普通 PTP 事件，实际走 `0x9116` | 事件通道类型（中断端点/厂商拉取 opcode）、轮询节奏、连续空轮次数、厂商事件解码失败点 |

### 2.5 当前仓库字段缺口汇总

| 层 | 现状（可观测） | 缺口 | 直接后果 |
|---|---|---|---|
| USB 枚举 | 端点对象与 `maxPacketSize`（`UsbPtpTransport.kt:22-59`） | 设备/配置/接口/端点描述符、`bcdDevice`、接口选择决策、候选集、`UsbConfiguration` | 无法解释“同机型 A 能连 B 不能”、接口/端点选错 |
| 权限 | `hasPermission` 结果（`UsbPtpConnectionController.kt:239-258`） | 授权请求/结果/重试次数、`openDevice` 返回 null 的具体步骤 | 无权限与设备异常无法区分 |
| PTP 事务 | 无 | opcode、tid、response code、参数、耗时、数据相长度 | 无法定位“哪一步被拒”，0x201E/0x2004/0x2005 全被折叠 |
| `DeviceInfo` | 6/14 字段（`PtpDeviceInfo.kt`） | 标准版本、厂商扩展版本/描述、FunctionalMode、属性/拍摄/图像格式表、SerialNumber | 无法判断相机能力表与主机假设的差异 |
| 会话恢复 | `isOpen`/`transactionId`/`inFlightTransactionId`（`PtpSession.kt:23-32`） | 每次恢复动作的输入与结果（当前只在失败时打一行） | 卡死恢复过程不可复盘 |
| 事件 | 厂商通道各自处理 | 通用事件码/参数、空轮询、通道选择 | 事件通道失效无法从日志区分于“没有新照片” |
| 设备检测 | 无 | 过滤掉的 USB 设备快照（VID/PID/class） | 用户报“插上没反应”时缺少设备侧证据 |

---

## 3. Android USB Host API 权限与异常边界（API 24–35）

### 3.1 未授权 vs 已授权：能力矩阵

| 属性 / 操作 | 未授权 | 已授权 | 一手依据 |
|---|---|---|---|
| `UsbManager.getDeviceList()` | 可用；返回全部已连接设备；设备无 host 能力时为空 | 同左 | `UsbManager.java:841-857`（`@RequiresFeature`，运行时无 per-app 校验）；`UsbService.java` android13/14/15 的 `getDeviceList` 均直接转发 `UsbHostManager` |
| `deviceName/vendorId/productId/deviceClass/subclass/protocol/deviceId` | 可读 | 可读 | `UsbDevice.java` 均为缓存字段直接返回 |
| `manufacturerName / productName / version` | 可读（可能为 `null`，文档只说 “null if the property could not be read”） | 可读 | `UsbDevice.java:120-145`；系统在枚举期由 `UsbDeviceDescriptor.toAndroid()` 读取字符串描述符并打包（`UsbDeviceDescriptor.java:137-165`） |
| `configurationCount` / `getConfiguration(i)` | 可读 | 可读 | API 21 起；`UsbConfiguration` 为枚举期快照 |
| `interfaceCount` / `getInterface(i)` / `UsbInterface.getEndpoint(i)` | 可读 | 可读 | `UsbDevice.java` / `UsbInterface.java` 均为 parcel 字段 |
| `serialNumber` | **`targetSdk >= 29` 时抛 `SecurityException`**；`targetSdk < 29` 走兼容路径直接返回 | 可读 | `UsbDevice.java:147-162`（javadoc 明示）；`UsbSerialReader.java:71-111`（仅 `targetSdk >= Q` 且无 `MANAGE_USB` 时才 `checkPermission`） |
| `hasPermission(device)` | 返回 false | 返回 true | `UsbManager.java:958-968` |
| `requestPermission(device, pi)` | 弹系统对话框；结果经 `PendingIntent` 回传 | — | `UsbManager.java` javadoc：授权“only until the device is disconnected”；extras 为 `EXTRA_DEVICE` / `EXTRA_PERMISSION_GRANTED` |
| `openDevice(device)` | **返回 `null`**（`SecurityException` 在 `UsbManager` 内被 catch 并只写日志） | 返回 `UsbDeviceConnection` | `UsbManager.java:867-883`；`UsbHostManager.java:556-572`（denylist 抛 `SecurityException`，随后 `permissions.checkPermission`） |
| `claimInterface(intf, force)` | `false`（无法打开连接时根本走不到） | `true`/`false` 反映内核驱动占用 | API 参考：`force=true` 会断开内核驱动 |
| `controlTransfer` / `bulkTransfer` | 不可用 | 返回字节数；失败为负值 | API 参考；负数不区分 timeout/断连/STALL（仓库 `PtpRecoveryControl.kt` 注释同样结论） |
| `UsbDeviceConnection.getRawDescriptors()` | 不可用（无 connection） | 返回 usbfs 描述符字节 | `UsbDeviceConnection.java:171-173`（`native_get_desc`） |
| `UsbDeviceConnection.getSerial()` | 不可用 | 未打开时返回 `null` | API 参考 |
| UVC（`USB_CLASS_VIDEO`）设备授权 | `targetSdk >= 28(P)` 且无 `CAMERA` 时无法获得授权 | 需 `CAMERA` | `UsbManager.java` `hasPermission`/`requestPermission` javadoc |

**几个容易误判的边界。**

1. **`getDeviceList()` 没有“必须声明 usb.host feature 才能拿到列表”的运行时检查**。AOSP `android13-release`、`android14-release`、`android15-release` 的 `UsbService.getDeviceList()` 都是直接转发（13/14 还带 `mHostManager != null` 判断）。SDK 里的 `@RequiresFeature(FEATURE_USB_HOST)` 是 **lint 注解**（API 34 起可见），不是运行时权限；manifest 的 `<uses-feature>` 影响 Play 过滤与 intent-filter 匹配。运行时列表为空的原因是设备本身没有 host 能力 / ROM 裁剪，而不是 targetSdk 34。
2. **`openDevice` 的失败是静默的**。`catch (Exception e) { Log.e(TAG, "exception in UsbManager.openDevice", e); }` 然后 `return null`。诊断代码如果把 `null` 当作“设备坏了”，就会漏掉“没授权”。
3. **未授权时 `serialNumber` 抛异常，但 `manufacturerName/productName/version` 不抛**。这来自 Android Q 的安全收紧：串号访问被移到 `IUsbSerialReader`（system_server 侧检查），而厂商/产品/版本串在枚举时已由系统读出并缓存（`UsbDeviceDescriptor.toAndroid`）。
4. **权限随断开消失**。`requestPermission` 文档写明授权“only until the device is disconnected”；AOSP `UsbUserPermissionManager.removeDevicePermissions(device)`（`:150-156`）提供清理入口。
5. **`requestPermission` 的 `PendingIntent` 用 `FLAG_IMMUTABLE` 会丢 extras**。`PendingIntentRecord` 只在非 immutable 时执行 `finalIntent.fillIn(intent, key.flags)`（`PendingIntentRecord.java:487-498`），因此系统填入的 `EXTRA_PERMISSION_GRANTED`/`EXTRA_DEVICE` 不会合并进最终 intent。仓库已经踩过这个坑并在代码里写明（`UsbPtpConnectionController.kt:133-142`：不读广播 extra，改用 `hasPermission` 复核）。这是 Android 12+ 强制 mutability 后 USB 授权流程的通用坑。
6. **restricted bus / denylist**：`UsbHostManager.openDevice` 先检查 `isDenyListed`，命中抛 `SecurityException("USB device is on a restricted bus")`（`:559-561`），同样会被 `UsbManager` 吞成 `null`。车机/厂商定制 ROM 上可能遇到，日志里应保留 `deviceName` 以便对号。

### 3.2 版本差异时间线（API 24 → 35）

| API / 版本 | 变更 | 对采集/导出的影响 |
|---|---|---|
| 24 (N) | `FileUriExposedException`：跨应用暴露 `file://` URI 会崩溃 | 导出必须用 `content://`（FileProvider 或 SAF） |
| 26 (O) | `ACTION_CREATE_DOCUMENT` 的 `EXTRA_INITIAL_URI` 等体验增强（SAF 本身 API 19+） | SAF 在 24+ 全可用 |
| 28 (P) | `bulkTransfer` 的 `length > 16384` 不再被截断；UVC 类设备授权需 `CAMERA` | 大块 bulk 读的旧 16KB 上限不再是问题；UVC 复合设备要额外权限 |
| 29 (Q) | `getSerialNumber()` 对 `targetSdk >= 29` 且无权限抛 `SecurityException` | 未授权时唯一会“抛”的属性；采集必须先判权限 |
| 31 (S) | 每个 `PendingIntent` 必须显式 mutability | USB 授权回调用 `FLAG_IMMUTABLE` 可行，但会丢 extras（见 3.1） |
| 33 (T) | `getParcelableExtra` 类型化重载；运行时 receiver 可声明导出性 | 仓库已用类型化读取（`UsbReceiver.kt`）与 `RECEIVER_*` 标志（`App.kt:213-217`） |
| 34 (U) | **target 化**：运行时注册 receiver 必须指定 `RECEIVER_EXPORTED`/`RECEIVER_NOT_EXPORTED`（`behavior-changes-14`） | 直接影响 USB attach/detach 与权限回调 receiver；仓库已处理 |
| 34 (U) | `UsbManager` 标注 `@RequiresFeature(FEATURE_USB_HOST)`；API 参考标注 “Restricted for SDK Runtime environment in API level 34” | 前者是 lint/声明层面的要求；后者只影响 SDK Runtime（隐私沙盒）内运行的 SDK，普通应用不受影响 |
| 35 (V) | `behavior-changes-all` 无 USB host 权限相关变更；AOSP `android15-release` 的 `UsbDevice`/`UsbManager`/`UsbSerialReader` 与 14 行为一致 | 采集逻辑不需要为 35 单独适配 |

**明确“没有”的变更（避免误传）：** 本文核对过的 Android 12/14/15 target 化行为变更页（13 抽查了 Connectivity 章节）均未列出“USB host 权限模型”变更；Android 14 的 target 34 变更中与 USB 相关的是**运行时 receiver 导出标志**，不是 `getDeviceList`/`serialNumber`。`getDeviceList` 返回空列表的常见原因是设备/ROM 不支持 host 模式，或应用被 OEM 的“USB 权限管理”拦截（后者属 ROM 行为，无 AOSP 依据，置信度低）。

### 3.3 采集策略受到的硬约束（给设计阶段的输入）

1. **未授权时只能拿“静态环境快照”**：设备/接口/端点描述符、厂商/产品/版本串都可读；`serialNumber` 不可读（targetSdk 36）。因此“插上但没授权”这一最常见用户场景，仍能导出可用的枚举层证据。
2. **授权后先记录“打开/占用”结果，再谈 PTP**：`openDevice` 的 null、`claimInterface` 的 false、`GetDeviceStatus` 的负数，是三种不同的失败面，必须分别记录。
3. **无法区分的失败要如实标注**：Android 的 `controlTransfer`/`bulkTransfer` 负数无法区分 timeout/断连/STALL；`PtpRecoveryControl` 已按“Unavailable”处理（`PtpRecoveryControl.kt:19-50`），导出时也应保留这个语义，而不是猜一个原因。
4. **重试次数是证据**：`UsbPtpTransport.open` 的 300/600 ms 两次重试（`UsbPtpTransport.kt:211-248`）与 `PtpCameraInitializer` 的 5 次退避（`:101-109`）分别对应“进程被杀后的 USB 服务释放延迟”和“相机放弃旧事务的耗时”。记录尝试序号 + 延迟 + 结果，才能区分“慢但成功”和“卡死”。
5. **隐私**：`serialNumber`（USB）与 `DeviceInfo.SerialNumber`（PTP）都属于设备唯一标识；AGENTS.md 禁止在日志中泄露敏感数据。两者只能以脱敏形式出现（哈希/末 4 位），且需要用户可见的说明。
6. **`DeviceInfo` 的字符串可能为空**：PIMA 规定未提供的可选字符串应为空串；`SerialNumber` 不支持时也是空串。采集端不要把空串当解析失败。

---

## 4. Android 7–15 诊断日志导出分发实务

### 4.1 两条零权限路径

| 维度 | FileProvider + `ACTION_SEND` | SAF `ActivityResultContracts.CreateDocument` |
|---|---|---|
| 目标消费方 | 邮件、聊天、网盘、系统 Sharesheet 中的任意注册应用 | 系统文件管理器（DocumentsUI）、云盘 provider |
| 需要的权限 | 无（provider 自身 `exported=false` + `grantUriPermissions=true`） | 无（SAF 文档明确“doesn't require any system permissions”） |
| 用户操作 | 选“分享”→ 选目标应用 | 选目录 + 文件名 → 保存 |
| URI 生命周期 | 临时授权，接收方 Activity 栈结束即失效 | 返回的 `content://` URI 授权给调用方，重启前有效 |
| 同名文件 | 由目标应用决定（通常另存/覆盖提示） | **不能覆盖**：系统自动追加 `(1)`（SAF 文档） |
| 扩展名 | 由调用方文件名决定 | 由 MIME 类型自动处理；无参构造（wildcard）会破坏该行为（`CreateDocument` 参考已废弃说明） |
| 典型失败 | 目标应用未注册该 MIME（列表里不出现）；URI 授权缺失导致 `SecurityException` | 用户取消；OEM 无 DocumentsUI；provider 写入失败 |
| 适用结论 | “发出去给人” | “存到本地再手动发” |

两者都不需要 `WRITE_EXTERNAL_STORAGE`；在 API 29+ 的分区存储下也不需要 `MediaStore`。这满足地图 #37 的“零存储权限”目标。

### 4.2 MIME 类型选择

| 产物 | 建议 MIME | 说明 |
|---|---|---|
| 纯文本 `.txt` | `text/plain` | 平台 MIME 表有 `text/plain txt`（`android.mime.types:159`）；邮件/聊天/剪切板都认 |
| 文本但命名 `.log` | `text/plain`（显式传给 intent） | 平台 MIME 表**没有** `.log` 映射（`libcore.net.MimeUtils` 的 `text/plain` 扩展名组只有 `txt/asc/text/diff/po`；`frameworks/base/mime/java-res/android.mime.types` 同样只有 `text/plain txt`），`FileProvider.getType()` 对未知扩展名返回 `application/octet-stream`（FileProvider 参考） |
| 压缩包 `.zip` | `application/zip` | `CreateDocument("application/zip")` 可让系统按 MIME 补 `.zip` |
| `.gz` | `application/gzip`（或 `application/x-gzip`） | 需实测目标应用是否注册 |
| 未知/兜底 | `application/octet-stream` | Sharesheet 文档建议的通用二进制兜底 |
| 分享摘要文本 | `text/plain` + `EXTRA_TEXT` | 不作为文件附件，微信等可直接当文本发送 |

Sharesheet 文档的原话是“提供最具体的 MIME 类型……避免 `*/*`，因为大多数接收应用无法接收任意类型”；无法确定时用 `application/octet-stream`。

### 4.3 授权与坑点

1. **`EXTRA_STREAM` + `FLAG_GRANT_READ_URI_PERMISSION` 就够了吗？** `Intent.java` 的 `EXTRA_STREAM`/`ACTION_SEND` 文档写明：“If you don't set a ClipData, it will be copied there for you when calling `Context#startActivity(Intent)`”。也就是说现代 Android 会在启动时把 `EXTRA_STREAM` 迁移到 `ClipData`，并带上 grant flags；`Intent.createChooser()` 还会把 target 的 ClipData 与 grant flags 复制到 chooser（`Intent.java:1074-1094`）。**结论**：`EXTRA_STREAM` + `FLAG_GRANT_READ_URI_PERMISSION` 是可行下限；显式 `setClipData` 仍是兼容旧版本/多 URI 的稳妥做法（FileProvider 文档对 API 16–22 的建议）。
2. **provider 配置**：`android:exported="false"`、`android:grantUriPermissions="true"`、`authority` 全局唯一；`<paths>` 必须覆盖文件所在目录（`cache-path` 是最省事的零权限位置）。FileProvider 文档明确“直接使用 FileProvider 而不继承在部分设备上会崩”，建议在 manifest 里用自定义子类或 `androidx.core.content.FileProvider` 的注册方式保持一致。
3. **`file://` 绝对不能用**：API 24+ 会触发 `FileUriExposedException`；仓库 minSdk 24，所以任何导出路径都必须是 `content://`。
4. **SAF 的覆盖与重名**：`ACTION_CREATE_DOCUMENT` 不能覆盖已有文件，系统会追加 `(1)`；如果诊断模块希望“同名覆盖”，SAF 做不到，只能靠用户选择新目录或改文件名。
5. **SAF 不需要 `takePersistableUriPermission`**：一次性导出写完即结束；只有需要“下次继续编辑同一文件”才需要持久化授权。
6. **写入方式**：`contentResolver.openOutputStream(uri)` 写 SAF 文档；FileProvider 场景由接收方自行 `openInputStream`，提供方不需要也不应该预先 `grantUriPermission(pkg,...)` 指定单个包（除微信 SDK 的 `WXFileObject` 特殊路径外）。
7. **`CreateDocument` 的 MIME 必须具体**：`ActivityResultContracts.CreateDocument` 的无参构造在 1.5.0 已废弃，官方理由就是 wildcard 破坏扩展名自动处理。诊断产物如果是 zip，就传 `application/zip`。

### 4.4 各分发对象的现实边界

| 目标 | 事实/证据 | 置信度 |
|---|---|---|
| 系统文件管理器 | SAF 是系统 picker，Android 4.4+ 存在；`CreateDocument` 在所有 7+ AOSP 设备可用 | 高（官方文档） |
| 邮件（Gmail 等） | `ACTION_SEND` + `EXTRA_STREAM` + `text/plain`/`application/zip` 是标准附件路径；`EXTRA_EMAIL/CC/BCC/SUBJECT` 可选 | 高（官方 Sharesheet 文档） |
| 微信（系统 Sharesheet） | 微信官方只对 OpenSDK 的 `WXFileObject` 提供“文件分享”说明（并要求 Android 7+ 用 FileProvider 传路径）；系统 Sharesheet 中微信注册了哪些 MIME、能否接收 `application/zip`，**没有任何官方文档**；第三方分析称只注册 `text/plain`/`image/*`/`video/*`/`audio/*` | 低（二手，需真机） |
| 微信（官方 SDK） | `WXFileObject` 支持一般文件；会话场景无统一固定上限，收藏场景校验上限 25 MB；需 AppID/签名与 SDK 集成——超出“纯系统分享、无额外依赖”的范围 | 高（微信开放文档本身） |
| GitHub App | 没有官方文档说明其注册 `ACTION_SEND` 接收文件；可靠路径是“分享文本/链接到 GitHub App”或在浏览器上传 | 低（未验证） |
| 网盘/其他 | 由各应用注册的 MIME 决定；无法预判 | — |

**实务结论**：`CreateDocument` 保存 zip 是覆盖面最广的“零权限”通道；`ACTION_SEND` 是“直接发给某个 App”的 best-effort 通道。对微信，最稳的路径是“先用 SAF 存到本地，再在微信里选文件发送”，而不是依赖 Sharesheet 直接分享 zip。

### 4.5 组合建议（只作决策输入，不替代设计）

- **P0 通道**：`CreateDocument("application/zip")` 导出压缩包（零权限，系统文件管理器；用户可自行发微信/上传 GitHub）。
- **P1 通道**：`ACTION_SEND`（`text/plain` 摘要正文 + 可选 zip 附件）走 Sharesheet，覆盖邮件与聊天。
- **P2 通道**：纯文本 `.txt`（`text/plain`）分享，便于微信/邮件直接当正文或附件；避免 `.log` 扩展名导致 `application/octet-stream`。
- **不建议**：直接写公共 `Download/` 目录（API 29+ 分区存储 + 额外权限/`MediaStore` 处理，收益为零）；预先 `grantUriPermission` 给单个第三方包名（脆弱且不必要，微信 SDK 路径除外）。
- **验收要点**：空日志、超大日志截断、微信不出现/出现但拒收、GitHub App 不接受文件、SAF 同名追加 `(1)`、`file://` 回归——这些都属于“分发实务”的必测项（见 §6 未验证项）。

---

## 5. 最小观测字段清单（P0 / P1）

**P0（缺任何一项，机型问题就无法远程定位）**

1. 设备枚举：`deviceName`、VID、PID、`bcdDevice`、`deviceClass/subclass/protocol`、`manufacturerName/productName`、接口列表（index/class/subclass/protocol/endpointCount）、端点列表（address/direction/type/maxPacketSize/interval）、最终选中的接口与端点。
2. 权限与打开：`hasPermission` 快照、`requestPermission` 触发/结果、`openDevice` 是否为 null、`claimInterface` 结果、重试次数与延迟。
3. PTP 事务：每笔 `opcode`、`TransactionID`、`ResponseCode`（含标准名称）、响应参数、耗时、数据相声明/实收长度。
4. `DeviceInfo` 全表 14 项（其中 SerialNumber 脱敏）。
5. 会话状态机：`OpenSession` 结果与 0x201E 处理分支、`CloseSession` 结果、当前 `isOpen/tid/inFlight`。
6. 恢复步骤：drain 字节数、`0x64/0x66/0x67` 返回值、ClearFeature 结果、最终失败/成功。
7. 事件：事件码 + 参数（至少标准 0x4001–0x400E；厂商事件原样保留）。
8. 失败面标签：`no_permission` / `open_null` / `claim_false` / `no_ptp_interface` / `no_bulk_pair` / `bulk_stall` / `timeout_or_disconnect`（最后一项必须保留“不可区分”的语义）。

**P1（显著提高定位效率）**

9. `UsbConfiguration` 列表（id/`maxPower`/接口数）。
10. `UsbDeviceConnection.getRawDescriptors()` 的原始字节（可离线解析）。
11. 存储层：`GetStorageIDs/GetStorageInfo` 的存储 ID、`StorageType/FilesystemType/AccessCapability/FreeSpace`（与“同步 0 张/权限只读”类问题强相关）。
12. 对象层：每批 `GetObjectHandles` 的返回数量、`GetObjectInfo` 的格式/大小/文件名（文件名需脱敏/可选）。
13. 事件轮询节奏：连续空轮次数、最近一次事件时间。

**P2（可选，成本敏感）**

14. USB 控制请求的完整 `bmRequestType/bRequest/wValue/wIndex/wLength`。
15. 每笔事务的原始容器头十六进制（仅调试构建）。

---

## 6. 置信度与未验证项

| 结论 | 一手依据 | 置信度 |
|---|---|---|
| USB 枚举字段中，除 serial 外均可在未授权时读取 | AOSP `UsbDevice.java`/`UsbDeviceDescriptor.java` + API 参考 | 高 |
| `serialNumber` 在 targetSdk>=29 且无权限时抛 `SecurityException` | `UsbDevice.java:147-162`、`UsbSerialReader.java:71-111`、API 参考 | 高 |
| `openDevice` 未授权返回 null（异常被吞） | `UsbManager.java:867-883` | 高 |
| `getDeviceList` 无 per-app feature 运行时校验 | AOSP 13/14/15 `UsbService`/`UsbHostManager` 源码 | 高（AOSP）；ROM 行为未知 |
| target 34 与 USB 相关的实际变更是运行时 receiver 导出标志 | `behavior-changes-14` 原文 | 高 |
| `EXTRA_STREAM` 会在启动时自动迁移进 `ClipData` | `Intent.java` 的 `EXTRA_STREAM` 文档（“copied there for you”） | 高 |
| `CreateDocument` 必须用具体 MIME，否则扩展名处理异常 | `ActivityResultContracts.CreateDocument` 参考（无参构造废弃说明） | 高 |
| FileProvider 对未知扩展名返回 `application/octet-stream` | FileProvider 参考 | 高 |
| `.log` 没有平台 MIME 映射 | `libcore.net.MimeUtils` 的 `text/plain` 扩展名组（`txt/asc/text/diff/po`）与 AOSP `android.mime.types`（`text/plain txt`）均无 `log` | 高（AOSP 源码） |
| 0x201E 的响应参数 1 = 已打开会话 ID | PIMA 10.4.2/11.3.30 | 高 |
| libgphoto2 把 0x201E 当成功、不 CloseSession | `library.c:9993-9997` | 高 |
| 2016 EOS 关闭会话后报 0x2005，故不关闭 | `library.c:3374-3378`、`device-flags.h:277-281` | 高 |
| 类 0x66 被拒后需真实 USB reset 才能清除“晚一个事务” | `library.c:10013-10030`（含 Ricoh GR IV 注释） | 高 |
| `DeviceInfo` 会被厂商改写（Panasonic/Nikon/Canon 特例） | `library.c:194-315` | 高 |
| 微信系统 Sharesheet 对 zip/非媒体文件的支持 | 无官方文档；第三方分析称只注册 text/image/video/audio | 低（需真机） |
| GitHub App 不接收 `ACTION_SEND` 文件 | 无官方文档 | 低（未验证） |
| 国产 ROM（MIUI/HyperOS/EMUI 等）的 DocumentsUI 与 USB 授权行为 | 无 AOSP 依据 | 低（需真机） |
| SAF 在 Android 7 上对 `CreateDocument` 的扩展名追加行为 | 官方只说 wildcard 会破坏扩展名处理；具体 7.x 行为未核对 | 中 |

**明确未验证的事项**

- 微信具体版本（2026-11 当前版本）在系统 Sharesheet 中列出的 MIME 集合；`application/zip` 是否可被接收；`.txt` 走 `text/plain` 时是当正文还是文件。
- GitHub Android App 是否注册了任何 `ACTION_SEND` MIME；通过 Share sheet 分享文本是否可落到 issue/PR 评论。
- 各家国产 ROM 对 `UsbManager.getDeviceList()`/`requestPermission()` 的额外管控（如“USB 调试/OTG 权限”二次弹窗）。
- Android 7.0–8.1 上 `ActivityResultContracts.CreateDocument`（androidx activity 1.5+）与旧版 DocumentsUI 的扩展名/覆盖行为差异。
- 相机侧：本轮未在真实机型上验证 0x201E 的响应参数 1 是否总被相机回填（PIMA 要求，但厂商实现可能偏离）；建议真机抓包时把响应参数原样记录，作为后续样本。

---

## 7. 参考来源

**协议标准（一手）**

1. PIMA 15740:2000 *Photography – Electronic still picture imaging – Picture Transfer Protocol (PTP) for Digital Still Photography Devices*，PIMA 公开 PDF（Cornell 课程镜像）：<https://people.ece.cornell.edu/land/courses/ece4760/FinalProjects/f2012/jmv87/site/files/pima15740-2000.pdf>。引用章节：5.5.1（Table 6 DeviceInfo，含 SerialNumber）、9.2/9.2.1/9.3/9.3.1/9.3.4（会话、事务与响应数据集）、9.4（事件可穿插于数据相）、10.4.2/10.4.3（OpenSession/CloseSession）、10.4.16（ResetDevice 0x1010）、11.3.3/11.3.4/11.3.5/11.3.25/11.3.30（响应码）、12.2/12.4（事件数据集与事件码表）、Annex D（D.6.1.1–D.6.1.7.3 描述符与字符串、D.7.1.1 Table D.20 容器结构、D.5.2 类请求）。
2. USB-IF *Universal Serial Bus Still Image Capture Device Definition, Revision 1.0*（2000-07-11）：<https://www.usb.org/document-library/still-image-capture-device-definition-10-and-errata-16-mar-2007>（公开镜像 <https://staroceans.org/documents/usb_still_img10.pdf>）。引用章节：4.1–4.3（class 0、接口 6/1/1、至少 4 端点）、5.2.1（CancelRequest 0x64）、5.2.2（GetExtendedEventData 0x65）、5.2.3（DeviceReset 0x66）、5.2.4（GetDeviceStatus 0x67 与 status code 0x2001/0x2019/0x201F）、7.2/7.2.1.1（Bulk-only 与取消/STALL 恢复规则）、7.3（中断端点事件格式）。

**参考实现（一手源码）**

3. `gphoto/libgphoto2`，commit `f089f1c0f7cbe88fce5798237103f19636c53df7`（2026-11-29）。关键位置：`camlibs/ptp2/library.c:142-167`（`print_debug_deviceinfo`）；`:194-315`（`fixup_cached_deviceinfo`，Panasonic/Nikon/Canon 等特例）；`:3374-3378`（EOS 不关闭会话）；`:9990-10037`（OpenSession/0x201E/InvalidTransactionID/DeviceReset/USB reset 重试）；`camlibs/ptp2/device-flags.h:277-281`（`DEVICE_FLAG_DONT_CLOSE_SESSION`）；`camlibs/ptp2/ptp.c:276-283`（Leica CloseSession 的 tid=0）；`camlibs/ptp2/usb.c:644-700`（0x64/0x65/0x66/0x67 控制请求）；`libgphoto2_port/libusb1/libusb1.c:275-314`（设备枚举过滤，含“不排除 mass storage”的 Ricoh 注释）、`:1116-1135`（按方向+传输类型选端点）、`:1210-1214`（端点与包长）、`:491-525`（claim/释放接口与内核驱动）。
4. 仓库既有调研：`docs/research/2026-11-16-vendor-event-channels.md`（Nikon 0x90C7 禁用、Sony 0xC201 崩溃、EOS 无普通 PTP 事件）；`docs/research/2026-11-16-generic-ptp-event-channel.md`、`2026-11-16-ptp-delete-and-events.md`（事件/删除语义的既有结论）。

**Android 平台源码（一手，AOSP `android15-release`）**

5. `frameworks/base/core/java/android/hardware/usb/UsbDevice.java`（`:120-162` 字符串属性与 serial 的 SecurityException；`:147-162` javadoc）。
6. `frameworks/base/core/java/android/hardware/usb/UsbManager.java`（`:841-857` getDeviceList；`:867-883` openDevice 吞异常；`:958-968` hasPermission；`:1045-1070` requestPermission 与 UVC 权限说明）。
7. `frameworks/base/core/java/android/hardware/usb/UsbDeviceConnection.java`（`:171-173` getRawDescriptors；`:409-410` getSerial）。
8. `frameworks/base/services/usb/java/com/android/server/usb/UsbHostManager.java`（`:545-551` getDeviceList；`:556-572` openDevice/denylist/checkPermission）；`UsbService.java`（android13/14/15 的 `getDeviceList` 转发）；`UsbSerialReader.java`（`:71-111` targetSdk>=Q 的权限检查）；`UsbUserPermissionManager.java`（`:150-156` removeDevicePermissions）。
9. `frameworks/base/services/usb/java/com/android/server/usb/descriptors/UsbDeviceDescriptor.java`（`:137-165` 枚举期读取厂商/产品/版本/序列号串）；`UsbDescriptorParser.java`（`toAndroidUsbDeviceBuilder`）。
10. `frameworks/base/services/core/java/com/android/server/am/PendingIntentRecord.java`（`:487-498` immutable 时不 fillIn，extras 丢失）。
11. `frameworks/base/core/java/android/content/Intent.java`（`ACTION_SEND`/`EXTRA_STREAM` 文档：未设置 ClipData 时由 `startActivity` 自动迁移；`createChooser` 迁移 ClipData 与 grant flags `:1074-1094`；`FLAG_GRANT_READ_URI_PERMISSION` `:7100-7108`）。
12. `frameworks/base/mime/java-res/android.mime.types`（`text/plain txt`）与 `libcore` 的 `libcore/net/MimeUtils.java`（`text/plain` 扩展名组为 `txt/asc/text/diff/po`；两者均无 `log` 映射）。

**Android 官方文档（一手）**

13. `UsbDevice` API 参考（getSerialNumber 的 `SecurityException` 条件；getManufacturerName/getProductName 的 null 语义；getConfiguration/Count API 21；getInterface 多配置提示）：<https://developer.android.com/reference/android/hardware/usb/UsbDevice>。
14. `UsbDeviceConnection` API 参考（getRawDescriptors、getSerial“未打开返回 null”、bulkTransfer 长度截断历史、claimInterface 的 force 语义）：<https://developer.android.com/reference/android/hardware/usb/UsbDeviceConnection>。
15. `UsbManager` API 参考（getDeviceList 的 FEATURE_USB_HOST 要求与“Restricted for SDK Runtime environment in API level 34”）：<https://developer.android.com/reference/android/hardware/usb/UsbManager>。
16. USB host 指南（manifest `<uses-feature android.hardware.usb.host>`、`USB_DEVICE_ATTACHED` intent filter、requestPermission 流程）：<https://developer.android.com/develop/connectivity/usb/host>。
17. 行为变更：Android 12 `PendingIntent` mutability（<https://developer.android.com/about/versions/12/behavior-changes-12>）；Android 14 运行时 receiver 导出标志（<https://developer.android.com/about/versions/14/behavior-changes-14>）；Android 15 `behavior-changes-all`（确认无 USB host 变更，<https://developer.android.com/about/versions/15/behavior-changes-all>）。
18. FileProvider 参考（exported/grantUriPermissions、`getType` 的扩展名→MIME 与 octet-stream 兜底、`getUriForFile(displayName)`、API 16–22 的 ClipData 建议）：<https://developer.android.com/reference/androidx/core/content/FileProvider>。
19. Sharesheet/发送指南（ACTION_SEND + EXTRA_STREAM、接收方权限、MIME 选择表、避免 `*/*`、octet-stream 兜底、ACTION_SEND_MULTIPLE）：<https://developer.android.com/training/sharing/send>。
20. SAF 指南（无需系统权限、ACTION_CREATE_DOCUMENT、EXTRA_TITLE、不能覆盖同名文件、持久化授权）：<https://developer.android.com/training/data-storage/shared/documents-files>。
21. `ActivityResultContracts.CreateDocument` 参考（无参构造废弃原因：wildcard 破坏扩展名自动处理）：<https://developer.android.com/reference/androidx/activity/result/contract/ActivityResultContracts.CreateDocument>。

**旁证（二手，仅用于实务边界）**

22. 微信开放文档《分享与收藏功能（Android）》：`WXFileObject` 文件分享、Android 7+ 的 FileProvider 适配、收藏场景 25 MB 上限：<https://developers.weixin.qq.com/doc/oplatform/Mobile_App/Share_and_Favorites/Android.html>。
23. 第三方分析称微信仅注册 `text/plain`/`image/*`/`video/*`/`audio/*`，不接受 `application/zip`/`*/*`（无官方确认，见 §6 未验证项）。
