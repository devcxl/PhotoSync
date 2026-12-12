# Android 授权连接如何交给 libgphoto2

Type: research
Status: open
Assignee: unassigned
Parent: [用 libgphoto2 全面替代自研 PTP 协议栈](map.md)
Blocked by: none

## Question

在非 root 的 Android（`minSdk 24` / `targetSdk 36`）上，把现有的 `UsbManager` 枚举 → `ACTION_USB_PERMISSION` 授权 → `UsbDeviceConnection` 建会话这条链路交给 libgphoto2，需要一手核实哪些事实：

1. **端口层接入点**：libgphoto2 的 `gp_port` / `libgphoto2_port` 如何向宿主提供 USB 访问能力？官方 `usb` 端口库在 Android 依赖 libusb 的哪些 usbfs 语义、这些语义在未 root 设备上是否可用？
2. **自定义端口可行性**：能否用 `UsbDeviceConnection` 的 bulk 收发实现一个自有 `gp_port`（注册/替换 port ops），而不改 libgphoto2 主体？需要实现哪些回调（open/close/read/write/check_int/timeout/clear_halt），事件通道（interrupt endpoint）如何处理？
3. **文件描述符与权限**：是否可把 `UsbDeviceConnection.getFileDescriptor()` 直接交给端口实现；授权撤销、拔线、`USB_DEVICE_DETACHED` 时 libgphoto2 的行为与需要的显式 `gp_camera_exit` 清理顺序？
4. **会话生命周期**：`gp_camera_init` / `gp_camera_exit` 与 `CONTEXT.md` 中 `Session`（打开期间相机不能拍照、一个进程最多一个 `Connected` 会话）的对应关系，以及并发调用、取消与超时的安全做法。
5. **事实出处**：给出 libgphoto2 版本、相关源文件与函数名、上游 issue/文档中关于 Android 的既有尝试与结论，标明哪些是已验证事实、哪些是推断。
