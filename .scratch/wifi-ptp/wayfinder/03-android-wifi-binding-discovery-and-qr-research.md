# Android 7–15 相机热点路由绑定、局域网发现与扫码配网机制调研

Type: research
Status: resolved

## Question

1. 手机连接「无外网的相机自建 Wi-Fi 热点」时，Android 7–9（API 24–28）与 Android 10–15（API 29–36）的网络路由行为有何差异？`WifiNetworkSpecifier` + `ConnectivityManager.requestNetwork()` + `Network.bindSocket()`（对比 `bindProcessToNetwork()`）在系统弹窗、切后台保持连接、蜂窝数据并存及断连释放上的真实约束是什么？当用户在系统设置中已先连上相机 Wi-Fi 时，App 如何可靠定位对应 `Network` 并绑定 TCP Socket？
2. 针对「同局域网路由器」与「手机开个人热点给相机连」两种 STA 拓扑，Android 10+ 封禁 `/proc/net/arp` 后，mDNS（`NsdManager`）、UPnP/SSDP 多播（`WifiManager.MulticastLock` + 绑定接口的 `DatagramSocket`）与热点网关发现的可行性及权限矩阵（`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_MULTICAST_STATE`、`NEARBY_WIFI_DEVICES` vs `ACCESS_FINE_LOCATION`）分别是什么？
3. Canon / Nikon / Sony 机身屏幕展示的 Wi-Fi 配网二维码具体采用什么载荷格式（标准 `WIFI:S:...;T:...;P:...;;`、厂商自定义 URL/字符串或混合格式）？在 `minSdk 24`、无 Play 商店强依赖（GitHub Release 直发 APK）且控制包体增量的前提下，本地二维码扫码方案（如 CameraX + ZXing / ML Kit bundled vs unbundled 等）的体积、许可证与离线可用性对比如何？

## Answer

[`docs/research/2026-11-29-android-wifi-binding-discovery-and-qr.md`](../../../docs/research/2026-11-29-android-wifi-binding-discovery-and-qr.md)

> 版本口径：题面写「Android 10–15（API 29–36）」，但 API 36 是 Android 16（Android 15 为 API 35）。报告按 **API 24–36** 覆盖，并在必要处提示 API 37（Android 17）的 `ACCESS_LOCAL_NETWORK` 即将变化。

### 1. 相机热点路由绑定与 `Network` 定位（Q1）

- **不存在跨版本契约**：没有「连上相机 Wi-Fi 后所有流量就稳定走 Wi-Fi」这回事。Android 9 AOSP 的未验证 Wi-Fi 仍可参与默认网评分（`explicitlySelected && acceptUnvalidated` 甚至拿最高分），是否切蜂窝由 `avoidBadWifi` / 运营商 / OEM overlay 决定；Android 10+ 明确「无 Internet 的网络在存在另一条有 Internet 网络时得分为 0」，且使用 Network Request API 时会关闭自动选网并建立 no-internet LAN。**24–28 与 29–36 都必须显式绑定**。
- **API 29+ 正确入口**：`WifiNetworkSpecifier.Builder().setSsid/setWpa2Passphrase` → `NetworkRequest`（`TRANSPORT_WIFI` + `removeCapability(NET_CAPABILITY_INTERNET)`）→ `ConnectivityManager.requestNetwork()`，需要 `CHANGE_NETWORK_STATE`。它是**仅本应用可用、无 Internet 的临时网络**，不是 `WifiNetworkSuggestion`、也不是静默连接。
  - **系统弹窗与记忆**：首次弹系统对话框；批准按「App + AP」缓存，对同一 AP 的**具体请求**（精确 SSID/BSSID）可跳过确认；用 `SSID pattern`/`BSSID pattern` 则**每次都要**用户批准；用户在设置里「忘记」该网络后缓存失效。
  - **前台硬约束**：AOSP `WifiNetworkFactory.acceptRequest()` 对带 specifier 的请求做前台检查，非前台直接拒绝并走 `onUnavailable()`；因此**请求必须由前台应用/前台服务发起**。请求与进程绑定，「live until released via `unregisterNetworkCallback()` or the calling application exits」——**进程被杀/退出，系统可随时拆除网络**，长传输必须用前台服务并在 `onLost` 后重请求。
  - **单/双 STA**：单 STA 设备上 specifier 会占用主 STA，可能临时挤掉正在上网的 Wi-Fi，释放后是否自动回原 Wi-Fi 无强契约；API 31+ `isStaConcurrencyForLocalOnlyConnectionsSupported()` 为 true 时可作 secondary 连接与主连接并存。
- **API 24–28**：`WifiManager.addNetwork()` + `enableNetwork()` 可用（**API 29 起对 `targetSdk>=29` 恒返回 -1/false**），连接后同样要显式绑定；更稳的产品路径是**引导用户在系统 Wi-Fi 设置里手动连相机 AP**，App 只负责「找到 Network + 绑定」，避免 OEM 限制与额外权限审查。
- **绑定分两层，`bindProcessToNetwork()` 不作首选**：`Network.getSocketFactory().createSocket()` 或 `network.bindSocket(unconnectedSocket)`（TCP）、`network.bindSocket(datagramSocket)`（UDP/SSDP，API 22+）、`network.openConnection()`（HttpURLConnection）。官方原文明确「优先使用单独绑定的 Socket」；`bindProcessToNetwork()` 会把**该进程未来所有 Socket 与主机名解析**都钉到无 Internet 的相机 Wi-Fi（云端/遥测全断），且相机断电时所有 Socket 一起失效——仅在底层库无法注入 `SocketFactory` 时临时用，并在 `finally`/`onLost` 里 `bindProcessToNetwork(null)` 解绑。
- **用户已手动连上相机热点时**：用 `registerNetworkCallback(NetworkRequest(TRANSPORT_WIFI))` 枚举 Wi-Fi `Network`（`getAllNetworks()` 在 API 31 弃用），**不要重复发起 specifier**。识别顺序：① SSID 匹配（`WifiInfo.getSSID()` 需位置权限；Android 12+ 默认脱敏，必须用带 `FLAG_INCLUDE_LOCATION_INFO` 的 `NetworkCallback` 且位置开关开启）；② 「唯一没有 `NET_CAPABILITY_INTERNET` 的 Wi-Fi」（无位置权限时的近似，家里 Wi-Fi 与相机 Wi-Fi 同连时无法区分）；③ BSSID/网关匹配；④ 让系统选择器弹窗。绑定用 per-socket；`getActiveNetwork()` 返回的常是蜂窝默认网，**不能**拿它判断相机网络。

### 2. 局域网发现、拓扑与权限矩阵（Q2）

- **先分拓扑**：路由器 LAN（网关是路由器）、相机自身热点（网关就是相机）、手机个人热点（网关是手机自己）。三种拓扑的发现重点不同，网关探测只在「相机是 AP」时有效。
- **`/proc/net` 在 API 29+ 被封**（含 `/proc/net/arp`，读取即 `EACCES`），没有公开的邻居表 API；手机热点**没有公开的客户端 IP 枚举**（`SoftApCallback#onConnectedClientsChanged`、`TetheringEventCallback#onClientsChanged` 属系统/Settings 权限；API 36 `TetheringManager` 公开回调只给 `onTetheredInterfacesChanged` 接口列表）。发现必须回到协议层或有界扫描。
- **mDNS（`NsdManager`）**：API 33+ 才有带 `Network` 的 `discoverServices` 重载——**必须用**，否则「蜂窝为默认、相机 Wi-Fi 非默认」时可能无结果或来自错网；API 34+ 新增 `registerServiceInfoCallback`。API 24–32 只有旧接口（无 Network 参数，是否覆盖非默认接口无公开契约）；**API ≤32（及未升 T extensions 7 的 Android 13）必须手动 `WiFiManager.MulticastLock`** 才能收 mDNS，T ext 7 起前台由系统托管（用 `SdkExtensions.getExtensionVersion(TIRAMISU) >= 7` 判断，而非只看 `SDK_INT`）。tethering downstream 上 `NsdServiceInfo.getNetwork()` 可能为 null，但 `getHostAddresses()` 仍可用。
- **SSDP 要三件套同时做**：`CHANGE_WIFI_MULTICAST_STATE` + `MulticastLock.acquire()`（否则 Wi-Fi 栈过滤多播）、`MulticastSocket.setNetworkInterface()` + `joinGroup()`（控制收发接口）、`network.bindSocket(datagramSocket)`（否则蜂窝为默认时会从错接口发 M-SEARCH）。只做其中一两项是常见失败模式。
- **发现顺序（报告 §4.8）**：先绑定相机 `Network` → mDNS（33+ 指定 Network）→ SSDP（Sony 用官方 ST）→ 网关探测（仅相机 AP）→ 有界子网扫描（/24 并发 TCP 探测 15740/8080/64321 等，超时 300–800 ms，**不扫 /16**、不全端口）→ 仍失败则要求用户在相机屏幕读 IP。
- **权限矩阵要点**：常备 `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`；`requestNetwork()` 自 API 29 需 `CHANGE_NETWORK_STATE`；SSDP 需 `CHANGE_WIFI_MULTICAST_STATE`；QR 需 `CAMERA`；读 SSID/扫描在 target 29+ 仍要 `ACCESS_FINE_LOCATION`（API 33+ 的 `NEARBY_WIFI_DEVICES` **不能**替代它），若只在 33+ 用 local-only hotspot 可声明 `NEARBY_WIFI_DEVICES`(`neverForLocation`) + `ACCESS_FINE_LOCATION`(`maxSdkVersion=32`)，但一旦要读 SSID 就必须恢复 fine location 申请。`NEARBY_WIFI_DEVICES` 属「附近设备」权限组，与 `BLUETOOTH_SCAN/CONNECT` 共享一次系统弹窗。API 37 的 `ACCESS_LOCAL_NETWORK` 未来需复查。

### 3. 配网二维码载荷与离线扫码选型（Q3）

- **重要修正：Canon / Nikon 机身二维码不是 Wi-Fi 凭据 QR。** Canon 手册里的 QR 只用于跳转 Google Play / App Store 安装 Camera Connect，SSID/密码以**文本**显示（SSID 常以 `_Canon0A` 结尾）；Nikon AP 模式也是文本显示，SnapBridge 首次配对是蓝牙 + 6 位认证码，Nikon Imaging Cloud 的 QR 是 URL/访问码。三家官方手册覆盖的机型中，**只有 Sony 在机身提供 Wi-Fi 凭据 QR**。
- **Sony 私有格式**：`W01:S:<SSID 后缀>;P:<密码>;C:<机型>;M:<硬件 ID>;`（无 Sony 官方字段规范，多个独立解码样本一致，置信中）。`S` 可能只是后缀（需拼成 `DIRECT-<S>:<C>`），也可能已是完整 `DIRECT-…`；无安全类型字段，按 WPA2-PSK 试连、失败回退手动；`M` 不可当 MAC 做安全校验。**标准 `WIFI:`**（ZXing Barcode Contents 为事实规范）：`WIFI:T:WPA;S:ssid;P:pass;;`，字段顺序任意、结尾 `;;`、`\ ; , " :` 需反斜杠转义。
- **解析策略**：先 `WIFI:`，再 `W01:`；其它前缀（Canon/Nikon 的 URL）识别后提示「请手动输入相机屏幕上的 SSID/密码」，并提供手动 SSID/密码输入与相册图片导入兜底。
- **体积实测与选型**（Maven/AAR 原始字节，R8 前上限）：

| 方案 | 体积 | 许可/离线 | 结论 |
|---|---|---|---|
| `com.google.zxing:core:3.5.4` | jar **610,364 B**（R8 后约 200–400 KB） | Apache-2.0、纯 Java、无 GMS、无遥测 | **首选解码**（Android 系统 Settings 自身也用 ZXing core） |
| CameraX 1.6.1（core/camera2/lifecycle/view） | 四个 AAR 合计 **2,567,439 B** | Apache-2.0、离线可用 | **首选预览**；仅需预览/对焦/生命周期 |
| Camera2 + ZXing（自写预览） | ≤610 KB + 代码量 | Apache-2.0 | 体积硬约束时的替代（`ImageReader` YUV → `PlanarYUVLuminanceSource`） |
| ML Kit `barcode-scanning:17.3.0` bundled | 主 AAR **9,898,786 B**；+5 个传递 AAR 合计 **11,470,737 B**；两 ABI native **8,191,160 B**；模型 assets 880,888 B | **ML Kit Terms（非 OSS）**、有遥测条款、GMS 客户端库 | **排除**（官方「约 2.4 MB」与实测口径差一个量级，且不符合无 GMS / 可审计定位） |
| BoofCV 1.6.0 QR 路径 | 7 个 jar 合计 **8,890,064 B** | Apache-2.0 | 排除（为扫一个 QR 不划算） |
| `zxing-android-embedded:4.3.0` | AAR 151,839 B（绑定 core 3.4.1） | Apache-2.0、2021 后停更 | 排除（旧 Activity 封装，难嵌入 ViewBinding UI） |

**仍存不确定（需真机/构建实测）**：

- Sony `W01` 无官方字段规范：`S` 是后缀还是完整 SSID、`P` 字符集、尾分号可选性需在目标机型抽样。
- Android 7–9 的 OEM 默认路由差异（`avoidBadWifi` 默认值、运营商配置）需 Android 7/8/9 真机验证。
- specifier 已连接后的后台持久性、OEM 省电策略、单 STA 释放后是否回到原 Wi-Fi，均无强契约。
- 手机热点下游 `NetworkInterface` 能否稳定拿到 AP 子网；ML Kit 引入后的真实 APK 增量需 R8 后对比；API 37 权限模型待复查。
- Canon/Nikon 未来固件是否新增 Wi-Fi 凭据 QR（本结论只覆盖官方手册命中的机型）。
