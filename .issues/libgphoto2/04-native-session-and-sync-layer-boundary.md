# 如何划分原生会话与同步层边界

Type: grilling
Status: open
Assignee: unassigned
Parent: [用 libgphoto2 全面替代自研 PTP 协议栈](map.md)
Blocked by:
- [Android 授权连接如何交给 libgphoto2](01-android-usb-authorization-and-connection-handoff.md)
- [现有同步行为与机型如何验收](03-existing-sync-behavior-and-model-acceptance.md)

## Question

在 [Android 授权连接如何交给 libgphoto2](01-android-usb-authorization-and-connection-handoff.md) 与 [现有同步行为与机型如何验收](03-existing-sync-behavior-and-model-acceptance.md) 的结论之上，划清原生层与 Kotlin 同步层各自拥有什么：

1. **职责切分**：哪些能力下沉到原生（`gp_camera_init/exit`、对象列表、文件与缩略图下载、`DeleteObject`、厂商事件通道），哪些留在 Kotlin（`UsbPtpConnectionController` 的设备状态机、`SyncDeviceManager` 的增量判据、`LiveTetherPreset` 与 UI 通知）？给出逐用例的归属表。
2. **接口形态**：JNI 边界是「细粒度同步调用」还是「命令 + 回调/轮询」；错误如何跨边界表达（错误码枚举 vs 异常）；线程模型（native 调用在哪个 `Dispatcher`、是否允许并发、如何取消）。
3. **状态归属**：`Session` 的唯一真相放在哪一侧，Kotlin 侧状态机与原生相机句柄的生命周期如何绑定，重复 `init`/`exit`、拔线、进程被杀如何兜底。
4. **不变量**：哪些约束必须由边界强制（一个进程最多一个 `Connected` 会话、相机不可拍照期间不得静默长期占用、`DeleteOnCamera` 默认关闭且失败不删本机副本），以及如何用测试固定这些不变量。
