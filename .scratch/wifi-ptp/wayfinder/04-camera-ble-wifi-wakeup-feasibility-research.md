# Canon / Nikon / Sony 蓝牙 BLE 唤醒相机 Wi-Fi 公开协议可行性调研

Type: research
Status: resolved

## Question

1. Canon（Camera Connect BLE）、Nikon（SnapBridge BLE）、Sony（Imaging Edge / Creators' App BLE）通过 BLE 广播发现相机、建立 GATT 连接并唤醒相机开启 Wi-Fi 热点（或读取 SSID/密码）的 Service UUID、Characteristic 协议、配对绑定（Bonding/LTK）与认证流程，有哪些**已公开验证、可按 MIT 净室实现**的协议事实？
2. 哪些厂商或机型存在无法绕过的专有加密认证、闭源密钥或与官方 App 互斥的强绑定障碍，导致不具备可行性？
3. 在 Android 7–15（API 24–36）上引入 BLE 扫描与 GATT 连接需要新增哪些权限（`BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` vs Android 11 及以下的位置权限）及系统蓝牙开关/省电约束？综合协议开放度与维护成本，各厂商 BLE 唤醒的投入产出比结论与建议范围是什么？

## Answer

[`docs/research/2026-11-29-camera-ble-wifi-wakeup-feasibility.md`](../../../docs/research/2026-11-29-camera-ble-wifi-wakeup-feasibility.md)

### 1. 三家可净室实现的协议事实（Q1）

**Canon（绿 / Tier A）**

- **官方能力**：EOS R6 手册逐字写明「BLE 配对后仅用手机即可连 Wi-Fi」，且「**电源开关置 OFF 时，只要仍与手机 BLE 配对，就可以用手机连 Wi-Fi 浏览图像**」。三条限制：配对**不能**从手机系统蓝牙设置做、必须在相机 `Connect to smartphone → Pair via Bluetooth`；相机同时只连**一个** BLE 设备；自动关机后 BLE 仍耗电。
- **GATT（基址 `0000xxxx-0000-1000-0000-d8492fffa821`）**：
  - 握手服务 `00010000-…`：`0xf108` 写 `01`+设备名开始握手，机身弹窗确认后 notify `02`(OK)/`03`(Cancel)；`0xf104` 写 `03`+16 B 设备 ID、`04`+设备名、`05`+设备类型（`01` iOS / `02` Android / `03` Remocon）、`01` 结束握手。16 B 设备 ID **可为随机值**，不写则相机断电后忘记该设备。
  - Wi-Fi 服务 `00020000-…`：写 `0xf204` 的 `0x0a` 让相机填充凭证 → 读 `0xf20a`（SSID，如 `EOSM6-858_Canon0A`）与 `0xf20e`（**8 位数字密码**）→ 写 `0x01` **启动 AP 并断开 BLE**（`0xf207` notify `0103` 表示成功）。
  - 电源服务 `00030000-…`：`0xf307` 写 `03` **从 suspend/自动关机唤醒**、`05` 进 suspend、`01`/`02` 切播放/拍摄模式；`0xf311` 是快门/录像。
- **壁垒**：只有标准 BLE「Just Works」bond + 机身一次物理确认 + 单设备占用；**无应用层私钥、无签名**，SSID/密码**明文读取**。Wi-Fi 启动序列在 EOS M6 上逐字节验证，T7i 记录到同一套服务表。
- **模式警告**：BLE 唤醒进入的是 **`Connect to smartphone`** 模式（Canon 私有 PTP/IP 服务），**不是** `Remote control (EOS Utility)` 模式；BLE 唤醒不能替代用户切模式，它的产品价值仅限「相机在包里 → 自动开 AP → 传图」。

**Nikon（黄 / Tier B）**

- **协议**：LSS 服务 `0000DE00-3DD4-4255-8D62-6DC7B9BD5561` —— `0x2000` 认证挑战-响应（17 B、4/5 个 stage、**Blowfish + 静态 key/salt**）、`0x2001` POWER_CONTROL、`0x2004` **加密的 Wi-Fi 配置**（SSID/密码/安全模式）、`0x2005` 写 `0x01` 启动 AP、`0x2006` 时间、`0x2007` GPS、`0x200B` 序列号。
- **强绑定**：还要求 **Bluetooth Classic（BR/EDR）安全绑定**；只做 BLE 的实现会停在「camera is waiting for Bluetooth Classic secure bonding」。BLE 地址**每次随机**（经典地址固定），必须按设备名做经典 discovery 再 SSP 配对；**不能**对 BLE 地址直接 `createBond()`。
- **唤醒能力有限**：社区实测（Z50II/Z8）BLE 在熄屏/待机时只能**重连**（22–30 s），**不能唤醒机身**，需半按快门；「由 BLE 启动 Wi-Fi AP」只在相机清醒时验证过（Tagalong 仅 D780 跑通全链路）。
- **判定**：无每机私钥、无签名（静态 Blowfish 属逆向/混淆壁垒，已被多个 MIT 项目公开），技术上可净室，但成本高、产品价值低。

**Sony（红 / Tier C）**

- **广播层**：Bluetooth SIG 公司 ID `0x012D`（LE 呈现 `2d 01`），状态 tag `0x21` bit7 = Remote Power On 启用、bit6 = 相机当前开机、bit5 = 支持 Wi-Fi Handover、bit4 = Handover 启用。
- **GATT**：`8000EE00-…` 配对/关机、`8000DD00-…` 定位、`8000FF00-…` 遥控（快门/对焦/录像/变焦，公开且成熟）、`8000CC00-…`（`CC05` Wi-Fi 状态、`CC06` SSID、`CC07` 密码）——**只有服务表，没有公开的「写 CC02 的什么命令 → 启动 AP → 读 CC06/CC07」序列**。
- 开「Bluetooth 遥控」会**关闭 `CC00` 服务**，即「BLE 快门」与「BLE 唤醒 Wi-Fi」互斥；另有 `Access Authen.` 用户名/密码可能构成第二层凭证。闭源 AlphaLuma 的存在性证明不构成净室依据。

### 2. 不可绕过的壁垒与可行性分级（Q2）

| 厂商 | 壁垒性质 | 净室可行性 | 分级 |
|---|---|---|---|
| Canon | 仅标准 LE bond + 机身确认 + 单设备占用，无应用层私钥 | 高（纯 GATT 读写，无加密算法） | **绿 / Tier A**：纳入，作为**可选加速路径** |
| Nikon | 静态 Blowfish + BR/EDR 双栈绑定 + 旋转 BLE 地址 + 单机型验证，且熄屏不能唤醒机身 | 中（Tagalong 证明 Android 可行，但「其他机型 expect to debug」） | **黄 / Tier B**：暂缓、观察名单 |
| Sony | 不是加密不可行，而是**公开事实不足以净室实现**；`CC00` 无公开命令序列，且与 BLE 遥控互斥 | 低（Wi-Fi handoff 无协议；需逆向投入） | **红 / Tier C**：明确排除（BLE 遥控/GPS 属另一独立能力） |

- **不要为「协议完整性」引入 BLE**：BLE 唤醒只是连接前置步骤，真正工作量在 Wi-Fi 传输层（PTP/IP 或 CCAPI）；若 Wi-Fi 导入不在路线图内，BLE 唤醒没有可交付价值。
- 许可证纪律：`hurui200320/nsg` 是 **AGPL-3.0**、部分 Canon 项目**无许可证**，只能引用协议事实、不能复制代码；MIT/Apache 参考（birdcam、Tagalong、freemote）也建议按事实独立实现。

### 3. Android 权限代价与投入产出结论（Q3）

- **权限分界在 API 31 / 33 / 34，不是营销版本**：
  - **24–30**：`BLUETOOTH` + `BLUETOOTH_ADMIN`（normal）+ **`ACCESS_FINE_LOCATION`**（运行时；Android 10–11 后台扫描还需 `ACCESS_BACKGROUND_LOCATION`）。
  - **31–32**：**`BLUETOOTH_SCAN`** / **`BLUETOOTH_CONNECT`**（dangerous，可加 `neverForLocation`；旧权限加 `maxSdkVersion=30`）。注意 `neverForLocation` 会让系统**过滤部分 BLE beacon**（Canon/Sony/Nikon 不是定位 beacon，理论上不受影响，仍须目标 ROM 验证）。
  - **33+**：加入相机 Wi-Fi AP 需 **`NEARBY_WIFI_DEVICES`**；`BluetoothAdapter.enable()/disable()` 对 target 33+ **恒返回 false**，必须用 `ACTION_REQUEST_ENABLE` 对话框。
  - **34+**：后台常驻需 FGS 类型 `connectedDevice` + `FOREGROUND_SERVICE_CONNECTED_DEVICE`；**API 36（Android 16）** 改进 bond loss（`ACTION_KEY_MISSING` / `ACTION_ENCRYPTION_CHANGE`、CDM `removeBond(int)`），规范必须定义「bond stale → 两侧删配对再重配」的恢复路径。
  - 「附近设备」是**一次性权限组**（`BLUETOOTH_SCAN/CONNECT/ADVERTISE` + `NEARBY_WIFI_DEVICES` 共用一次弹窗），用户拒绝一次则扫描/连接/加入 Wi-Fi 一起失效，需整体 rationale + 去系统设置修复入口。
- **扫描工程约束**：同一 App 30 s 内最多 5 次扫描、单次上限 30 min（部分 OEM 5 min 就降级为 opportunistic）；Android 8.1 起**未设 `ScanFilter` 的扫描在熄屏时暂停**（必须按服务 UUID 过滤）；`connectGatt(autoConnect=true)` 慢且不可靠；BLE MAC 是旋转随机地址，**不能作持久唯一键**（用「相机名 + 服务 UUID + bond 信息」）。
- **`createBond(int transport)` 到 API 37 才成为公开 API**：API 24–36 只能调 `createBond()`（内部 `TRANSPORT_AUTO`），**App 无法强制 LE 或 BR/EDR**——这直接使 Nikon 的双栈绑定多一层不可控。
- **ROI 结论**：Canon **Tier A**（工程量约 4–6 周：权限/引导 S、GATT 框架 M、厂商适配 S–M、机型回归 M），建议以能力名 `ble_wifi_wake` 纳入规范但**仅作可选加速**，范围限 EOS R/M 的智能手机模式，且**必须以扫码/手动 Wi-Fi 兜底**；Nikon **Tier B**（约 7–11 周，维护成本高），暂不纳入 v1，未来纳入需单独立 ADR + ≥3 台真机回归矩阵 + 把「经典蓝牙绑定失败」作一等失败态；Sony **Tier C**，明确排除，只保留扫码/手动 Wi-Fi。

**仍存不确定（需 HCI snoop 与真机 PoC）**：

- 本次**无真机、无抓包、无固件镜像**，全部结论来自公开一手文档 + 公开实测/逆向记录；固件会漂移，落地前必须对目标机型做 PoC。
- Canon R 系（R5/R6/R6 II）「写 `0x0a` → 读 `0xf20a/0xf20e` → 写 `0x01`」的逐字节复现不足（仅 M6 完整验证，R 系是官方能力 + 推断）。
- Nikon 17 B 认证消息的字段布局存在两种社区解读（`timestamp(8)+device(4)+nonce(4)` vs `nonce(8)+device(8)`），**不要在规范里写死**，须按机型抓包确认。
- Sony `W01`/`CC00` 的启动 AP 命令序列；`Access Authen.` 作为第二层凭证的必要性；`0xC240` 类事件是否覆盖机身快门。
