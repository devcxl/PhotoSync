# 用 libgphoto2 全面替代自研 PTP 协议栈

Labels: wayfinder:map

## Destination

产出一份零待决、可直接交接的迁移规范：由 libgphoto2 承接 PhotoSync 现有的全部相机连接与取图能力（检测、USB 授权后连接、浏览、同步、DeleteOnCamera、厂商事件通道），保证现有 Android USB 授权流程、同步策略与 UI 行为不退化，并在真机验收通过后彻底移除 `app/src/main/java/cn/devcxl/photosync/ptp/` 下的自研 PTP 协议栈。

## Notes

- **领域**：Android 相机伴侣应用（`app`，`minSdk 24` / `targetSdk 36`，XML + ViewBinding，无 Jetpack Compose）。现状分布：`ptp/protocol/`（PIMA 15740 容器与数据集）、`ptp/transport/`（USB bulk 传输）、`ptp/camera/`（`PtpCamera` 会话/事务层与同步引擎）、`ptp/camera/vendor/`（Canon EOS / Nikon / Sony 厂商事件通道）、`ptp/manager/`（`UsbPtpConnectionController`、`SyncDeviceManager`）；另有 `ptp/detect/`（`CameraDetector` 厂商识别）、`ptp/interfaces/`（传输/下载监听接口）、`ptp/diagnostics/`——这三者的去留（随协议栈删除还是改挂到新栈）由边界工单判定。
- **必须保留的既有行为（迁移只换实现，不改对外语义）**：
  - **Android USB 授权**：`UsbManager` 枚举形似相机的设备（`Detected`）→ 请求 `ACTION_USB_PERMISSION` → 授权后建会话；拔线即失效、需重新授权；USB 授权与存储运行时权限仍是两套机制。
  - **同步策略**：按 `SyncDevice` 记录已同步标识与最近同步时间做增量拉取（换线/换口不影响记录）；`AutoFollow` 默认开启但不抢焦点；`LiveTetherPreset` 入库即套预设，低端档静默降级不阻塞同步。
  - **UI**：`ViewPager2` + `RecyclerView` 浏览、缩略图（512px）→ 全屏预览 → RAW 解码三级加载、`DeleteOnCamera` 每次由用户勾选且相机拒绝时本机副本也不删、导出统一走 `MainActivity.saveToGallery`。
- **参考材料**：
  - 领域词汇表：`CONTEXT.md`（`Camera` / `Detected` / `SyncDevice` / `Session` / `Connected` / `USB 授权` / `Sync` / `Export` / `DeleteOnCamera` 等术语及其 `_Avoid_` 列表，工单措辞以此为准；注意 `Session` 打开期间相机不能拍照，释放时机属于用户可见行为）。
  - wayfinder 既有地图与工单范式：`.scratch/ai-tools/map.md`、`.scratch/cloud-layer-editing/map.md` 及其 `wayfinder/`、`issues/` 子文件——本图沿用其 `Type` / `Status` / `Assignee` / `Parent` / `Blocked by` 头字段、「用名字引用工单、绝不使用裸编号」的索引约定，以及 `Decisions so far` 一行一工单的收敛方式。
  - 原生库与合规先例：`libraw/`（CMake + JNI，LibRaw LGPL-2.1 以独立 `.so` 动态链接、仅经公开接口调用）与 `THIRD_PARTY_NOTICES.md`，是 libgphoto2 构建与 LGPL 分发义务最贴近的参照基线；非显然决策落 `docs/adr/`。
  - 推进工单时按类型查阅 Skill：`research`（一手事实调研）、`grilling` + `domain-modeling`（边界与切换决策）。
- **本地前沿查询**（本轮只做机械建图；前沿 = 未认领且未被阻塞的 open 工单）：
  ```bash
  cd .issues/libgphoto2
  rg -l '^Status: open' .          # 全部未关闭工单
  rg -l '^Blocked by: none' .      # 其中当前可直接认领的前沿
  ```
  认领时把 `Status: open` 改为 `in-progress` 并补 `Assignee` / `Claimed`；关闭后把结论收敛成一行写进下方 `Decisions so far`。
- **硬约束**：迁移期间不新增相机功能；新栈未通过真机验收前旧栈保持可用，随时可回滚。

## Decisions so far

<!-- 索引：每个已关闭工单一行，足以判断相关性，然后顺着链接放大看工单保存的细节 -->

## Not yet specified

<!-- 在范围内但暂时还无法成工单的迷雾；随前沿推进而毕业 -->

- **机型差异暴露后的补偿策略**：Canon EOS / Nikon / Sony 及更老机型在 libgphoto2 下的对象列表、文件名编码、事件通道与 `DeleteObject` 支持差异一旦暴露，逐机型补偿应放在原生适配层、camlib 选用还是配置表，尚未划界。
- **异常恢复细节**：传输中断、相机休眠/关机、USB 重枚举、会话被相机侧抢占、相机拒绝删除等失败路径的重试与 `Session` 释放口径、用户可见提示文案，待边界工单定稿后再成工单。

## Out of scope

<!-- 被判定在目的地之外的工作；关闭，永不毕业 -->

- **新增遥控拍摄（remote capture）**：即便 libgphoto2 具备该能力，本轮只求等价替换，不开新功能。
- **新增参数调校（读写相机侧曝光/白平衡等设置）**：不属于迁移范围。
- **新增实时取景（live view）**：不引入取景流及其 UI。
- **本轮直接执行迁移实施**：本图只收敛规范与验收口径，代码落地在交接后另行排期。
