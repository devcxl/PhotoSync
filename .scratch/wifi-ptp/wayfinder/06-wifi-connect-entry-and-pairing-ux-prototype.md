# 横屏主界面多传输连接入口、发现/扫码配网与配对等待交互原型

Type: prototype
Status: open
Blocked-by:
  - [Android 7–15 相机热点路由绑定、局域网发现与扫码配网机制调研](03-android-wifi-binding-discovery-and-qr-research.md)
  - [多传输连接生命周期、跨通道设备身份与 BLE/厂商支持范围决策](05-connection-lifecycle-device-identity-and-ble-scope.md)

## Question

`MainActivity` 固定横屏（`landscape`），当前仅靠顶栏单一连接胶囊（`ConnectPillAction`）驱动 USB 联机。多传输生命周期、跨通道身份与厂商范围已在 [多传输连接生命周期、跨通道设备身份与 BLE/厂商支持范围决策](05-connection-lifecycle-device-identity-and-ble-scope.md) 拍板（`IP:Port` 优先、USB / Wi-Fi 单会话互斥、Wi-Fi 前台服务保活、断链显式重连、BLE 移出 v1）。在纯 XML + ViewBinding 约束下，需通过可交互原型明确：

1. **多传输统一连接入口与状态胶囊**：涵盖 USB 未插 / 已插、Wi-Fi 已保存端点快捷态、已连接（清晰区分 USB / Wi-Fi 图标与相机名称）、等待相机屏幕确认配对 / PIN、USB ↔ Wi-Fi 互斥切换确认弹窗、Wi-Fi 前台服务通知条「断开」同步反馈，以及典型错误态（无 Wi-Fi 路由、配对被拒 `Init_Fail`、Sony 检测到 22 开 / 15740 关的 `Access Authen. = Off` 菜单引导、超时 / 断链一键重连）。
2. **Wi-Fi 连接面板信息架构（「IP:Port 优先」原则）**：一级主区域为「已保存 `WifiCameraEndpoint` 一键直连 + 快速输入 `IP:Port`（默认 `15740`）」；次级辅助区为「局域网自动发现列表（mDNS / SSDP，点击自动填充或直连）」与「扫码连热点（Sony `W01:` / 标准 `WIFI:`，扫到非凭据 QR 时给出手输 SSID / 密码或 IP 引导）」。**不包含 BLE 唤醒入口**。
3. **跨系统设置 / 弹窗配网与配对等待动线**：调起 `WifiNetworkSpecifier` 系统弹窗或引导去系统 Wi-Fi 设置后切回 App 的衔接、相机端按 OK / 输 PIN 的等待倒计时与取消反馈。
