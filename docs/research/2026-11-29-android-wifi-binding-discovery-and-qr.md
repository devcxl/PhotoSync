# Android 7–16 相机 Wi-Fi 绑定、局域网发现与扫码配网调研

**日期**: 2026-11-29
**状态**: 调研（Wayfinder Research 工单）
**范围**: `minSdk 24`、`targetSdk 36` 的 PhotoSync；只回答机制、API 边界、权限与选型，不设计具体 UI/代码。
**引用约定**: 正文用 `[S#]` 指向文末来源；规范/API 原文尽量逐字引用，二手来源显式标注「二手」。

> 版本说明：题面写「Android 10–15（API 29–36）」，但 API 36 对应 Android 16，Android 15 是 API 35。
> 本文按 **API 24–36** 覆盖，另在必要处提示 API 37（Android 17）的即将变化。

---

## 1. 结论摘要

1. **API 29+ 的正确入口是 `WifiNetworkSpecifier` + `ConnectivityManager.requestNetwork()`，不是 `WifiManager.addNetwork()`。**
   Android 10 起后者对 `targetSdk >= 29` 的应用直接返回 `-1`/`false`，官方明确把「连接相机/IoT」场景指向 Network Request API。[S1][S2][S3][S4]
2. **`WifiNetworkSpecifier` 建立的是一条「仅本应用可用、无 Internet」的临时网络。**
   它需要用户首次确认（系统对话框），批准后按「应用 + AP」缓存；请求未释放/应用进程存活期间通常保持，但系统仍可随时释放；`unregisterNetworkCallback` 或进程退出时系统会拆除网络。[S2][S5][S6][S7]
3. **请求必须由前台应用/服务发起。**
   AOSP `WifiNetworkFactory.acceptRequest()` 对带 specifier 的请求执行前台检查，非前台直接拒绝并以 `onUnavailable` 结束；系统对话框本身也要求前台。[S7]
4. **绑定网络要分两层：`WifiNetworkSpecifier` 负责「连上」，`Network.bindSocket()` / `Network.getSocketFactory()` 负责「走对网」。**
   `bindProcessToNetwork()` 可用但官方明确「优先使用单独绑定的 Socket」；它会把该进程未来所有 Socket 和 DNS 都绑到相机 Wi-Fi，导致云端/统计等流量断网，且网络断开时所有 Socket 失效。[S8][S9][S10]
5. **Android 7–9 与 10+ 的默认路由行为不同，但都不是「连上相机 Wi-Fi 就自动把所有流量送过去」的稳定契约。**
   Android 9 AOSP 中未验证 Wi-Fi 仍可参与默认网评分，`explicitlySelected && acceptUnvalidated` 甚至拿最高分；是否切到蜂窝由 `avoidBadWifi` / 运营商 / OEM overlay 决定。[S11]
   Android 10+ 的 Wi-Fi 选择文档明确：无 Internet 的 Wi-Fi 在存在另一条有 Internet 的网络时得分为 0；应用使用 Network Request API 时会关闭自动选网并建立 no-internet LAN。[S12]
   因此 **24–28 与 29–36 都需要显式绑定**，只是 29+ 多了一个官方「连接」API。
6. **用户已在系统设置里手动连上相机热点时，不要重复发起 specifier 请求。**
   用 `registerNetworkCallback(TRANSPORT_WIFI)` 枚举 Wi-Fi `Network`，按 SSID/BSSID（需要位置权限）或「唯一没有 `NET_CAPABILITY_INTERNET` 的 Wi-Fi」识别，然后对相机 Socket 做 per-socket 绑定。Android 12+ 的 `getNetworkCapabilities()` 默认脱敏 `WifiInfo`，要拿 SSID 必须用带 `FLAG_INCLUDE_LOCATION_INFO` 的 `NetworkCallback` 并持有位置权限。[S13][S14][S15][S16]
7. **Android 10+ 封禁 `/proc/net`（含 `/proc/net/arp`），ARP 表不再是发现手段。**
   官方替代是 `NsdManager`（mDNS）、SSDP/UPnP 多播、以及从 `LinkProperties.routes` 取默认网关；手机个人热点场景没有公开 API 枚举客户端 IP。[S17][S18][S19][S20]
8. **mDNS 在 API 33 才有「指定 Network」的 `discoverServices` 重载；API 34 才有 `registerServiceInfoCallback`。**
   API 24–32 只能走旧的无 Network 参数接口，且 Android 12 及以下必须手动持有 `WifiManager.MulticastLock` 才能收 mDNS；T Extensions 7 起前台由系统托管。[S18][S21][S22]
9. **SSDP 要同时做三件事：`CHANGE_WIFI_MULTICAST_STATE` + `MulticastLock`、`MulticastSocket.setNetworkInterface()`/`joinGroup()`、以及 `Network.bindSocket(DatagramSocket)`。**
   只 acquire 锁不绑网，在「蜂窝为默认、相机 Wi-Fi 非默认」时会从错误接口发出 M-SEARCH；只绑网不拿锁，Wi-Fi 栈会把多播包过滤掉。[S23][S24][S25]
10. **Canon / Nikon 机身屏幕上的 QR 不是 Wi-Fi 凭据二维码。**
    Canon 官方手册里的 QR 只用于跳转 Google Play / App Store 安装 Camera Connect；SSID/密码以文本显示（SSID 常以 `_Canon0A` 结尾）。[S26][S27][S28]
    Nikon 的 Wi-Fi AP 模式显示 SSID/密码文本；SnapBridge 首次配对是蓝牙 + 6 位认证码；Nikon Imaging Cloud 的 QR 是 URL/访问码，不是 Wi-Fi payload。[S29][S30][S31]
    这是对本工单前提的重要修正：在三家官方手册覆盖的机型中，**只有 Sony 在机身上提供 Wi-Fi 凭据 QR**。
11. **Sony 的 Wi-Fi QR 是 `W01:S:<ssid后缀>;P:<密码>;C:<机型>;M:<硬件ID>;` 的私有格式。**
    Sony 官方帮助只承诺「扫描 QR 后注册该相机的 SSID（`DIRECT-xxxx`）和密码」，没有公开 payload 字段规范；`W01` 字段来自多个独立设备的解码样本，属于逆向结论，置信度中。[S32][S33][S34][S35][S66][S67]
12. **在「minSdk 24 + GitHub 直发 APK/AAB + 无 GMS 也要离线可用 + 控制体积」下，首选 ZXing `core`（Apache-2.0，纯 Java）+ CameraX（Apache-2.0）。**
    实测 `zxing core 3.5.4` jar 为 **610,364 B**；CameraX 1.6.1 四个 AAR 合计 **2,567,439 B**（classes.jar 未压缩合计 2,666,023 B）。
    ML Kit bundled `barcode-scanning 17.3.0` 的 AAR 为 **9,898,786 B**，两级 ABI 的 `libbarhopper_v3.so` 原始大小合计 **8,191,160 B**，另有约 2.55 MB classes 与 0.88 MB 模型；官方文档却写「约 2.4 MB」，两者口径明显不同，必须以本项目构建实测为准。[S36][S37][S38]
    BoofCV 1.6.0 的 QR 所需 jar 合计 **8,890,064 B**，且 API 更低层，不适合只为扫一个 QR 引入。[S39]

**总体置信度**：Android API/权限/生命周期 **高**（官方文档 + AOSP 源码）；Canon/Nikon 无凭据 QR **高**（官方手册一致）；Sony `W01` **中**（缺官方格式文档）；Android 7–9 的 OEM 默认路由 **中**（AOSP 可核对，但 OEM/运营商 overlay 差异大）；体积数字 **高**（直接测量 Maven/AAR 字节），但最终 APK 增量需 R8 后实测。

---

## 2. 版本与 API 对照表

| API | Android | 与本题相关的关键变化 |
|---:|---|---|
| 24 | 7.0 | `Network.bindSocket(Socket)` 已可用（API 21+）；无 `WifiNetworkSpecifier` |
| 25 | 7.1 | 同上 |
| 26 | 8.0 | Wi-Fi 扫描权限收紧；`startLocalOnlyHotspot()` 可用 |
| 27 | 8.1 | 扫描结果可用 fine/coarse/`CHANGE_WIFI_STATE` 任一权限 |
| 28 | 9.0 | 扫描需 fine/coarse + `CHANGE_WIFI_STATE` + 位置服务开启 |
| 29 | 10 | `WifiNetworkSpecifier` / `WifiNetworkSuggestion` 引入；`addNetwork`/`enableNetwork` 对 target 29+ 失效；`/proc/net` 封禁 |
| 30 | 11 | `ACTION_WIFI_ADD_NETWORKS`；`WifiNetworkSpecifier` 无关键新增 |
| 31 | 12 | `NetworkCallback.FLAG_INCLUDE_LOCATION_INFO`；`getConnectionInfo`/`getDhcpInfo` 弃用；`getAllNetworks` 弃用；`isStaConcurrencyForLocalOnlyConnectionsSupported` |
| 32 | 12L | 无本题关键变化 |
| 33 | 13 | `NEARBY_WIFI_DEVICES`；`NsdManager` 指定 `Network` 的 `discoverServices` 重载；`NsdServiceInfo.getNetwork()` |
| 34 | 14 | `NsdManager.registerServiceInfoCallback`；`NsdServiceInfo.getHostAddresses()`；`WifiNetworkSpecifier.Builder.setPreferredChannelsFrequenciesMhz` |
| 35 | 15 | 无本题关键变化（`DiscoveryRequest` 系列继续扩展） |
| 36 | 16 | `startLocalOnlyHotspotWithConfiguration`；`TetheringManager` 公开 API（仅接口列表，不含客户端 IP） |
| 37 | 17（未来） | `ACCESS_LOCAL_NETWORK` 本地网络权限；NSD 增加按服务授权的路径 |

> API 37 不在本工单范围，但会直接影响「局域网发现」的权限模型，建议在 targetSdk 37 前复查。[S18][S40]

---

## 3. Q1：无外网相机热点路由绑定（API 24–36）

### 3.1 默认路由：Android 7–9 vs Android 10+

**先给结论**：不存在「连上相机 Wi-Fi 后，所有 App 流量就稳定走 Wi-Fi」的跨版本契约。

#### Android 7–9（API 24–28）

AOSP Android 9 的 `NetworkAgentInfo.getCurrentScore()` 是理解这段行为的关键：[S11]

```java
// Android 9 AOSP, NetworkAgentInfo.java
if (networkMisc.explicitlySelected && (networkMisc.acceptUnvalidated || pretendValidated)) {
    return ConnectivityConstants.MAXIMUM_NETWORK_SCORE;
}
int score = currentScore;
if (!lastValidated && !pretendValidated && !ignoreWifiUnvalidationPenalty()) {
    score -= ConnectivityConstants.UNVALIDATED_SCORE_PENALTY;
}
if (score < 0) score = 0;
```

以及：

```java
private boolean ignoreWifiUnvalidationPenalty() {
    boolean isWifi = networkCapabilities.hasTransport(TRANSPORT_WIFI) &&
            networkCapabilities.hasCapability(NET_CAPABILITY_INTERNET);
    boolean avoidBadWifi = mConnService.avoidBadWifi() || avoidUnvalidated;
    return isWifi && !avoidBadWifi && everValidated;
}
```

含义：

- **未验证的 Wi-Fi 仍可参与默认网选择**，只是被扣分；如果它是用户显式选择且用户接受「无 Internet 也使用」，它可以拿到最高分，成为默认网。
- 是否切到蜂窝由 `avoidBadWifi`（运营商配置 / OEM overlay / 设置里的「避免不良 Wi-Fi」）决定；开启时系统可能把默认网留给蜂窝，但 Wi-Fi 仍可连接。
- 因此 Android 7–9 的实际行为**因机型/运营商而异**：有的机器连上相机热点后默认网就是 Wi-Fi（所有流量走相机，外网断）；有的机器保持蜂窝为默认，Wi-Fi 仅作为本地链路。应用不能假设其中任何一种。

> 证据边界：上面是 Android 9 AOSP 源码；Android 7/8 使用同一套整数评分/`NetworkAgentInfo` 框架，但具体 overlay 值因设备而异。置信度中。

#### Android 10–16（API 29–36）

AOSP 的 Wi-Fi 网络选择文档给出了更明确的规则：[S12]

> “A network that was previously detected to have no internet gets a score of 0 if the device is connected to another network that has internet access.”

> “Automatic network connection is disabled while an app uses the Wi-Fi Network Request API, which overrides the system and creates a no-internet LAN, except on devices that support dual concurrent stations.”

> “The network is validated (connected to the internet) or is user-approved for use without internet access.”

也就是说：

- 当蜂窝（或另一条已验证 Wi-Fi）可用时，**无 Internet 的相机 Wi-Fi 通常不会被选为系统默认网**；它仍可保持连接，但默认流量走蜂窝。
- 用户手动在设置里点「保持连接 / 仍然使用」可以把该网络标记为可用，但是否成为默认仍受系统评分与 OEM 影响。
- 如果 App 使用 `WifiNetworkSpecifier` 请求，系统会为该 App 建立一个 **no-internet 的本地网络**，并在请求期间关闭自动选网（双 STA 并发设备除外）；这时不绑定就仍然可能走蜂窝。
- AOSP 的失败表也显示：无 Internet 验证失败默认是 `DISABLED_NO_INTERNET_PERMANENT`，用户选择保留则是 `DISABLED_NO_INTERNET_TEMPORARY`；这主要影响**自动重连**，不是当前连接。[S12]

**实践结论**：

| 场景 | Android 7–9 | Android 10–16 |
|---|---|---|
| 用户手动连上相机 AP | Wi-Fi 可能是默认网，也可能因 `avoidBadWifi` 留在蜂窝 | 相机 Wi-Fi 通常保持连接但非默认；蜂窝继续为默认 |
| App 要保证相机流量走 Wi-Fi | 必须 `bindProcessToNetwork` 或 per-socket bind | 必须 per-socket bind（或 `bindProcessToNetwork`） |
| App 主动连相机 AP | 可用 `WifiManager.addNetwork`/`enableNetwork`（target<29） | 用 `WifiNetworkSpecifier` + `requestNetwork` |

### 3.2 Android 10+：`WifiNetworkSpecifier` 的适用边界

#### 3.2.1 它是什么、不是什么

- 官方定位：Network Request API「targets apps that need to connect to a peer device, such as when configuring an IoT device or **transferring files to a camera**」；结果网络「not intended to provide internet access, can't be used by the system, and can't be used by any app except the configuring app」。[S3]
- 它不是 `WifiNetworkSuggestion`。Suggestion 是「给系统提供可供自动连接的、面向 Internet 的配置」，用户按 App 批准，不是按网络批准；不适合相机本地网络。[S3][S41]
- 它不是「静默连接」：首次会弹系统对话框；用户可拒绝，App 收到 `onUnavailable()`。[S2][S5]

#### 3.2.2 构造与请求

```kotlin
val specifier = WifiNetworkSpecifier.Builder()
    .setSsid(ssid)                    // 来自 QR / 手动输入
    .setWpa2Passphrase(password)      // 或 setWpa3Passphrase / 开放网络不设置
    .apply { if (hidden) setIsHiddenSsid(true) }
    .build()

val request = NetworkRequest.Builder()
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    .setNetworkSpecifier(specifier)
    .build()

connectivityManager.requestNetwork(request, callback)
```

关键 API 事实：

- `WifiNetworkSpecifier` 与 `Builder` 都是 **API 29+**。[S1][S2]
- `Builder#build()` 文档明确：系统会扫描匹配的网络并弹出系统对话框，让用户选择具体 Wi-Fi 或拒绝；`SSID`/`SSID pattern` 二选一，`BSSID`/`BSSID pattern` 二选一。[S2]
- `setSsid` 接受 Unicode；`setWpa2Passphrase` 要求 ASCII；`setWpa3Passphrase` 用于 WPA3-SAE；`setIsEnhancedOpen` 用于 OWE；`setIsHiddenSsid` 用于隐藏 SSID。[S2]
- `requestNetwork()` 要求调用方持有 `CHANGE_NETWORK_STATE`，或具备修改系统设置的能力；否则 `SecurityException`。[S5]
- 官方示例刻意使用 `.removeCapability(NET_CAPABILITY_INTERNET)`，因为相机 AP 通常没有 Internet 能力。[S2][S5]

#### 3.2.3 系统确认弹窗与「记住批准」

- 首次请求：系统对话框，用户选择网络并确认；拒绝/连接失败 -> `onUnavailable()`。[S2][S5]
- 批准后，系统按「App + 特定 AP」缓存批准；后续对同一 AP 的**具体请求**可跳过用户确认，自动连接。[S5]
- 如果用 `SSID pattern` / `BSSID pattern` 这种非具体请求，**每次都要用户批准**。[S5]
- 如果用户在系统设置里「忘记」该网络，缓存批准被移除，后续请求重新弹窗。[S5]

#### 3.2.4 生命周期与后台风险（重点）

官方 `requestNetwork()` 文档原文：[S5]

> “This `NetworkRequest` will live until released via `unregisterNetworkCallback()` or the calling application exits, at which point the system may let go of the network at any time.”

AOSP `WifiNetworkFactory` 的释放路径：[S7]

```java
protected void releaseNetworkFor(NetworkRequest networkRequest) {
    ...
    Log.i(TAG, "App released connected request, cancelling " + ...);
    teardownForConnectedNetwork();
    ...
}
```

以及前台检查：[S7]

```java
// Only allow specific wifi network request from foreground app/service.
if (!mWifiPermissionsUtil.checkNetworkSettingsPermission(requestorUid)
        && !mFacade.isRequestFromForegroundAppOrService(context, packageName)) {
    Log.e(TAG, "Request not from foreground app or service. Rejecting ...");
    releaseRequestAsUnfulfillableByAnyFactory(networkRequest);
    return false;
}
```

结论：

- **请求发起时必须前台**（或前台服务；系统设置权限的 App 例外）。后台直接请求会被拒绝并走 `onUnavailable`。
- 请求本身与 App 进程绑定：进程被杀/退出，系统可随时释放网络；`unregisterNetworkCallback` 会主动拆除本地网络。
- 因此「切后台」有两个风险：(a) 请求发起时不在前台 -> 直接失败；(b) 已连接后进程被系统回收 -> 网络被拆除。长时间传输应使用前台服务/保持前台，并在 `onLost` 后重新请求。
- 单 STA 设备上，`WifiNetworkSpecifier` 会占用主 STA，可能临时挤掉当前 Internet Wi-Fi；释放后是否自动回到原 Wi-Fi 并非强契约，OEM 行为有差异（现场案例见 [S49]）。双 STA 设备（API 31+ `isStaConcurrencyForLocalOnlyConnectionsSupported()`）可把 local-only 作为 secondary 连接，主连接继续供 Internet。[S1][S42]

#### 3.2.5 连接后如何绑定

- `onAvailable(network)` 拿到 `Network`；`onCapabilitiesChanged`/`onLinkPropertiesChanged` 拿到能力和路由。[S5][S15]
- 对 TCP：`network.getSocketFactory().createSocket()`，或 `network.bindSocket(unconnectedSocket)` 后再 `connect()`。[S9][S10]
- 对 UDP/SSDP：`network.bindSocket(datagramSocket)`（API 22+，socket 必须未 connected）。[S9]
- 对 `HttpURLConnection`：`network.openConnection(url)`（API 21+）。[S10]
- `bindProcessToNetwork(network)` 也可行，但见 §3.4 的风险。

### 3.3 Android 7–9：没有 Specifier 时怎么做

- `WifiManager.addNetwork(WifiConfiguration)` + `enableNetwork(netId, true)` 在 API 24–28 可用；API 29 起弃用，且对 `targetSdk >= 29` 的应用**总是返回 -1/false**。[S43][S44]
- `WifiConfiguration` 需要设置 `SSID`、`preSharedKey`、`allowedKeyManagement`（WPA2-PSK）；`addNetwork` 后 `enableNetwork` 触发连接。
- 权限：`CHANGE_WIFI_STATE`（normal）；如果还要读扫描结果/SSID，另需位置权限（见 §3.5）。
- 连接后同样要 `bindProcessToNetwork` / `Network.bindSocket`，因为 Android 7–9 也可能因 `avoidBadWifi` 让蜂窝保持默认。
- 更稳的 UX：引导用户到系统 Wi-Fi 设置手动连接相机 AP，然后 App 只负责「查找 Network + 绑定」。这避免 OEM 对 `addNetwork` 的限制和「App 改系统网络」的额外权限/隐私审查。

### 3.4 `bindProcessToNetwork()` vs `Network.bindSocket()`

| 维度 | `bindProcessToNetwork(network)` | `Network.bindSocket(socket)` / `getSocketFactory()` |
|---|---|---|
| API | 23+ | `Socket` 21+；`DatagramSocket` 22+；`FileDescriptor` 23+ |
| 作用范围 | 当前进程未来所有 Socket + 主机名解析 | 单个 Socket |
| 是否影响 DNS | 是，全部解析限制到该网络 | 可用 `network.getAllByName()` 做网络内解析 |
| 网络断开后果 | 所有绑定的 Socket 失效 | 仅该 Socket 失效 |
| 官方建议 | 可用，但「优先使用单独绑定的 Socket」 | 推荐 |
| 适用 | 临时、所有流量都只应走相机的小工具 | 相机 PTP/IP、SSDP、HTTP 控制等精确绑定 |

原文：[S8]

> “Binds the current process to `network`. All Sockets created in the future ... will be bound to `network`. All host name resolutions will be limited to `network` as well. ... Using individually bound Sockets ... is preferred to calling `bindProcessToNetwork`.”

原文：[S9]

> “All data traffic on the socket will be sent on this `Network`, irrespective of any process-wide network binding set by `bindProcessToNetwork()`.”

**对 PhotoSync 的建议**：

- 不要全局 `bindProcessToNetwork` 到相机 Wi-Fi。相机 AP 无 Internet，会把 App 的云端/遥测/更新检查全部断掉；而且一旦相机断电，所有 Socket（包括 UI 线程正在用的）都会失效。
- 用 `Network.getSocketFactory()` 创建 PTP/IP 的 TCP Socket；用 `network.bindSocket(datagramSocket)` 发 SSDP；HTTP 控制用 `network.openConnection()`。
- 如果确实需要进程级绑定（例如底层库只接受静态 `Socket`），必须在 `finally`/`onLost` 中 `bindProcessToNetwork(null)` 解绑，并接受「期间全部流量走相机」的代价。
- 绑定前要确认 `Network` 仍 valid；`bindProcessToNetwork` 返回 `false` 表示网络已失效。[S8]

### 3.5 用户已手动连上相机热点：如何查找并绑定

#### 3.5.1 枚举 Wi-Fi Network

推荐（API 21+，替代 `getAllNetworks()`）：[S15][S45]

```kotlin
val request = NetworkRequest.Builder()
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    .build()

connectivityManager.registerNetworkCallback(request, object : NetworkCallback() {
    override fun onAvailable(network: Network) { ... }
    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        val wifiInfo = caps.transportInfo as? WifiInfo
        ...
    }
    override fun onLost(network: Network) { ... }
})
```

- `getAllNetworks()` 在 API 31 弃用；新代码用 `registerNetworkCallback`。[S45]
- `NetworkCapabilities.getTransportInfo()` 是 API 29+；返回 `WifiInfo`（或 null/其他类型）。[S46]
- `registerNetworkCallback` 不会要求系统维持网络，只监听已存在/匹配的网络；`requestNetwork` 会尝试拉起并维持网络。二者语义不同。[S5]

#### 3.5.2 识别「相机那个 Wi-Fi」

按可靠性排序：

1. **SSID 匹配（需要位置权限）**
   - `WifiInfo.getSSID()` 返回带双引号的 SSID；无权限时返回 `UNKNOWN_SSID`（`<unknown ssid>`）。[S16]
   - `WifiInfo` 类文档明确：SSID/BSSID/networkId 等位置敏感字段要求与 `getScanResults()` 相同的权限；否则 SSID 被脱敏、BSSID 为 `02:00:00:00:00:00`、`networkId` 为 `-1`。[S16]
   - Android 12+ 默认 `getNetworkCapabilities()`/`onCapabilitiesChanged()` 会脱敏 `WifiInfo`；要读 SSID/BSSID，必须使用 `NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)`，并且持有位置权限、位置开关开启。[S14][S47]
   - Android 13+ 的 `NEARBY_WIFI_DEVICES` **不能**替代 fine location 读取 SSID/扫描结果；官方仍把 `getScanResults()`/`startScan()` 列为需要 `ACCESS_FINE_LOCATION`。[S48]
2. **「唯一没有 `NET_CAPABILITY_INTERNET` 的 Wi-Fi」**
   - `NetworkCapabilities.hasCapability(NET_CAPABILITY_INTERNET)` 表示网络「被配置为可访问 Internet」，不是实际可达；本地相机 AP 通常没有该能力。[S46]
   - 如果设备同时连着家里 Wi-Fi + 相机 Wi-Fi，且没有位置权限，这个方法无法区分两者；只能让用户二选一或改用 specifier 的系统选择器。
3. **BSSID / 网关匹配**
   - 有位置权限时可用 `WifiInfo.getBSSID()`；或先拿到 `LinkProperties` 默认网关，再用网关地址匹配相机厂商默认（Sony 常见 `192.168.122.1`，见官方 API 指南示例）。[S13][S35]
4. **让系统弹选择器**
   - 如果用户没有手动连，或 App 无法读 SSID，直接用 `WifiNetworkSpecifier` + 已知 SSID 请求；系统对话框让用户确认。这是「不需要位置权限也能选对网络」的路径，但每次首次/非具体请求都要用户操作。[S2][S5]

#### 3.5.3 绑定

```kotlin
// 以 PTP/IP TCP 为例
val socket = network.getSocketFactory().createSocket()
socket.connect(InetSocketAddress(cameraIp, 15740), timeoutMs)
```

或：

```kotlin
val socket = Socket()
network.bindSocket(socket)           // socket must not be connected
socket.connect(InetSocketAddress(cameraIp, 15740), timeoutMs)
```

- `Network` 在 `onLost` 后不可用；`getSocketFactory` 产出的 Socket 在该网络断开后也会失效。[S10]
- 如果相机 IP 未知：先通过 mDNS/SSDP/网关探测拿到 IP（§4），再建连。
- 蜂窝并存：不要用 `getActiveNetwork()` 判断「当前网」；它返回系统默认网，可能是蜂窝。用 `registerNetworkCallback` 找到 Wi-Fi `Network` 并绑定相机 Socket，其他 Socket 保持默认蜂窝，从而「相机本地通信 + 外网不断」可同时成立。[S15]

### 3.6 双卡/蜂窝/VPN 的边界

- 双卡：`getAllNetworks()`/回调可能返回多条蜂窝；只筛 `TRANSPORT_WIFI` 即可，不需要关心蜂窝数量。
- 蜂窝默认：见 §3.5.3，per-socket 绑定可同时保留外网。
- VPN：`NetworkCapabilities` 可能带 VPN transport；`bindProcessToNetwork` 到 Wi-Fi 可能绕过 VPN，也可能被 VPN 拦截。AOSP `WifiNetworkFactory` 对 VPN 没有特殊放行；现场反馈有「VPN 开启时加入相机 Wi-Fi 失败」的案例（二手）。[S49]
  建议在 UI 提示「如连接失败，请暂时关闭 VPN」，并在失败时回退到系统设置手动连接。

### 3.7 Q1 推荐决策树

```
API >= 29?
├─ 是：用户未连相机 AP
│   ├─ 有 SSID/密码（QR 或手动）：WifiNetworkSpecifier + requestNetwork
│   │   ├─ onAvailable -> per-socket bind -> 传输
│   │   ├─ onUnavailable -> 引导系统 Wi-Fi 设置 / 重试
│   │   └─ 传输结束 unregister -> 网络拆除
│   └─ 用户已手动连：registerNetworkCallback(TRANSPORT_WIFI)
│       ├─ 有位置权限：SSID 匹配
│       ├─ 无位置权限：唯一非 INTERNET Wi-Fi 或让用户确认
│       └─ per-socket bind
└─ 否（24–28）：引导设置手动连接，或 addNetwork/enableNetwork
    └─ registerNetworkCallback / getAllNetworks -> per-socket bind 或 bindProcessToNetwork
```

---

## 4. Q2：局域网发现与手机热点拓扑（API 24–36）

### 4.1 三种拓扑先分清

| 拓扑 | 谁是网关 | 相机在哪 | 发现重点 |
|---|---|---|---|
| 家庭/工作室路由器 LAN | 路由器 | 相机以 STA 模式加入同一 LAN | mDNS / SSDP；子网扫描兜底 |
| 相机自身热点（手机 STA 连相机 AP） | 相机 | 相机是 AP，手机是客户端 | 网关探测（网关就是相机）+ mDNS/SSDP |
| 手机个人热点（手机 AP，相机 STA 连手机） | 手机 | 相机是手机 AP 的客户端 | mDNS/SSDP；不能靠网关探测（网关是手机自己）；无公开客户端列表 |

### 4.2 Android 10+ 封禁 `/proc/net/arp`

官方原文：[S17]

> “On devices that run Android 10 or higher, apps cannot access `/proc/net`, which includes information about a device's network state. Apps that need access to this information, such as VPNs, should use the `NetworkStatsManager` or `ConnectivityManager` class.”

影响：

- `/proc/net/arp` 读取直接 `EACCES`；依赖 ARP 表枚举局域网设备的方案在 API 29+ 失效。
- 没有公开的「ARP 缓存」API。`ConnectivityManager`/`NetworkStatsManager` 不提供邻居表。
- 手机个人热点没有公开 API 枚举下游客户端 IP；`SoftApCallback#onConnectedClientsChanged` 只在系统/Settings 权限下可用（AOSP 文档也说明部分 SoftAP API 是 system API）。[S50]
- API 36 的 `TetheringManager` 公开回调只给 `onTetheredInterfacesChanged`（接口列表），不给客户端 IP。[S51]

**结论**：发现必须回到协议层（mDNS/SSDP/主动探测），或让用户在相机屏幕上读取 IP（部分机型支持）。

### 4.3 mDNS：`NsdManager`

#### 4.3.1 基础

- `NsdManager` 基于 DNS-SD（RFC 6763）/ mDNS，API 16+。[S18]
- 旧接口 `discoverServices(serviceType, protocolType, DiscoveryListener)` 从 API 16 可用；`DiscoveryListener` 也是 API 16。[S18]
- API 33 新增指定 `Network` 的重载：[S18]
  - `discoverServices(String serviceType, int protocolType, Network network, Executor executor, DiscoveryListener listener)`
  - `discoverServices(String serviceType, int protocolType, NetworkRequest networkRequest, Executor executor, DiscoveryListener listener)`
- API 34 新增 `registerServiceInfoCallback(NsdServiceInfo, Executor, ServiceInfoCallback)`，可持续跟踪服务信息（IP/TXT 变化），适合「相机 IP 变了」的场景。[S18][S52]
- `NsdServiceInfo.getNetwork()` API 33：返回服务所在 `Network`；**在 tethering downstream（手机热点下游）上可能为 null**，因为该接口没有对应的 `Network` 对象；但 `getHostAddresses()` 仍可用。[S53]

#### 4.3.2 接口绑定注意事项

- **API 33+**：一定要用带 `Network` 的重载，把 discovery 钉在相机 Wi-Fi 的 `Network` 上。否则在「蜂窝默认、相机 Wi-Fi 非默认」时，结果可能来自错误网络或直接没有结果。[S18]
- **API 24–32**：没有 `Network` 参数。旧实现由系统 NSD 守护进程执行，是否覆盖非默认 Wi-Fi 接口没有公开契约；不能像 API 33 那样精确指定。实践建议：
  - 尽量让相机 Wi-Fi 成为当前默认（或临时 `bindProcessToNetwork` 到相机 Wi-Fi）后再 discovery；但 `bindProcessToNetwork` 对系统 NSD 守护进程是否生效没有文档保证。
  - 如果旧接口拿不到结果，改用 §4.4 的 SSDP/UDP 自行绑定接口；这是可控路径。
- **`NsdServiceInfo.getNetwork()` 在手机热点下游为 null**：不要因为 null 就认为服务无效；用 `getHostAddresses()` 继续。[S53]

#### 4.3.3 MulticastLock：API 24–32 必须手动

`NsdManager` 类文档原文：[S18]

> “**Before T extensions 7** (Android 12 and below devices, and Android 13 devices that have not received the T extensions 7 update): Apps must manually acquire a `WifiManager.MulticastLock` to receive mDNS packets, even when the app is in the foreground.”
>
> “**Starting from T extensions 7**: The system automatically manages multicast reception for apps in the foreground. Background apps should still avoid taking the lock unless absolutely necessary to minimize battery impact.”

实现要点：

- API 24–32：`wifiManager.createMulticastLock("photosync-mdns").apply { acquire() }`，在 `onPause`/`onStop`/`finally` 释放。
- API 33+：检查 T Extensions 版本（`SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7`），满足则前台可不拿锁；不满足仍要拿。不要只用 `Build.VERSION.SDK_INT >= 33` 判断。[S18]
- `MulticastLock` 会显著增加耗电；不要长期持有。[S23]

### 4.4 SSDP / UPnP 多播

#### 4.4.1 为什么需要三件套

1. **收包**：Wi-Fi 栈默认过滤非本机地址的包；`MulticastLock` 才让应用收到多播。[S23]
2. **选接口**：`MulticastSocket.setNetworkInterface(NetworkInterface)` 控制**发送**多播的接口；`joinGroup(group, iface)` 控制**加入**哪个接口的组。[S24]
3. **走对网**：Android 10+ 多网络下，仅 `setNetworkInterface` 不一定能保证 egress 走相机 Wi-Fi；用 `Network.bindSocket(datagramSocket)`（API 22+）把 Socket 钉到该 `Network`。[S9]

#### 4.4.2 关键 API

- `WifiManager.MulticastLock`：`acquire()`/`release()`；应用退出/崩溃会自动释放；`setReferenceCounted` 控制引用计数。[S23]
- 权限：`CHANGE_WIFI_MULTICAST_STATE`（normal，API 4+）。[S54]
- `MulticastSocket`：`setNetworkInterface(NetworkInterface)`、`joinGroup(SocketAddress, NetworkInterface)`、`setTimeToLive` 均为 API 1+。[S24]
- `NetworkInterface.getByName(name)` / `getNetworkInterfaces()` / `getInterfaceAddresses()`：API 1/1/9。[S25]
- `Network.bindSocket(DatagramSocket)`：API 22+；Socket 必须未 connected。[S9]

#### 4.4.3 推荐流程

```
1. 锁定相机 Wi-Fi Network（specifier onAvailable 或手动连接枚举）
2. 取 LinkProperties.interfaceName -> NetworkInterface.getByName
3. acquire MulticastLock（CHANGE_WIFI_MULTICAST_STATE）
4. 创建 MulticastSocket(null)，reuseAddress，bind(0)
5. network.bindSocket(multicastSocket)
6. multicastSocket.setNetworkInterface(wifiInterface)
7. multicastSocket.joinGroup(239.255.255.250, wifiInterface)
8. 发 M-SEARCH（ST 按厂商/通用）
9. 收 unicast 响应；解析 LOCATION/USN/ST
10. 释放 lock / 关闭 socket
```

Sony 官方 Camera Remote API 指南给出的 SSDP 参数可直接用：[S35]

```
M-SEARCH * HTTP/1.1
HOST: 239.255.255.250:1900
MAN: "ssdp:discover"
MX: 1
ST: urn:schemas-sony-com:service:ScalarWebAPI:1
```

> 官方指南还说明：相机作为 AP 时，手机先连相机 SSID；SSDP 仅需 UPnP 的 SSDP 部分，不需要完整 UPnP 栈；响应 `LOCATION` 指向 `http://192.168.122.1:64321/dd.xml`（示例地址因机型而异）。[S35]

### 4.5 相机热点默认网关探测

#### 4.5.1 取网关

```kotlin
val lp = connectivityManager.getLinkProperties(cameraNetwork) ?: return
val gateway = lp.routes
    .firstOrNull { it.isDefaultRoute && it.gateway != null }
    ?.gateway
```

API 事实：

- `ConnectivityManager.getLinkProperties(network)` 需要 `ACCESS_NETWORK_STATE`；未知网络返回 null。[S13]
- `LinkProperties.getRoutes()` API 21+，返回该链路的 `RouteInfo` 列表（对 target <= S 的 App 只返回 unicast）。[S55]
- `RouteInfo.isDefaultRoute()`：目标前缀长度为 0 即默认路由。[S56]
- `RouteInfo.getGateway()`：返回网关/下一跳；直连路由可能为 null。[S56]
- `LinkProperties.getInterfaceName()` API 21+，用于拿 `NetworkInterface`。[S55]

#### 4.5.2 `WifiManager.getDhcpInfo()` 的退路

- `getDhcpInfo()` 从 API 31 弃用；官方建议改用 `LinkProperties`。[S57]
- 兼容性说明：在支持并发的设备上，使用 `WifiNetworkSpecifier` 的 App 可能拿到的是自己 peer-to-peer 连接的 DHCP 信息，而不是 Internet 连接；这反而是我们想要的相机连接。[S57]
- 能用 `LinkProperties` 就不要用 `DhcpInfo`；`DhcpInfo.gateway` 是 int，IPv4 only，且 API 31+ 行为受兼容性影响。

#### 4.5.3 适用边界

- **相机 AP 拓扑**：默认网关通常就是相机（Sony 官方示例 `192.168.122.1`）。拿到网关后可尝试 HTTP/HTTPS/厂商端口（Sony 64321/8080/10000，Canon CCAPI 8080，PTP/IP 15740 等）。[S35]
- **路由器 LAN**：网关是路由器，不是相机；网关探测只能确认「在 LAN 上」，不能直接找到相机。应配合 mDNS/SSDP 或子网扫描。
- **手机个人热点**：网关是手机自己；不能把网关当相机。应使用 mDNS/SSDP 或对 AP 子网做有界探测。
- **无 DHCP 的相机 AP**：`RouteInfo.getGateway()` 可能为 null（直连路由）；此时只能靠 mDNS/SSDP、已知厂商默认 IP、或让用户输入相机屏幕上的 IP。

### 4.6 手机个人热点（Tethering AP / LocalOnlyHotspot）

#### 4.6.1 两种「手机开热点」

| 方式 | API | 有无 Internet | 权限 | 备注 |
|---|---|---|---|---|
| 系统设置里开「个人热点」 | 无公开启动 API | 有（上游蜂窝/Wi-Fi） | 用户操作 | App 只能发现，不能枚举客户端 |
| `WifiManager.startLocalOnlyHotspot()` | 26+ | **无 Internet** | 26–32：`CHANGE_WIFI_STATE` + `ACCESS_FINE_LOCATION`；33+：`CHANGE_WIFI_STATE` + `NEARBY_WIFI_DEVICES` | 多 App 可共享；`LocalOnlyHotspotReservation.close()` 释放；用户可能在设置里手动停止 |
| `startLocalOnlyHotspotWithConfiguration()` | 36+ | 无 Internet | `CHANGE_WIFI_STATE` + `NEARBY_WIFI_DEVICES` | 可指定 `SoftApConfiguration`（SSID/密码等） |

`startLocalOnlyHotspot()` 原文：[S58]

> “The network created by this method will not have Internet access. Each application can make a single request for the hotspot, but multiple applications could be requesting the hotspot at the same time. ... `LocalOnlyHotspotReservation` ... contains a `SoftApConfiguration` with the SSID, security type and credentials needed to connect to the hotspot.”

权限原文：[S58]

> “Applications targeting `TIRAMISU` or later need ... `CHANGE_WIFI_STATE` and `NEARBY_WIFI_DEVICES`. Applications targeting `S` or prior ... `CHANGE_WIFI_STATE` and `ACCESS_FINE_LOCATION`.”

`LocalOnlyHotspotReservation.getSoftApConfiguration()` API 30+；`close()` API 26+。[S59]

#### 4.6.2 为什么不能枚举客户端 IP

- `/proc/net/arp` 在 API 29+ 被封。[S17]
- `SoftApCallback#onConnectedClientsChanged` 能拿 MAC 列表、`TetheringEventCallback#onClientsChanged` 能拿 IP，但这些是系统/Settings 权限路径；普通第三方 App 不可用。AOSP SoftAP 文档明确「Some of the APIs are system APIs and are restricted so that only the system's Settings app can access them」。[S50]
- API 36 的公开 `TetheringManager.registerTetheringEventCallback` 只提供 `onTetheredInterfacesChanged`（接口集合），没有客户端列表/ IP。[S51]
- 因此：**没有公开、可靠、跨 OEM 的「手机热点客户端 IP 枚举」API**。

#### 4.6.3 可行发现路径

1. **mDNS**：相机若实现 Bonjour/mDNS，手机 AP 下游的 multicast 会到 AP 接口；`NsdManager` 在 tethering downstream 上 `getNetwork()` 可能为 null，但 `getHostAddresses()` 可用。[S53]
2. **SSDP**：相机若实现 UPnP/SSDP（Sony 明确支持；Canon/Nikon 不保证），用 §4.4 的 MulticastSocket 在 AP 接口上收 M-SEARCH 响应。
3. **AP 子网有界探测**：从 `NetworkInterface` 取 AP 接口地址/掩码（如 `192.168.43.1/24`、`192.168.1.1/24`，因 OEM/版本而异），对 `/24` 做有界并发 TCP connect（PTP/IP 15740、HTTP 80/8080、Sony 64321/8080/10000、Canon CCAPI 8080 等），超时 300–800 ms；不要扫更大的网段。
   - `NetworkInterface.getNetworkInterfaces()` / `getInterfaceAddresses()` API 1/9，普通权限即可。[S25]
   - 如果相机完全静默（不 mDNS、不 SSDP、不应答端口），只能要求用户在相机屏幕上读 IP，或使用相机厂商 App 的配网流程。
4. **不要**用「网关地址」找相机：手机 AP 的网关是手机自己。

### 4.7 权限矩阵（API 24–36）

| 权限 | 保护级别 | API | 用途 | 24–28 | 29–32 | 33–36 |
|---|---|---|---:|---|---|---|
| `INTERNET` | normal | 1 | 所有 Socket、SSDP/mDNS 控制 | 必需 | 必需 | 必需 |
| `ACCESS_NETWORK_STATE` | normal | 1 | `getActiveNetwork`、`getLinkProperties`、`getNetworkCapabilities`、回调 | 必需 | 必需 | 必需 |
| `ACCESS_WIFI_STATE` | normal | 1 | `WifiManager`/`WifiInfo`、multicast lock | 需要 | 需要 | 需要 |
| `CHANGE_WIFI_STATE` | normal | 1 | 旧版 `addNetwork`/`enableNetwork`；`startLocalOnlyHotspot`；Wi-Fi 开关（29+ 受限） | 连接需要 | local-only hotspot 需要 | local-only hotspot 需要 |
| `CHANGE_NETWORK_STATE` | normal | 1 | `requestNetwork()` | 不需要 | **需要** | **需要** |
| `CHANGE_WIFI_MULTICAST_STATE` | normal | 4 | `WifiManager.MulticastLock` | 需要 | 需要 | 需要（SSDP；mDNS 见 T ext） |
| `ACCESS_COARSE_LOCATION` | dangerous | 1 | 8.0/8.1 扫描结果；9 扫描；10 target<29 | 可用（26–27 任一） | 仅 target<29 | 不再足够 |
| `ACCESS_FINE_LOCATION` | dangerous | 1 | 扫描结果、SSID/BSSID、`startLocalOnlyHotspot` 26–32 | 可用 | **target 29+ 必需** | 读 SSID/扫描仍需；local-only 用 NEARBY 替代 |
| `NEARBY_WIFI_DEVICES` | dangerous（附近设备组） | 33 | `startLocalOnlyHotspot`、WifiAware、WifiP2p、WifiRtt；可配 `neverForLocation` | — | — | **需要**（上述 API） |
| `CAMERA` | dangerous | 1 | 实时 QR 扫描 | 需要 | 需要 | 需要 |
| `ACCESS_LOCAL_NETWORK` | 运行时（API 37） | 37 | Android 17 本地网络访问 | — | — | —（未来） |

补充说明：

- Android 8.0/8.1：`getScanResults()` 需要 `ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION`、`CHANGE_WIFI_STATE` 三者之一；Android 9：fine/coarse + `CHANGE_WIFI_STATE` + 位置服务开启；Android 10+ target 29：fine location + `CHANGE_WIFI_STATE` + `ACCESS_WIFI_STATE` + 位置服务开启。[S60]
- `NEARBY_WIFI_DEVICES` 的 `neverForLocation` 是「强断言不推导位置」，可让不需要位置的 Wi-Fi API 不再要求 fine location；但它**不会**让 `getScanResults()`/`getSSID()` 绕过 fine location。[S48]
- 如果 App 只在 33+ 用 local-only hotspot，且不需要读 SSID，可声明：
  ```xml
  <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
                   android:usesPermissionFlags="neverForLocation" />
  <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"
                   android:maxSdkVersion="32" />
  ```
  但一旦需要在 33+ 读当前 SSID/扫描，就必须重新申请 fine location，不能保留 `maxSdkVersion=32`。[S48]
- `WifiNetworkSpecifier` 的公开文档只要求 `CHANGE_NETWORK_STATE`，未要求 fine location；AOSP 额外要求请求来自前台应用/服务。部分 OEM 的系统选择器/扫描可能要求位置开关开启，现场需验证。[S5][S7][S49]
- `ACCESS_LOCAL_NETWORK` 是 API 37 的新权限；target 36 暂不受影响，但升级 target 前要复查 NSD/本地网络访问。[S18][S40]

### 4.8 Q2 推荐发现顺序

```
1. 先确认「当前用于相机的 Network」并绑定（§3）
2. mDNS:
   - API 33+: discoverServices(type, proto, cameraNetwork, executor, listener)
   - API 24–32: legacy discover + MulticastLock；拿不到再走 3/4
3. SSDP:
   - MulticastLock + MulticastSocket + network.bindSocket + setNetworkInterface/joinGroup
   - ST 按厂商（Sony 用官方 ScalarWebAPI ST）
4. 网关:
   - 相机 AP: LinkProperties 默认网关 -> 试厂商端口
   - 路由器 LAN: 网关不是相机，跳过
   - 手机 AP: 网关是手机，跳过
5. 兜底:
   - 相机 AP / 路由器 LAN: 有界子网扫描（PTP/IP 15740、HTTP 8080 等）
   - 手机 AP: 从 NetworkInterface 取 AP 子网，有界扫描
6. 仍失败: 要求用户在相机屏幕读取 IP，或使用厂商 App 配网
```

---

## 5. Q3：相机 Wi-Fi 二维码格式与离线扫码库选型

### 5.1 先纠正一个前提：Canon / Nikon 没有 Wi-Fi 凭据 QR

#### Canon

Canon 官方手册/支持文档中出现的 QR，用途是**跳转 Google Play / App Store 安装 Camera Connect**，不是 Wi-Fi 配网载荷：

- “Camera Connect can be installed from Google Play or the App Store. You can also access Google Play or the App Store from a QR code that you can display on the camera when registering the smartphone on the camera.” [S26]
- “An application is required to read the QR codes.” [S27]
- 相机实际显示的是 SSID + 密码文本：“Check the SSID and password. The SSID ends with `_Canon0A`.” [S26][S28]

因此：**不要把 Canon 机身 QR 当成 `WIFI:S:...` 解析**；它大概率是 `https://play.google.com/...` 或 App Store URL。Canon 的配网应走「读取屏幕 SSID/密码 + 手动输入 / 系统 Wi-Fi 设置」。[S26][S27][S28]

#### Nikon

Nikon 官方手册同样没有「Wi-Fi 凭据 QR」：

- Wi-Fi AP 模式：相机菜单 `Establish Wi-Fi connection` 显示 **SSID 和 password 文本**；手机在系统设置里选择 SSID 并输入密码。[S29]
- SnapBridge 首次配对：蓝牙配对 + 相机/手机显示相同 **6 位认证码**；不是 QR。[S30]
- Nikon Imaging Cloud 的 QR：是 **URL/访问码**，用于连接云服务，不是 Wi-Fi SSID/密码。[S31]

因此：**Nikon 机身 QR 也不能作为 Wi-Fi 配网载荷**；应支持手动输入 SSID/密码，或引导用户走 SnapBridge/系统设置。

#### Sony

Sony 是唯一明确在机身上提供「Wi-Fi 凭据 QR」的厂商：

- 官方帮助：“Once the QR Code has been read, this camera's SSID (`DIRECT-xxxx`) and password are registered to the smartphone.” [S32]
- 官方帮助：相机屏幕同时显示 QR 和 SSID；扫描后手机提示「Connect with the camera?」，确认即连接。[S33]
- Sony Camera Remote API 指南：相机作为 AP；手机连相机 SSID；SSDP 发现；示例地址 `192.168.122.1`。[S35]

### 5.2 标准 `WIFI:` 格式（ZXing 事实规范）

ZXing 的 Barcode Contents wiki 是 `WIFI:` 的事实规范（不是 IETF/ISO 标准）：[S61]

```
WIFI:T:WPA;S:mynetwork;P:mypass;;
```

| 字段 | 含义 | 说明 |
|---|---|---|
| `T` | 认证类型 | `WEP` / `WPA` / `WPA2-EAP` / `nopass`；省略按 `nopass` |
| `S` | SSID | 必填；纯十六进制 ASCII 名称用双引号 |
| `P` | 密码 | `T:nopass` 时忽略/可省略 |
| `H` | 隐藏网络 | `true`/`false`；早期也被误用于 phase2 |
| `E`/`A`/`I`/`PH2` | WPA2-EAP | EAP 方法/匿名身份/身份/phase2 |

规则：

- 字段顺序任意；结尾双分号 `;;`。
- 特殊字符 `\`、`;`、`,`、`"`、`:` 用反斜杠转义（MECARD 风格）。[S61]
- 末尾换行会导致部分 Android/iOS 读码失败（二手经验，但 ZXing 解析器对空白敏感）。[S62]

ZXing 解析器源码也确认：`WifiResultParser` 只接受 `WIFI:` 前缀，`S:` 必填，`T` 缺省为 `nopass`，支持 `H`/`E`/`A`/`I`/`PH2`。[S63]

Android 10+ 的系统 Wi-Fi 扫码（Settings）也用 ZXing：AOSP `QrCamera` 直接 import `com.google.zxing.MultiFormatReader` / `HybridBinarizer`，只启用 `QR_CODE`；`WifiDppQrCodeScannerFragment` 有 `MESSAGE_SCAN_ZXING_WIFI_FORMAT_SUCCESS` 分支。[S64][S65]

> 这说明：对标准 `WIFI:` 载荷，ZXing `core` 是 Android 系统自己都在用的路径，兼容性/维护风险低。

### 5.3 Sony `W01:` 私有格式

#### 5.3.1 官方承诺 vs 非官方字段

Sony 官方只承诺「QR 注册 SSID/password」，没有公开 `W01` 的字段定义；Sony Camera Remote SDK / Camera Remote API 文档也没有 QR payload 规范。[S32][S35]

多个独立解码样本给出如下格式（二手，逆向）：

```
W01:S:kxE0;P:nEfVEq6X;C:ILCE-5000;M:B272BF3F42B1;
W01:S:mRE1;P:ft67rvUx;C:ILCE-6400;M:707414B1EFA7
```

推断字段：

| 字段 | 含义 | 证据 |
|---|---|---|
| `W01` | 固定前缀/版本 | 所有样本一致 |
| `S` | SSID 后缀 | 样本对应 `DIRECT-kxE0:ILCE-5000` / `DIRECT-mRE1:ILCE-6400` |
| `P` | Wi-Fi 密码 | 样本与相机屏幕密码一致 |
| `C` | 机型（如 `ILCE-5000`） | 样本对应相机型号 |
| `M` | 硬件 ID / MAC 风格 12 hex | 与相机 UPnP UDN 后 12 hex 对应 |

来源：[S34]（Gitea 文档的解码输出）、[S66]（另一个独立设备的解码记录）、[S67]（第三方 patch README 明确 `W01:S:…;P:…;C:…;M:…;`）。

#### 5.3.2 解析规则建议

```kotlin
// 伪代码：先标准 WIFI:，再 Sony W01:
fun parse(raw: String): WifiQrPayload? {
    val text = raw.trim()
    return when {
        text.startsWith("WIFI:") -> parseStandardWifi(text)
        text.startsWith("W01:") -> parseSonyW01(text)
        else -> null
    }
}

fun parseSonyW01(text: String): WifiQrPayload? {
    val body = text.removePrefix("W01:").removeSuffix(";")
    val fields = body.split(";").associate { part ->
        val i = part.indexOf(':')
        if (i <= 0) return null
        part.substring(0, i) to part.substring(i + 1)
    }
    val s = fields["S"] ?: return null
    val p = fields["P"] ?: return null
    val c = fields["C"]
    val ssid = when {
        s.startsWith("DIRECT-") && s.contains(':') -> s
        s.startsWith("DIRECT-") && c != null -> "$s:$c"
        c != null -> "DIRECT-$s:$c"
        else -> s
    }
    return WifiQrPayload.SonyW01(ssid, p, c, fields["M"])
}
```

注意：

- 样本有带尾分号和不带尾分号两种；解析时去掉尾部 `;` 再 split。
- `S` 可能是完整 SSID（含 `DIRECT-` 和 `:`），也可能只是后缀；上面的分支覆盖两种。
- `P` 中若出现 `;`/`=` 等，Sony 未公开转义规则；实际相机密码通常是字母数字，风险低。
- `W01` 的 Wi-Fi 安全类型未在 payload 中；Sony 相机通常 WPA2-PSK，建议先 `setWpa2Passphrase`；连接失败再提示手动。
- **不要把 `M` 当 MAC 用来做安全校验**；它只是硬件 ID，可能因机型/固件变化。

#### 5.3.3 置信度

- Sony 官方 QR 存在、扫描后注册 SSID/password：**高**。[S32][S33]
- `W01` 字段布局：**中**。多个独立设备一致，但没有 Sony 官方规范；不同机型/固件可能变化。
- 解析器应把 `W01` 当作「尽力而为」，失败时回退到手动 SSID/密码输入。

### 5.4 扫码库对比（minSdk 24 / 无 GMS / 离线 / APK 体积）

#### 5.4.1 体积实测（Maven/AAR 字节）

| 方案 | 组件 | 实测大小 | 说明 |
|---|---|---:|---|
| ZXing core | `com.google.zxing:core:3.5.4` jar | **610,364 B**（未压缩 classes 1,105,750 B） | 纯 Java；R8 会裁掉 encoder/writer 等未用类 |
| CameraX | `camera-core` 1.6.1 | 1,213,213 B（classes 1,221,126 B） | Apache-2.0；含少量 JNI |
| CameraX | `camera-camera2` 1.6.1 | 1,184,080 B（classes 1,276,276 B） | Camera2 后端 |
| CameraX | `camera-lifecycle` 1.6.1 | 54,987 B（classes 52,162 B） | 生命周期 |
| CameraX | `camera-view` 1.6.1 | 115,159 B（classes 116,459 B） | `PreviewView` 可选 |
| CameraX 合计 | 四个 AAR | **2,567,439 B**（classes 合计 2,666,023 B） | 实际 APK 增量需 R8 后测 |
| ML Kit bundled | `com.google.mlkit:barcode-scanning:17.3.0` AAR | **9,898,786 B** | 4 个 ABI 的 `libbarhopper_v3.so` |
| ML Kit 传递依赖 | `play-services-mlkit-barcode-scanning` 18.3.1 | 519,271 B（classes 610,500 B） | 实际扫描实现 |
| ML Kit 传递依赖 | `barcode-scanning-common` 17.0.0 | 63,153 B（classes 17,815 B） | |
| ML Kit 传递依赖 | `common` 18.11.0 | 434,066 B（classes 501,342 B） | |
| ML Kit 传递依赖 | `vision-common` 17.3.0 | 269,178 B（classes 315,914 B） | |
| ML Kit 传递依赖 | `play-services-basement` 18.4.0 | 286,283 B（classes 704,851 B） | |
| ML Kit 合计 | 主 AAR + 5 个传递 AAR | **11,470,737 B** | 未含 R8 后的 dex 变化 |
| ML Kit native（arm64） | `libbarhopper_v3.so` | 4,946,720 B（AAR 内 deflate 2,105,673 B） | 未压缩/压缩两口径 |
| ML Kit native（armeabi-v7a） | `libbarhopper_v3.so` | 3,244,440 B（AAR 内 deflate 1,787,700 B） | 未压缩/压缩两口径 |
| ML Kit native（两 ABI） | arm64 + armv7 | **8,191,160 B** | 本项目 AAB 至少带这两个 ABI |
| ML Kit 模型 assets | 3 个 `.tflite` | 880,888 B | barcode_ssd/oned_feature/oned_auto_regressor |
| ML Kit classes | 6 个 classes.jar | 2,546,054 B | R8 前 |
| BoofCV QR 路径 | `boofcv-recognition` 1.6.0 | 779,292 B | QR detector/decoder |
| BoofCV | `boofcv-ip` 1.6.0 | 1,247,398 B | |
| BoofCV | `boofcv-feature` 1.6.0 | 863,564 B | |
| BoofCV | `boofcv-geo` 1.6.0 | 2,108,474 B | |
| BoofCV | `georegression` 0.30.2 | 614,969 B | |
| BoofCV | `ddogleg` 1.0.0 | 753,149 B | |
| BoofCV | `trove4j` 3.0.3 | 2,523,218 B | |
| BoofCV 合计 | 7 个 jar | **8,890,064 B** | 未含可选 `boofcv-android` 107,305 B |
| zxing-android-embedded | 4.3.0 AAR | 151,839 B | 依赖 core 3.4.1；2021 年后无新版本 |

> 测量方法：直接 HEAD/下载 Maven Central / Google Maven 的 AAR/jar，`unzip -l`/`stat` 取字节数。
> ML Kit 官方 barcode 文档写「bundled 约 2.4 MB」，但实测主 AAR 为 9.9 MB（4 ABI）、两 ABI native 8.19 MB；官方数字应是「单 ABI、压缩后、不含全部传递 classes」的理想口径，**不能直接当作本项目的 APK 增量**。[S37]

#### 5.4.2 体积结论（按本项目构建方式）

项目现状（只读上下文）：`minSdk 24`、`targetSdk 36`、`splits.abi` 含 `arm64-v8a`/`armeabi-v7a`、`packaging.jniLibs.excludes` 排除 x86/x86_64、GitHub Release 同时发 AAB + 每 ABI APK。[S68]

| 方案 | AAB/APK 体积影响（相对现状） | 备注 |
|---|---|---|
| ZXing core only | **≤ 610 KB**（R8 后通常 200–400 KB） | 纯 Java，无 ABI |
| ZXing + CameraX | **约 2.5–3.2 MB**（AAR 合计 3.18 MB，R8 后更低） | CameraX 的 JNI 只有几十 KB |
| ZXing + Camera2（自己写预览） | **≤ 610 KB + 少量代码** | 无 CameraX 依赖；代码量更大 |
| ML Kit bundled + CameraX | **约 5–8 MB/单 ABI**；AAB 两 ABI native 8.19 MB + dex/model | 官方 2.4 MB 口径不适用；必须实测 |
| BoofCV + CameraX | **约 9–12 MB**（jar 8.89 MB 未 R8） | 只为 QR 不划算 |
| zxing-android-embedded | 约 0.15 MB AAR + core 3.4.1 | 旧 Activity 封装，维护停滞 |

> 更精确的 APK 增量应在引入依赖后跑 `./gradlew :app:assembleRelease -PenableAbiSplits`，用 `apkanalyzer apk file-size`/`unzip -l` 对比 `app-arm64-v8a-release.apk`。上述 AAR/jar 字节是「R8 前上限」，不是最终安装包大小。

#### 5.4.3 许可证与维护

| 方案 | 许可证 | 维护/版本 | 无 GMS | 离线 | 备注 |
|---|---|---|---|---|---|
| ZXing core | Apache-2.0 [S69] | 3.5.4，2025-11-11 [S70] | 是 | 是 | Android Settings 自身在用 [S64] |
| CameraX | Apache-2.0 [S71] | 1.6.1/1.7.0，活跃 | 是 | 是 | 仅相机预览/分析，不含解码 |
| ML Kit bundled | **ML Kit Terms of Service**（非 OSS）[S72] | 17.3.0，2024-08 后无新版本 [S37] | 是（bundled 无需 GMS App） | 是 | Terms 允许 Google 收集性能/使用指标；不可逆向 |
| BoofCV | Apache-2.0 [S73] | 1.6.0，2026-10-23 [S74] | 是 | 是 | QR 路径 API 较低层，体积大 |
| zxing-android-embedded | Apache-2.0 [S75] | 4.3.0，2021-10-25 | 是 | 是 | 旧 Activity 封装；依赖 core 3.4.1 |

ML Kit 的许可证/隐私要点：

- POM 的 `<licenses>` 明确是 “ML Kit Terms of Service”。[S72]
- Terms 原文：ML Kit APIs 在设备端处理，但 “may contact Google servers from time to time ... bug fixes, updated models ... compatibility information” 且会发送性能/使用指标；App 有义务向用户披露。[S76]
- Bundled 模型静态链接，不依赖 Play Services 下载；官方 installation paths 把「无网络安装后可用」列为 bundled 的优点。[S37]
- 但 `play-services-basement` 仍是 GMS 客户端库；在无 GMS 设备上通常可用（bundled 不查 GMS App），但会引入 GMS 初始化/日志。若项目强调「无 GMS、可审计、F-Droid 友好」，ML Kit 不是好选择。[S37][S76]

#### 5.4.4 选型建议

1. **默认方案：CameraX 1.6.x + ZXing core 3.5.4**
   - 体积可控（AAR 合计约 2.5 MB + 0.6 MB，R8 后更低）。
   - 纯 Java 解码，无 GMS、无网络、无遥测。
   - Apache-2.0，Android 系统 Settings 也用 ZXing core，长期维护风险低。
   - CameraX 负责生命周期/预览/对焦/旋转，ZXing 负责 QR 解码。
2. **体积优先：Camera2 + ZXing core**
   - 不引入 CameraX；用 `ImageReader` YUV_420_888 + `PlanarYUVLuminanceSource` + `HybridBinarizer`。
   - 代码量更大（预览、对焦、旋转、生命周期），但 APK 增量可压到 ~0.6 MB。
3. **不推荐：ML Kit bundled**
   - 体积大（两 ABI native 8.19 MB；单 ABI arm64 4.95 MB raw / 2.11 MB deflate）。
   - 许可证非 OSS、有遥测条款；对「GitHub 直发、无 GMS、隐私优先」不匹配。
   - 若目标只是扫 Sony `W01` 这种清晰屏幕 QR，ZXing 足够；ML Kit 的优势是低质量/远距离/多格式，不是本场景刚需。
4. **不推荐：BoofCV**
   - 8.89 MB jar、API 面向 CV 而非「扫一个 QR」；除非项目已经用 BoofCV 做其他视觉任务，否则不划算。
5. **不推荐：zxing-android-embedded**
   - 2021 年后无新版本；Activity 封装不易嵌入现有 ViewBinding UI；核心仍是 ZXing core。

### 5.5 QR 解码实现要点（ZXing + CameraX）

```kotlin
val reader = MultiFormatReader().apply {
    setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
}

// CameraX ImageAnalysis.Analyzer
override fun analyze(image: ImageProxy) {
    try {
        val yPlane = image.planes[0]
        val yBuffer = yPlane.buffer
        val data = ByteArray(yBuffer.remaining()).also { yBuffer.get(it) }
        // Y 平面通常 pixelStride=1，但 rowStride 可能大于 width；dataWidth 必须传 rowStride。
        val rowStride = yPlane.rowStride
        val source = PlanarYUVLuminanceSource(
            data, rowStride, image.height,
            0, 0, image.width, image.height, false
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val result = reader.decodeWithState(bitmap)
        // result.text -> parseStandardWifi / parseSonyW01
    } catch (_: NotFoundException) {
        // 正常：本帧没有 QR
    } finally {
        image.close()
    }
}
```

要点：

- `ImageAnalysis` 用 `STRATEGY_KEEP_ONLY_LATEST`，避免积压帧。
- 只在主线程更新 UI；解码放 `Dispatchers.Default`。
- 处理 `image.imageInfo.rotationDegrees`（或让 `PlanarYUVLuminanceSource` 的宽高按旋转后的坐标）。
- 扫到后立即停止分析/释放相机，避免重复回调。
- 支持「从相册导入截图」作为无相机权限/相机屏幕反光时的兜底；`Bitmap` -> `RGBLuminanceSource` -> `BinaryBitmap`。

### 5.6 二维码字段到连接参数的映射

| 来源 | SSID | 密码 | 安全类型 | 备注 |
|---|---|---|---|---|
| 标准 `WIFI:` | `S` | `P` | `T`：`WPA`/`WEP`/`nopass`/`WPA2-EAP` | `WPA` 按 WPA2-PSK；`SAE` 可映射 WPA3 |
| Sony `W01:` | `DIRECT-<S>:<C>` | `P` | 未声明；按 WPA2-PSK 尝试 | 失败回退手动 |
| Canon | 屏幕文本（常 `_Canon0A`） | 屏幕文本 | 通常 WPA2-PSK；可 None | QR 是商店 URL，不解析 |
| Nikon | 屏幕文本（默认相机名） | 屏幕文本 | 通常 WPA2-PSK | QR 是云 URL/访问码，不解析 |

连接参数构造：

- `WifiNetworkSpecifier.Builder.setSsid(ssid)`；`setWpa2Passphrase(password)`；`setIsHiddenSsid(hidden)`。
- 开放网络：不设置 passphrase；必要时 `setIsEnhancedOpen(true)`（OWE）。
- WPA3-SAE：`setWpa3Passphrase(password)`。
- WEP：`WifiNetworkSpecifier.Builder` 没有 WEP setter；直接走手动/系统设置。
- SSID 带引号：`WifiInfo.getSSID()` 返回带引号，比较时去掉首尾引号；QR 里的 `S` 是原始 SSID，不要加引号。

---

## 6. 对 PhotoSync 的落地建议（不含代码）

1. **连接层抽象**
   - `CameraWifiConnector` 按 API 分支：`>=29` 用 `WifiNetworkSpecifier`；`<29` 用系统设置引导或 `WifiManager.addNetwork`。
   - 统一输出 `CameraNetworkLease(network, release)`；`release` 里 `unregisterNetworkCallback`/解绑。
   - 不要把 `Network` 存成全局单例；`onLost` 后置空并通知上层重连。
2. **绑定策略**
   - 默认 per-socket；只有底层库无法注入 `SocketFactory` 时才临时 `bindProcessToNetwork`，并在 `finally` 解绑。
   - 所有相机 Socket 用 `network.getSocketFactory()`/`network.bindSocket()`；HTTP 控制用 `network.openConnection()`。
3. **发现层**
   - 先 mDNS（API 33+ 指定 Network；旧版加 MulticastLock），再 SSDP（Sony 官方 ST），再网关探测。
   - 手机热点场景不要找网关；用 mDNS/SSDP + AP 子网有界扫描。
   - 所有扫描要有超时、并发上限、可取消；不要扫 `/16` 或全端口。
4. **权限**
   - 只做 QR + 本地连接：`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_NETWORK_STATE`、`CHANGE_WIFI_MULTICAST_STATE`、`CAMERA`。
   - 不读 SSID/不扫描：33+ 可只用 `NEARBY_WIFI_DEVICES`（`neverForLocation`）+ `ACCESS_FINE_LOCATION` `maxSdkVersion=32`。
   - 要读 SSID/做手动网络匹配：必须准备 fine location 的运行时申请与解释文案；否则只能让用户通过系统选择器确认。
5. **QR**
   - 支持标准 `WIFI:` + Sony `W01:`；Canon/Nikon QR 识别为 URL 后提示「请手动输入相机屏幕上的 SSID/密码」。
   - 提供手动 SSID/密码输入与相册图片导入兜底；不要依赖相机 QR。
6. **体积**
   - 先接 ZXing core；CameraX 仅在需要 PreviewView/自动对焦/生命周期时接；如果 APK 预算是硬约束，用 Camera2 + ZXing。
   - 不接 ML Kit bundled，除非产品明确接受 +8 MB native 与 ML Kit Terms/遥测。

---

## 7. 未验证 / 待实测

1. **Sony `W01` 的官方字段规范**：未找到 Sony 公开文档；字段语义来自多个独立解码样本。需要在目标机型（ZV-E10、α7 系列、ILCE-6400 等）上抽样验证 `S` 是后缀还是完整 SSID、`P` 的字符集、尾分号是否可选。
2. **Android 7–9 的 OEM 默认路由**：AOSP 评分模型可核对，但 `avoidBadWifi` 的默认值、运营商配置、OEM 修改因机而异；需要在 Android 7/8/9 真机上验证「连上无 Internet 相机 AP 后，默认网是 Wi-Fi 还是蜂窝」。
3. **Android 10+ `WifiNetworkSpecifier` 的后台持久性**：AOSP 只在请求时检查前台；已连接后进程存活/后台切换/OEM 省电策略的行为需在 Pixel + 国产 ROM 上实测。
4. **单 STA 设备释放 specifier 后是否自动回到原 Wi-Fi**：官方没有强承诺；需实测。
5. **手机热点客户端发现**：`SoftApCallback`/`TetheringEventCallback` 的公开可用性在不同 OEM 上可能不同；API 36 `TetheringManager` 只给接口，不给 IP；需在目标机型上验证 `NetworkInterface` 能否稳定拿到 AP 接口地址。
6. **ML Kit 实际 APK 增量**：官方 2.4 MB 与实测 AAR 不一致；需在 PhotoSync 引入后跑 R8/APK 对比。
7. **Android 17 `ACCESS_LOCAL_NETWORK`**：API 37 的本地网络权限/NSD 服务授权模型还未纳入本工单；targetSdk 37 前需复查。
8. **Canon/Nikon 是否在某些新机型上新增 Wi-Fi 凭据 QR**：本文依据官方手册覆盖的机型；不排除未来固件变化。

---

## 8. 来源

[S1] Android Developers, `WifiNetworkSpecifier`（API 29+，local-only/并发 STA 说明）. https://developer.android.com/reference/android/net/wifi/WifiNetworkSpecifier
[S2] Android Developers, `WifiNetworkSpecifier.Builder`（系统对话框、SSID/BSSID 匹配、WPA2/WPA3/OWE、`build()` 示例）. https://developer.android.com/reference/android/net/wifi/WifiNetworkSpecifier.Builder
[S3] Android Developers, “Wi-Fi infrastructure overview”（三类 Wi-Fi API 的定位；Network Request API 明确提到相机文件传输）. https://developer.android.com/develop/connectivity/wifi/wifi-infrastructure
[S4] Android Developers, `WifiManager#addNetwork` / `enableNetwork`（API 29 弃用，target 29+ 返回 -1/false）. https://developer.android.com/reference/android/net/wifi/WifiManager#addNetwork(android.net.wifi.WifiConfiguration)
[S5] Android Developers, `ConnectivityManager#requestNetwork`（`CHANGE_NETWORK_STATE`、请求生命周期、应用退出释放）. https://developer.android.com/reference/android/net/ConnectivityManager#requestNetwork(android.net.NetworkRequest,%20android.net.ConnectivityManager.NetworkCallback)
[S6] Android Developers, “Wi-Fi Network Request API for peer-to-peer connectivity”（用户批准、`onAvailable`/`onUnavailable`、释放请求）. https://developer.android.com/develop/connectivity/wifi/wifi-bootstrap
[S7] AOSP, `WifiNetworkFactory.java`（前台检查、`releaseNetworkFor` -> teardown）. https://android.googlesource.com/platform/packages/modules/Wifi/+/refs/heads/main/service/java/com/android/server/wifi/WifiNetworkFactory.java
[S8] Android Developers, `ConnectivityManager#bindProcessToNetwork`（进程级绑定、DNS、优先 per-socket）. https://developer.android.com/reference/android/net/ConnectivityManager#bindProcessToNetwork(android.net.Network)
[S9] Android Developers, `Network#bindSocket`（Socket/DatagramSocket/FileDescriptor 的 API 级别与语义）. https://developer.android.com/reference/android/net/Network
[S10] Android Developers, `Network#getSocketFactory` / `getAllByName` / `openConnection`. https://developer.android.com/reference/android/net/Network
[S11] AOSP Android 9, `NetworkAgentInfo.java`（未验证 Wi-Fi 评分、`explicitlySelected && acceptUnvalidated`、`avoidBadWifi`）. https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-9.0.0_r47/services/core/java/com/android/server/connectivity/NetworkAgentInfo.java
[S12] AOSP, “Wi-Fi network selection”（无 Internet 网络 score 0、Network Request API 关闭自动选网、user-approved）. https://source.android.com/docs/core/connect/wifi-network-selection
[S13] Android Developers, `ConnectivityManager#getLinkProperties`（`ACCESS_NETWORK_STATE`）. https://developer.android.com/reference/android/net/ConnectivityManager#getLinkProperties(android.net.Network)
[S14] Android Developers, `NetworkCallback#FLAG_INCLUDE_LOCATION_INFO`（Android 12+ 默认脱敏，需显式包含位置信息）. https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback#FLAG_INCLUDE_LOCATION_INFO
[S15] Android Developers, “Read network state”（默认网、additional networks、`registerNetworkCallback`）. https://developer.android.com/develop/connectivity/network-ops/reading-network-state
[S16] Android Developers, `WifiInfo`（SSID/BSSID/networkId 位置敏感字段与脱敏行为）. https://developer.android.com/reference/android/net/wifi/WifiInfo
[S17] Android Developers, Android 10 privacy changes, “Restriction on access to /proc/net filesystem”. https://developer.android.com/about/versions/10/privacy/changes#proc-net-filesystem
[S18] Android Developers, `NsdManager`（DNS-SD/mDNS、T Extensions 7 multicast lock、API 33 Network 重载、API 34 ServiceInfoCallback）. https://developer.android.com/reference/android/net/nsd/NsdManager
[S19] Android Developers, `WifiManager.MulticastLock`（多播过滤、acquire/release、耗电）. https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock
[S20] Android Developers, `LinkProperties` / `RouteInfo`（路由、默认路由、网关、接口名）. https://developer.android.com/reference/android/net/LinkProperties ; https://developer.android.com/reference/android/net/RouteInfo
[S21] Android Developers, `NsdManager#discoverServices` 的 API 33 重载（`Network`/`NetworkRequest` 参数）. https://developer.android.com/reference/android/net/nsd/NsdManager#discoverServices(java.lang.String,%20int,%20android.net.Network,%20java.util.concurrent.Executor,%20android.net.nsd.NsdManager.DiscoveryListener)
[S22] Android Developers, `NsdManager#registerServiceInfoCallback`（API 34 / T Extensions 7）. https://developer.android.com/reference/android/net/nsd/NsdManager#registerServiceInfoCallback(android.net.nsd.NsdServiceInfo,%20java.util.concurrent.Executor,%20android.net.nsd.NsdManager.ServiceInfoCallback)
[S23] Android Developers, `WifiManager.MulticastLock`（同 S19）. https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock
[S24] Android Developers, `MulticastSocket#setNetworkInterface` / `joinGroup` / `setTimeToLive`. https://developer.android.com/reference/java/net/MulticastSocket
[S25] Android Developers, `NetworkInterface#getNetworkInterfaces` / `getInterfaceAddresses` / `getByName`. https://developer.android.com/reference/java/net/NetworkInterface
[S26] Canon USA Support, “Performing Remote Shooting with a Smartphone (Wi-Fi Function) (EOS M50)”（QR 用于安装 Camera Connect；SSID `_Canon0A`；密码文本）. https://support.usa.canon.com/kb/s/article/ART177808
[S27] Canon, “Wi-Fi (Wireless Communication) Function Instruction Manual”（QR 需要 App 读取；QR 用于 App Store/Google Play）. https://gdlp01.c-wss.com/gds/7/0300027477/01/eos6d-mk2-wffim-en.pdf
[S28] Canon, EOS R6 Mark II / R50 / R8 等手册“Connecting to a Smartphone or Tablet”（QR 仅用于安装 Camera Connect；SSID/密码以文本显示）. https://cam.start.canon/en/C012/manual/html/UG-07_Network_0030.html ; https://cam.start.canon/en/C011/manual/html/UG-08_Network_0080.html
[S29] Nikon, “Direct Wi-Fi Connection (Wi-Fi AP Mode)”（相机显示 SSID/password；手机在系统设置输入）. https://www.nikonimglib.com/snbr/onlinehelp/en/direct_wifi_connection_5.html
[S30] Nikon, “Wireless Connections”（SnapBridge 蓝牙配对 + 认证码）. https://onlinemanual.nikonimglib.com/z8/en/wireless_connections_86.html
[S31] Nikon Imaging Cloud FAQ, “Connecting a New Camera”（QR 是 URL/访问码，不是 Wi-Fi payload）. https://imagingcloud.nikon.com/faq?id=camera_registration
[S32] Sony, ILCE-1 Help Guide, “Connecting the camera and a smartphone using the QR Code”（QR 注册 SSID `DIRECT-xxxx` 与密码）. https://helpguide.sony.net/ilc/2040/v1/en/contents/TP1000416941.html
[S33] Sony, ZV-E10 Help Guide, “Connecting the camera and a smartphone using the QR Code”. https://helpguide.sony.net/ilc/2070/v1/en/contents/TP1000201573.html
[S34] 二手：独立解码样本 `W01:S:kxE0;P:nEfVEq6X;C:ILCE-5000;M:B272BF3F42B1;`（Gitea 文档）. https://git.jgz-energie.net/ENERGIE/streaming-kamera/raw/branch/master/kamera.md
[S35] Sony, “Camera Remote API beta Development Guide v1.20”（SSDP ST、239.255.255.250:1900、示例 `192.168.122.1`、相机 AP）. https://be-bright.github.io/assets/documents/Sony_CameraRemoteAPIbeta_DevelopmentGuide_v1.20.pdf
[S36] Maven Central / Google Maven 实测：`zxing core 3.5.4`、`camera-* 1.6.1`、`barcode-scanning 17.3.0` 及其传递 AAR. https://repo1.maven.org/maven2/com/google/zxing/core/3.5.4/ ; https://dl.google.com/dl/android/maven2/androidx/camera/camera-core/1.6.1/ ; https://dl.google.com/dl/android/maven2/com/google/mlkit/barcode-scanning/17.3.0/
[S37] Google ML Kit, “Scan barcodes with ML Kit on Android”（bundled/unbundled、约 2.4 MB 说法、API 23+）. https://developers.google.com/ml-kit/vision/barcode-scanning/android
[S38] Google ML Kit, “ML Kit model installation paths”（bundled 静态链接、离线可用、模型更新）. https://developers.google.com/ml-kit/tips/installation-paths
[S39] BoofCV Maven 1.6.0 POM/依赖与 jar 实测：`boofcv-recognition` + `boofcv-ip` + `boofcv-feature` + `boofcv-geo` + georegression + ddogleg + trove4j. https://repo1.maven.org/maven2/org/boofcv/boofcv-android/1.6.0/boofcv-android-1.6.0.pom
[S40] Android Developers, `Manifest.permission#ACCESS_LOCAL_NETWORK`（API 37）. https://developer.android.com/reference/android/Manifest.permission#ACCESS_LOCAL_NETWORK
[S41] Android Developers, “Wi-Fi suggestion API for internet connectivity”. https://developer.android.com/develop/connectivity/wifi/wifi-suggest
[S42] Android Developers, `WifiManager#isStaConcurrencyForLocalOnlyConnectionsSupported`（API 31+）. https://developer.android.com/reference/android/net/wifi/WifiManager#isStaConcurrencyForLocalOnlyConnectionsSupported()
[S43] Android Developers, `WifiManager#addNetwork`（API 29 弃用/target 29+ 失效）. https://developer.android.com/reference/android/net/wifi/WifiManager#addNetwork(android.net.wifi.WifiConfiguration)
[S44] Android Developers, `WifiManager#enableNetwork`（API 29 弃用/target 29+ 失效）. https://developer.android.com/reference/android/net/wifi/WifiManager#enableNetwork(int,%20boolean)
[S45] Android Developers, `ConnectivityManager#getAllNetworks`（API 31 弃用）. https://developer.android.com/reference/android/net/ConnectivityManager#getAllNetworks()
[S46] Android Developers, `NetworkCapabilities`（`NET_CAPABILITY_INTERNET`、`NET_CAPABILITY_VALIDATED`、`TRANSPORT_WIFI`、`getTransportInfo`）. https://developer.android.com/reference/android/net/NetworkCapabilities
[S47] Android Developers, `ConnectivityManager#getNetworkCapabilities`（默认移除位置敏感信息）. https://developer.android.com/reference/android/net/ConnectivityManager#getNetworkCapabilities(android.net.Network)
[S48] Android Developers, “Request permission to access nearby Wi-Fi devices”（`NEARBY_WIFI_DEVICES`、`neverForLocation`、仍需要 fine location 的 API）. https://developer.android.com/develop/connectivity/wifi/wifi-permissions
[S49] 二手：Android 10+ `WifiNetworkSpecifier` 在部分 OEM 上的后台/前台限制、VPN 干扰与连接循环案例（StackOverflow/issue tracker）. https://stackoverflow.com/questions/67227708/android-10-api-29-connect-to-wi-fi-in-background-programmatically ; https://issuetracker.google.com/issues/158344328
[S50] AOSP, “Wi-Fi hotspot (Soft AP)”（`SoftApCallback#onConnectedClientsChanged`；部分 SoftAP API 为 system API）. https://source.android.com/docs/core/connect/wifi-softap
[S51] Android Developers, `TetheringManager` / `TetheringEventCallback`（API 36；仅 `onTetheredInterfacesChanged`，无客户端 IP）. https://developer.android.com/reference/android/net/TetheringManager ; https://developer.android.com/reference/android/net/TetheringManager.TetheringEventCallback
[S52] Android Developers, `NsdManager.ServiceInfoCallback`（API 34）. https://developer.android.com/reference/android/net/nsd/NsdManager.ServiceInfoCallback
[S53] Android Developers, `NsdServiceInfo#getNetwork` / `getHostAddresses`（API 33/34；tethering downstream 可能无 Network）. https://developer.android.com/reference/android/net/nsd/NsdServiceInfo
[S54] Android Developers, `Manifest.permission#CHANGE_WIFI_MULTICAST_STATE`. https://developer.android.com/reference/android/Manifest.permission#CHANGE_WIFI_MULTICAST_STATE
[S55] Android Developers, `LinkProperties#getRoutes` / `getInterfaceName`. https://developer.android.com/reference/android/net/LinkProperties
[S56] Android Developers, `RouteInfo#isDefaultRoute` / `getGateway`. https://developer.android.com/reference/android/net/RouteInfo
[S57] Android Developers, `WifiManager#getDhcpInfo`（API 31 弃用；改用 LinkProperties；并发连接兼容性说明）. https://developer.android.com/reference/android/net/wifi/WifiManager#getDhcpInfo()
[S58] Android Developers, `WifiManager#startLocalOnlyHotspot`（无 Internet、API 26+、权限）. https://developer.android.com/reference/android/net/wifi/WifiManager#startLocalOnlyHotspot(android.net.wifi.WifiManager.LocalOnlyHotspotCallback,%20android.os.Handler)
[S59] Android Developers, `LocalOnlyHotspotReservation#getSoftApConfiguration` / `close`. https://developer.android.com/reference/android/net/wifi/WifiManager.LocalOnlyHotspotReservation
[S60] Android Developers, “Wi-Fi scanning overview”（8.0/8.1/9/10+ 的扫描权限矩阵）. https://developer.android.com/develop/connectivity/wifi/wifi-scan
[S61] ZXing Wiki, “Barcode Contents — Wi-Fi Network config (Android, iOS 11+)”. https://github.com/zxing/zxing/wiki/Barcode-Contents#wi-fi-network-config-android-ios-11
[S62] 二手：Wi-Fi QR 末尾换行/转义失败案例. https://feeding.cloud.geek.nz/posts/encoding-wifi-access-point-passwords-qr-code/
[S63] ZXing, `WifiResultParser.java`（`WIFI:` 前缀、`S:` 必填、`T` 默认 `nopass`）. https://github.com/zxing/zxing/blob/master/core/src/main/java/com/google/zxing/client/result/WifiResultParser.java
[S64] AOSP SettingsLib, `QrCamera.java`（ZXing `MultiFormatReader`、QR only）. https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/packages/SettingsLib/src/com/android/settingslib/qrcode/QrCamera.java
[S65] AOSP Settings, `WifiDppQrCodeScannerFragment.java`（`MESSAGE_SCAN_ZXING_WIFI_FORMAT_SUCCESS`）. https://android.googlesource.com/platform/packages/apps/Settings/+/refs/heads/main/src/com/android/settings/wifi/dpp/WifiDppQrCodeScannerFragment.java
[S66] 二手：独立设备解码记录 `W01:S:mRE1;P:ft67rvUx;C:ILCE-6400;M:707414B1EFA7`. https://cephalochromoscope.net/c37b5365-bfae-4158-b949-2726e04f9ce7
[S67] 二手：第三方 patch README 说明 Sony `W01:S:…;P:…;C:…;M:…;` 格式. https://github.com/franticg33k/morphe-patches
[S68] 本仓库只读上下文：`app/build.gradle`、`gradle/libs.versions.toml`、`app/src/main/AndroidManifest.xml`、`.github/workflows/release.yml`.
[S69] ZXing, Apache-2.0 LICENSE. https://github.com/zxing/zxing/blob/master/LICENSE
[S70] ZXing release 3.5.4（2025-11-11）. https://github.com/zxing/zxing/releases/tag/zxing-3.5.4
[S71] AndroidX CameraX AAR 内 Apache-2.0 LICENSE（`camera-core` 1.6.1）. https://dl.google.com/dl/android/maven2/androidx/camera/camera-core/1.6.1/camera-core-1.6.1.aar
[S72] ML Kit `barcode-scanning` 17.3.0 POM，license = ML Kit Terms of Service. https://dl.google.com/dl/android/maven2/com/google/mlkit/barcode-scanning/17.3.0/barcode-scanning-17.3.0.pom
[S73] BoofCV, Apache-2.0（POM/README）. https://repo1.maven.org/maven2/org/boofcv/boofcv-android/1.6.0/boofcv-android-1.6.0.pom
[S74] BoofCV release 1.6.0（2026-10-23）. https://github.com/lessthanoptimal/BoofCV/releases/tag/v1.6.0
[S75] zxing-android-embedded POM，Apache-2.0. https://repo1.maven.org/maven2/com/journeyapps/zxing-android-embedded/4.3.0/zxing-android-embedded-4.3.0.pom
[S76] Google ML Kit Terms of Service（设备端处理、可能联系 Google 服务器、指标披露）. https://developers.google.com/ml-kit/terms
