# `:gphoto2` — 测试包专用的 libgphoto2 相机驱动包

这个模块只服务于 **debug / 测试包**：把上游 libgphoto2 的 `ptp2` 相机驱动与 `usb1` 端口
驱动作为独立共享库打进 APK，让测试包启动后能真实加载并枚举驱动。正式包不依赖本模块，
因此不会携带任何 `libgphoto2*` 文件。

本模块不接管连接控制器、数据库或同步逻辑。唯一的主代码接入点是
`AndroidUsbCameraGateway.kt` 里的可选驱动目录探针：debug 变体通过
`META-INF/services` 注册一个实现，release 没有实现，探针返回 `not_bundled`。

## 固定版本与校验

版本号来自 `gradle/libs.versions.toml`，构建脚本在解压前逐个校验 SHA-256：

| 组件 | 版本 | 许可 | 校验值 |
|---|---|---|---|
| libgphoto2 | 2.5.34 | LGPL-2.1-or-later | `5df9e774eb4ab6087a193afff84dcafe9f666e3443fe29e73e6779f659ff7f28` |
| libusb | 1.0.30 | LGPL-2.1-or-later | `fea36f34f9156400209595e300840767ab1a385ede1dc7ee893015aea9c6dbaf` |
| libtool / libltdl | 2.5.4 | LGPL-2.1-or-later | `f81f5860666b0bc7d84baddefa60d1cb9fa6fceb2398cc3baca6afaa60266675` |

未修改上游源码。产物只做 `llvm-strip --strip-unneeded`，并清空 libtool 写入的构建机
`RUNPATH` 与构建根路径（不改变代码或 SONAME）。交叉编译时 `CC` 只使用工具链里的裸名称，
避免 configure 把 NDK 绝对路径写进 `HAVE_CC`；构建结束会用 `llvm-strings` 逐个模块确认
没有嵌入构建仓库、home、用户名或 NDK 路径，否则构建失败。

## 构建

```bash
# 可选：复用已下载的 tarball，避免重复下载
export GPHOTO2_CACHE_DIR=/path/to/tarball-cache

./gphoto2/scripts/build-gphoto-android.sh
```

要求：

- `gradle.properties` 里的 `android.ndkVersion`（当前 `29.0.14033849`）；脚本会核对
  `source.properties` 的实际 NDK 版本。
- 主机工具：`bash`、`curl`、`tar`、`make`、`sha256sum`、`find`、`sed`、**`python3`**。
- `python3` 是必需的：每个模块都必须清除构建机路径并验证，缺它构建直接失败。
- 不要求预装 autotools：发布 tarball 自带 `configure`。

脚本默认同时构建 `arm64-v8a` 与 `armeabi-v7a`，输出到
`gphoto2/src/main/jniLibs/<abi>/`。该目录是构建产物，已在 `.gitignore` 中忽略，不提交
任何二进制文件。

### 显式开启驱动包

普通干净 CI 可以不构建驱动；`src/main/jniLibs` 里即使有本机残留，也不会被普通 debug
APK 打包。只有显式传入 Gradle 属性才会启用：

```bash
./gradlew :app:assembleDebug -Pphotosync.gphoto2.requireDrivers=true
```

该属性同时：

1. 把 `src/main/jniLibs` 纳入 `:gphoto2` 的打包源集；
2. 要求两个 ABI 都存在且只存在批准的 7 个 `.so`，否则 `:gphoto2:verifyDriverModules` 失败；
3. 把 `BuildConfig.GPHOTO2_DRIVERS_REQUIRED` 设为 `true`，让设备验收测试拒绝跳过。

不传该属性时，`:gphoto2` 只保留 Kotlin 探针代码，debug APK 不含任何驱动 `.so`。

## 打包内容

每个 ABI 恰好 7 个 `.so`：

| APK 内文件名 | 上游来源 | SONAME |
|---|---|---|
| `libgphoto2.so` | `lib/libgphoto2.so` | `libgphoto2.so` |
| `libgphoto2_port.so` | `lib/libgphoto2_port.so` | `libgphoto2_port.so` |
| `libltdl.so` | `lib/libltdl.so` | `libltdl.so` |
| `libusb-1.0.so` | `lib/libusb-1.0.so` | `libusb-1.0.so` |
| `libgphoto2_camlib_ptp2.so` | `lib/libgphoto2/2.5.34/ptp2.so` | `ptp2.so` |
| `libgphoto2_iolib_usb1.so` | `lib/libgphoto2_port/0.12.2/usb1.so` | `usb1.so` |
| `libgphoto2_driver_probe.so` | 本项目 JNI 探针（MIT） | `libgphoto2_driver_probe.so` |

不打包 `canon`、`sony_dscf*`、`fuji`、`topfield` 等 camlib，也不打包 `ptpip`、`disk`、
`usbscsi`、`usb` 等 iolib。构建脚本会检查 camlib 目录里除 `ptp2.so` 外没有别的
`.so`；打包脚本会检查 APK 里除 `ptp2` / `usb1` 外没有别的 camlib/iolib，并校验每个模块的
SONAME、`NEEDED` 依赖集合、16 KB/Load 对齐、导出符号以及无构建机路径字符串。

## 运行时加载

`libltdl` 通过 `opendir` 枚举模块目录，所以模块必须位于真实目录，不能直接从 APK zip 里
加载。debug 变体通过 AGP 的
`variant.packaging.jniLibs.useLegacyPackaging = true` 让安装器把 `jniLibs` 解压到
`nativeLibraryDir`；release 保持默认的 `extractNativeLibs=false`，现有 native 负载不受影响。

JNI 探针在调用 libgphoto2 前设置：

```text
CAMLIBS=<nativeLibraryDir>      CAMLIBS_PREFIX=libgphoto2_camlib_
IOLIBS=<nativeLibraryDir>       IOLIBS_PREFIX=libgphoto2_iolib_
```

因此同一个扁平目录里其他 `.so`（LibRaw、`libc++_shared` 等）不会被当作驱动加载。

Android 应用 UID 不能扫描 `/dev/bus/usb`，libusb 默认设备发现会返回
`LIBUSB_ERROR_IO`，导致 `usb1` 在端口枚举时连通用端口都注册不了。探针在调用
`gp_port_info_list_load` 前通过官方默认选项 API 关闭设备发现：

```c
libusb_set_option(NULL, LIBUSB_OPTION_NO_DEVICE_DISCOVERY, 1);
```

这不是吞掉 `GP_ERROR_LIBRARY`：端口枚举仍必须成功，任何其他失败继续按
`LOAD_FAILED` 上报。真实相机会话仍由 `gp_port_usb_set_sys_device(fd)` 提供设备 fd。

## 单独重编并替换

每个模块都是 APK 里的独立文件，两个 ABI 各自一份。替换某个驱动不需要重编应用代码：

1. 按上面的步骤重新构建，或只重编需要替换的模块；
2. 用新文件替换 APK 内 `lib/<abi>/` 下的同名条目，保持文件名与 SONAME 不变；
3. 重新签名后安装。

不能只替换 arm64 而让 armv7 使用另一套不兼容的依赖；同一个 ABI 内的 7 个模块必须互相
兼容（`libgphoto2.so` / `libgphoto2_port.so` / `libltdl.so` / `libusb-1.0.so` 是公共依赖）。

## 验证

```bash
# 驱动测试包：包含且只包含批准模块，字节与独立构建一致，依赖/符号/对齐/路径全部校验
./gphoto2/scripts/verify-packaging.sh debug app/build/outputs/apk/debug/app-debug.apk

# 普通 debug 包（未传 requireDrivers）：不得出现任何驱动模块
./gphoto2/scripts/verify-packaging.sh debug-no-drivers app/build/outputs/apk/debug/app-debug.apk

# 正式包必须完全没有 libgphoto2 / libusb-1.0 / libltdl
./gphoto2/scripts/verify-packaging.sh release app/build/outputs/apk/release/app-release.apk
```

`debug` 模式会从 `android.ndkVersion` 定位 NDK，并用其中的 `llvm-readelf` / `llvm-nm` /
`llvm-strings` 校验依赖、符号和主机路径；`debug-no-drivers` 与 `release` 模式不需要 NDK。

还有一个自动的 release 依赖隔离任务：

```bash
./gradlew :app:verifyReleaseDriverIsolation
```

它检查 `releaseRuntimeClasspath` 不包含 `:gphoto2`，并已挂到 `preReleaseBuild`；CI 也会单独
执行一次，防止将来误把 `debugImplementation` 改成 `implementation`。

驱动专属测试：

- `gphoto2/src/test`：模块缺失、0 相机表、缺失/非法计数、`port_error`、未独立加载 usb1、
  非批准 camlib/iolib、上游错误与成功解析；`port_count=0` 仅在 usb1 独立加载成功时合法。
- `app/src/testDebug`：debug 变体注册了目录探针；未构建驱动时返回可诊断状态；并发调用只执行
  一次一次性探测。
- `app/src/testRelease`：release 没有 `GphotoDriverCatalog` 类，网关返回 `not_bundled`。
- `app/src/androidTest`：真实加载 7 个模块并枚举 Canon / Nikon / Sony 机型；`port_count=0`
  合法但要求 usb1 独立加载成功；普通包只在“模块缺失”时跳过，任何加载失败都失败；显式
  `requireDrivers` 验收时不允许跳过，并校验当前 ABI 必须是 `arm64-v8a` 或 `armeabi-v7a`。

> 当前分支没有真机证据：`androidTest` 只编译通过，未在设备上执行。双 ABI 的加载结论来自
> 构建与 APK 检查，不代表已在不存在的 armv7 设备上运行过。

## 真机会话验收（issue 04）

显式测试构建才会启用新栈；默认 debug 与 release 继续使用旧栈：

```bash
./gradlew :app:assembleDebug -Pphotosync.gphoto2.requireDrivers=true
```

该属性同时设置 `BuildConfig.GPHOTO2_NEW_STACK`，debug 变体才注册 gphoto2 会话适配器；未传时仅保留旧栈。

已实现：Android 枚举与手动授权、授权 fd 交给 `gp_port_usb_set_sys_device`、`gp_camera_init`、读型号/存储、单会话、串行 Open/Describe/Close、取消后先 `gp_camera_exit` 再关闭 `UsbDeviceConnection`。

**未完成的上游限制：** libgphoto2 2.5.34 的 `external_sys_device` 在同一进程内只接受第一次 fd，且没有失效 API；`gp_camera_exit` 也不会释放 libusb claim。因此：

1. 首次连接/读取/断开可实现。
2. 同一进程内拔线重插或第二次连接必须**显式失败**（错误信息要求重启应用），不得静默复用旧 fd，也不得退回旧栈。
3. issue 04 的“连续十次连接/断开”与“断开后再次连接拿到新会话”在未修改上游、且无真机补丁证据前**无法满足**，必须阻断放行。

### 可执行的真机步骤

1. 用启用参数构建并安装 debug 包；插入一台已确认真实 PTP 相机，点击连接并授予 USB 权限。
2. 在诊断导出或 `adb logcat` 中确认 `gphoto2 session_ready`，并核对型号与存储数量；应用侧 `cameraInfo()` 应返回同一份信息。
3. 连接期间确认相机不能拍照；点击断开后相机恢复可拍摄，应用回到断开状态。
4. 拔线：应用必须结束会话并关闭 fd；重新插线不得自动连接，必须再次点击并重新授权。
5. 再次连接：预期出现明确的“restart the app”阻断错误；这是当前上游 fd 缓存限制，不是静默降级。
6. 若需验证十次开合，必须先取得上游 fd 失效/重建方案及真机证据；本轮未修改上游、未在真机执行。

## 文件枚举与流式下载（issue 06 预研）

`GphotoSessionRuntime` 同时实现 `GphotoFileAccess`，这是下一步 debug adapter 唯一需要接的
类型化入口：

```kotlin
fun enumerate(refresh: Boolean = true): GphotoEnumeration
fun download(
    request: GphotoDownloadRequest,
    listener: GphotoTransferListener? = null,
): GphotoDownloadResult
fun cancelDownload()
```

接线示例（adapter 在自己的 `Dispatchers.IO` 上调用，本模块不引入协程依赖）：

```kotlin
val runtime = GphotoSessionRuntime.create(
    fdHandle = fdHandle,
    camlibDirectory = context.applicationInfo.nativeLibraryDir,
    homeDirectory = context.filesDir.absolutePath,
)
runtime.open()
val files: GphotoFileAccess = runtime

val listing = files.enumerate(refresh = true)
val entry = listing.entries.firstOrNull { it.name.endsWith(".JPG", ignoreCase = true) }
    ?: return
val staging = File(context.cacheDir, "ingest-${UUID.randomUUID()}.part")
when (val result = files.download(
    GphotoDownloadRequest(entry, staging),
    listener = { bytes, total -> /* 投递到 UI；不要在这里做阻塞 I/O */ },
)) {
    is GphotoDownloadResult.Success -> { /* 调用方把 staging 原子移动到最终路径并入库 */ }
    is GphotoDownloadResult.Cancelled -> { /* 暂存已被清理 */ }
    is GphotoDownloadResult.Failure -> { /* 按 code 归因；stagingFileRemoved=false 需要调用方清理 */ }
}
```

行为约束：

- **真实跨存储枚举**：按 `gp_camera_get_storageinfo` 的存储顺序，深度优先遍历每个
  `basedir`；存储信息不可用时回退到 `/`。顺序稳定：存储顺序、目录内文件、再子目录。
- **部分失败不丢**：单个目录列举、文件信息读取、根目录预热或缓存刷新失败都会进入
  `failures`，成功项照常返回；`complete` 只有在没有任何失败时才为 true。
- **刷新缓存**：`enumerate(refresh = true)` 调用 `gp_filesystem_reset` 清空 libgphoto2
  的前端目录缓存后再查询；`false` 只复用本会话上一份快照。`gp_filesystem_reset` 是
  2.5.34 安装头文件与导出符号中唯一可用的前端缓存失效入口，未修改上游。缓存失效后先
  列一次 `/` 以恢复存储伪目录。
- **对象身份**：公开 libgphoto2 API 不暴露 PTP object handle，因此枚举项一律是
  `GphotoObjectIdentity.Unknown(NO_STABLE_OBJECT_IDENTIFIER)`。路径、文件名、大小、mtime
  只作为展示/候选字段，永远不会被提升为 `Stable`；只有外部已验证的强标识才能通过
  `GphotoObjectIdentity.fromStrongIdentifier` 构造 `Stable`。
- **单个原件流式下载**：`gp_file_new_from_fd` 把调用方指定的暂存路径直接交给 libgphoto2，
  不经过整图内存；原生侧用 `O_CREAT|O_EXCL|O_NOFOLLOW` 创建 0600 文件，成功后 `fsync`，
  失败/取消时删除半写文件。已知总大小时，成功前还会校验实际写入字节数；不一致按
  `GP_ERROR_IO_READ` 归类并清理。暂存路径由调用方负责选择绝对路径；已存在、符号链接、
  相对路径或含 `..` 的请求直接拒绝。
- **取消与进度**：`cancelDownload()` 只翻转原生原子标志，不等待会话串行锁；下载线程通过
  `GPContext` 取消回调在下一个可中断点退出。进度按“已写字节 / 总字节”回调，总大小未知
  时回调为 `0/0`（Kotlin 侧映射为 `totalBytes=null`，UI 应显示不确定进度）。进度回调运行在
  串行会话锁内，禁止回调里再次调用 `enumerate` / `download`；嵌套相机会话调用会显式抛出
  `GphotoSessionException`。
- **禁止操作**：本路径只调用 `gp_camera_folder_list_*`、`gp_camera_file_get_info` 和
  `gp_camera_file_get`；不删除、不触发快门、不上传、不修改相机配置。

静态边界检查与打包检查：

```bash
./gphoto2/scripts/verify-file-api-boundary.sh
./gphoto2/scripts/verify-packaging.sh debug app/build/outputs/apk/debug/app-debug.apk
```

`verify-packaging.sh` 在检查 APK 前会先跑边界脚本，并额外确认探针导出了
`sessionEnumerate` / `sessionDownload` / `sessionCancelDownload`。

## 许可与通知

第三方声明、文件名映射与替换说明见仓库根目录 `THIRD_PARTY_NOTICES.md` 的
“libgphoto2 相机驱动包”一节；许可原文在 `gphoto2/licenses/`。
