# 0017 — Sony PC Remote 的 PC 传输接收与主机快门

- 状态：已采纳
- 日期：2026-12-02
- 影响范围：`:app/ptp/camera/vendor`（`SonyProfile`、`SonyPcTransfer`、`SonyDeviceProperties`、`SonyCodes`）、`:app/ptp/camera`（`PtpSession` 的 data-out 事务、`CameraSyncEngine` 的无存储模式）、`:app/ptp/manager`（`UsbPtpConnectionController`）、`:app/activity`（`MainActivity`、`MonitorUiState`、`activity_main.xml`）

## 背景

Sony 初代 ZV-E10 在 **PC Remote（PC Control）** 模式下不向标准 PTP 暴露存储卡：`GetStorageIDs (0x1004)` 返回 `StoreNotAvailable (0x2013)`，Sony Camera Remote SDK v3 兼容表也把该机型的 `GetStorageIDs` / `GetObjectHandles` / 内容传输 API 标为不支持。把相机切到 MTP 可以读卡，但 MTP 是传图模式，连接期间不能操作相机，无法做到即拍即传。

PC Remote 下唯一能拿到新照片的路径是 **PC 传输对象**：相机把面向主机的照片放在固定句柄 `0xFFFFC001`，由 `Shooting File Info (0xD215)` 的 bit 15 通告；主机通过 `GetObjectInfo` / `GetObject` 下载。参考实现（gphoto2、pysonycam）都走这条路径。

## 决策

1. **模式识别在 SonyProfile 内完成**：只有 DeviceInfo 广告 `0x9201 SDIO_Connect` 时才进入 PC Remote 分支；MTP 分支保持原有存储路径。`0x9202` 请求 `0x12C`（SDIO 3.00）+ 属性选项标志 `1`，读回 data 第一个 `UINT16` 作为协商版本；握手结束后 best-effort 设置 `PriorityMode (0xD25A)=1` 和 `Still Image Save Destination (0xD222)=PC+Camera (0x0011)`。
2. **无存储同步模式**：PC Remote 分支下 `VendorProfile.requiresStorageForIngest=false`，`CameraSyncEngine` 跳过 `GetStorageIDs` 与卡基线，直接运行 Sony 事件通道；不把对象列表轮询作为该通道的回退（没有卡可查）。
3. **Sony PC 传输通道**：`SonyEventChannel` 轮询 `0x9209 SDIO_GetAllExtDevicePropInfo`，解析 `0xD215`：
   - 有 `0xD04B Image ID` 的机型按 Image ID 去重；
   - 无该属性的初代 ZV-E10 按 `bit15` 的上升沿去重；
   - 产出 `CameraEvent(handle=0xFFFFC001)`，沿用现有 `GetObjectInfo`/`GetObject` 下载与 `DownloadNaming` 落盘；
   - `rememberImported` 跳过该固定句柄，避免“每张新照片都被当成已导入”。
4. **主机快门**：`SonyRemoteCapture` 通过 `0x9207 SDIO_ControlDevice` 发送 S1/S2 的按下/释放（`0xD2C1`/`0xD2C2`，`0x0002`/`0x0001`），在此之前读取 `0x9209` 校验 `0x5013 Still Capture Mode` 是否为 `0x01`；必要时设置 `0x5013=0x01`，并再次确认 `0xD222` 为 PC 或 PC+Camera（相机-only 且写入被拒时拒绝拍摄，避免“快门按了但没有 host 对象”）。
5. **UI**：空状态在已连接且支持遥控快门时提供「立即遥控拍摄」；有照片时在底部胶片栏头部提供快门按钮；连接胶囊与空状态沿用现有状态机。控制器缓存 `supportsRemoteCapture`，非 Sony PC Remote 机型不显示该入口。

## 后果与限制

- **PC Remote 下不能枚举/删除卡内已有照片**；需要卡内浏览/删除时仍要切 MTP。MTP 与 PC Remote 在 ZV-E10 上互斥。PC 传输照片在应用里记录的是固定句柄 `0xFFFFC001`，下载后 RAM 对象即消失；这些照片不会参与机内删除（Sony PC Remote 的 DeviceInfo 也不广告 `DeleteObject`），卡内副本需在机身或 MTP 下管理。
- **本版未实现 Live View、曝光/对焦参数远程控制**；只实现单张主机快门与 PC 对象接收。
- **ZV-E10 没有 `0xD04B Image ID`**，去重依赖 `0xD215` 在 `GetObject` 后清零。若固件不按预期清零，可能出现“首张之后不再自动导入”；该行为需在 ZV-E10 实机验证。支持 Image ID 的机型走更稳的 ID 去重。
- 会话开始时若 RAM 里已有一张 ready 的旧照片，会被导入一次；不会因为句柄固定而永久跳过。
- 自动设置 `Save Dest.=PC+Camera` 会改变相机菜单；`PC+Camera` 需要可写存储卡，否则部分机型可能拒绝释放快门。属性写入被拒且当前为 camera-only 时，遥控快门返回失败并提示检查相机模式。
- 不提供 `0xD215` 的机型会记录一次 `sony_pc_property_missing` 并保持静默；这类机型应使用 MTP/存储路径，不能依赖 PC 传输通道。
- `0x9209` 数据集必须按协商版本解析：v3 枚举属性有第二组支持值，v2 没有；解析器以 `SonyProtocol.V3` 为界消费，避免后续属性错位。
- 不广告 `0x9209` 的 Sony PC Remote 机型仍走存储路径，会得到 RC2 的 `camera_storage_unavailable` 明确错误，而不是静默重连。

## 验证

- `SonyDevicePropertiesTest`：v2/v3 枚举数据集的当前值解析。
- `SonyPcTransferTest`：无存储时从 `0xFFFFC001` 下载；S1/S2 控制序列与 `0xD222` 写入；`0xD215` 上升沿去重；Image ID 去重。
- `SonyProfileHandshakeTest`：v3 握手参数与既有 MTP/拒绝分支不回归。
- `./gradlew :app:testDebugUnitTest :app:lintDebug`。
