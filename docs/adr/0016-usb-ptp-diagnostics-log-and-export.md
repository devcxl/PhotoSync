# 0016 — USB/PTP 连接诊断日志：显式纯 JVM 接收器、写盘前脱敏与零权限 `.zip` 导出

- 状态：已采纳
- 日期：2026-11-30
- 影响范围：`:app/ptp/diagnostics`（`PtpDiagnosticSink`、`DiagnosticSanitizer`、`RollingPtpDiagnosticStore`、`DiagnosticReportBundler`、`IdlePollCoalescer`、`AndroidDiagnosticSnapshotCollector`）、`:app/ptp`（`PtpDeviceInfo`、`PtpSession`、`PtpCameraInitializer`、`PtpCamera`、`CameraSyncEngine`、`UsbPtpTransport`、`PtpUsbRecovery`、`UsbPtpConnectionController`）、`:app/receiver`（`UsbReceiver`、`UsbPermissionReceiver`）、`:app/activity`（`SettingsCategoryActivity`、`SettingsDiagnosticsSection`、`SettingsPtpDiagnosticsController`）、`AndroidManifest.xml`、`res/xml/ptp_diag_file_paths.xml`、`CONTEXT.md`
- 决策来源：GitHub Wayfinder 地图 #37（子工单 #38–#43）与 Spec #44
- 前序决策：`docs/adr/0014-settings-two-level-navigation.md`（二级设置页与一级 Hub 零 I/O）、`docs/adr/0002-ptp-layer-rewrite.md`（纯 JVM 可测 PTP 分层）

## 背景

用户在不同相机机型（如松下 DC-S5 固件 2.9，见 #29）上遇到无法建立 USB/PTP 会话或同步异常时，应用仅向系统 logcat 打印零散的 `Timber` 日志，且 `PtpSession` 未记录事务码与响应参数、`PtpDeviceInfo` 丢弃了 14 项中的 8 项、`UsbPtpTransport` 未记录完整接口/端点拓扑。普通用户无从向开发者回传有效排障线索，同时又担心导出日志泄露相机序列号、本机路径、照片文件名或云端凭据。

## 关键决策

### 1. 纯 JVM 显式 `PtpDiagnosticSink`，不挂载全局 `Timber.Tree`

诊断埋点通过独立的 `PtpDiagnosticSink` 接口注入 PTP 分层（默认 `NoOp`），与 `Timber` 完全解耦：

- 现有代码库包含面向开发者的 `Timber` 调试输出（含直接打印 Room 实体对象等遗留行）；若挂全局 `Timber.Tree` 拦字符串，极易意外采集编辑器/AI/云端模块日志或明文序列号，击穿隐私防线。
- 显式接口保持零 Android 依赖，允许 PTP 恢复、协议与同步单测直接注入真实临时目录滚动存储做端到端断言。

### 2. 默认常驻轻量录制 + 写盘前强制脱敏（Sanitize-on-Write）

- 不设「开启/关闭诊断」或「摘要/详细」模式开关，降低用户排障复现门槛。
- 所有事件在写入滚动存储前强制经 `DiagnosticSanitizer` 处理：
  - 机身序列号采用**安装级随机盐 + SHA-256 前 8 位十六进制**短指纹（未获 USB 授权时绝不读取 `UsbDevice.serialNumber`，避免 Android 10+ `SecurityException`）；清空日志时轮换盐。
  - 相机对象仅记句柄、格式码、小写扩展名与字节数，省略文件名主干；SD 卡省略 `volumeLabel` 与 `description` 原文；本机绝对路径一律替换为 `<path>`。
  - 导出期静态环境头采用显式白名单，完全隔离云端配置与本地素材名。

### 3. 私有缓存双文件滚动（`2 × 256 KB = 512 KB` 封顶）与高频空轮询折叠

- 落盘至 `cacheDir/ptp_diagnostics/` 下的活跃文件与归档文件，确保拔线、切后台或杀进程重启后仍保留最近故障现场，不按天数自动过期。
- 调用线程完成脱敏后非阻塞入有界队列（256 条，溢出丢弃最旧并记录 `queue_dropped`），由单一串行 IO 执行器顺序落盘、排空即 `flush`；导出快照与清空/轮换盐经同一串行边界排队，消除并发读半行竞态；任何磁盘/IO 异常内部限频静默降级，绝不中断正常 USB 同步。
- 256 KB 传输进度刻度不入日志；稳态空轮询经 `IdlePollCoalescer` 折叠为首次成功与 60 秒/状态变更合并心跳，所有非 `OK` 响应（含 `0x201E` 返回的 SessionID）、恢复重试与异常 100% 逐条保留。

### 4. 统一 `.zip` 零权限双通道分发，维持 ADR 0014 边界

- 统一导出单个 `application/zip` 压缩包（含 `environment.txt` 与 `ptp-log.txt`），并列提供 SAF「另存为」（注册在 `SettingsCategoryActivity`）与最小权限 `FileProvider`（仅暴露 `cacheDir/ptp_diag_share/`）系统「分享」；无历史记录时仍可导出实时环境与全量 USB 挂载拓扑。
- 遵循 ADR 0014：一级设置页 `SettingsActivity` 仍保持零磁盘 I/O；`SettingsCategory.ABOUT` 仍不修改任何 `AppSettings`/`EditorSettings` 偏好键；诊断日志 512 KB 封顶且清空动作归属诊断区，不新增 `StorageCategory` 第 6 分类。

## 风险与缓解

- **微信通过系统分享直接接收 `.zip` 兼容性不稳定** → 并列提供零权限 SAF「另存为」作为主保障路径（先存本地再在微信发文件或上传 GitHub）。
- **高频连拍或异常刷屏** → 稳态空轮询折叠 + 有界队列背压 + `512 KB` 硬封顶 + IO 异常严格隔离，确保零存储膨胀与零业务中断。
