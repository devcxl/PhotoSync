# 第三方开源组件声明（Third-Party Notices）

PhotoSync 本身以 [MIT](LICENSE) 许可发布。本文件列出随应用分发的第三方组件、许可、源码
位置，以及 LGPL 组件的替换方式。

## LibRaw

- **版本**：0.21.4
- **源码**：`libraw/src/main/cpp/third_party/LibRaw/`（git submodule）
- **许可**：LGPL-2.1 / CDDL-1.0 双授权；本项目按 **LGPL-2.1** 分发
- **产物**：独立的 `lib/<abi>/libraw.so`

### LGPL-2.1 合规说明

LGPL-2.1 第 6 条要求：把该库组合进非 LGPL 应用分发二进制时，必须允许接收者修改该库并
替换应用中的对应库文件。本项目通过以下方式满足：

1. LibRaw（连同静态链接其中的 MIT 许可 Little-CMS 与 OpenMP 运行时）编译为**独立的**
   `libraw.so`，不与 JNI 桥接库 `libraw_wrapper.so` 静态合并；
2. 完整源码与构建脚本随仓库提供：`libraw/src/main/cpp/third_party/LibRaw` 与
   `libraw/src/main/cpp/CMakeLists.txt`；构建环境为 Android NDK + CMake（版本见
   `libraw/build.gradle` 与 CI workflow）；
3. 任何人均可修改 LibRaw 源码、重新编译 `libraw.so`，替换 APK 中的
   `lib/<abi>/libraw.so`，重新签名后安装；本项目不限制为替换该库而进行的重打包；
4. `libraw_wrapper.so` 只通过 LibRaw 的公开 C++ 接口动态链接 `libraw.so`。

**当前限制**：JNI 桥接层中自动高光增益的上限（`raw_autobright.cpp`）仍读取 LibRaw 的
内部直方图（`get_internal_data_pointer()`），因此替换 `libraw.so` 时请使用 **0.21.x**
兼容构建，以保证内部结构布局一致；后续会改为仅依赖公开 API。

## libgphoto2 相机驱动包（仅测试包）

- **版本**：libgphoto2 2.5.34、libusb 1.0.30、libtool / libltdl 2.5.4
- **源码**：
  - <https://github.com/gphoto/libgphoto2/releases/tag/v2.5.34>
    （tarball `libgphoto2-2.5.34.tar.bz2`，SHA-256
    `5df9e774eb4ab6087a193afff84dcafe9f666e3443fe29e73e6779f659ff7f28`）
  - <https://github.com/libusb/libusb/releases/tag/v1.0.30>
    （SHA-256 `fea36f34f9156400209595e300840767ab1a385ede1dc7ee893015aea9c6dbaf`）
  - <https://ftp.gnu.org/gnu/libtool/libtool-2.5.4.tar.xz>
    （SHA-256 `f81f5860666b0bc7d84baddefa60d1cb9fa6fceb2398cc3baca6afaa60266675`）
- **构建脚本**：`gphoto2/scripts/build-gphoto-android.sh`（校验上述 SHA-256，使用
  `gradle.properties` 固定的 NDK 版本交叉编译，不使用源码补丁）
- **许可**：
  - libgphoto2 核心与 `ptp2` 相机驱动：**LGPL-2.1-or-later**
  - `libgphoto2_port` / `usb1` 端口驱动：**LGPL-2.0-or-later**（`COPYING.LIB` 为
    Library GPL v2，文件头均含 “or later”）
  - libusb：**LGPL-2.1-or-later**
  - libltdl：**LGPL-2.1-or-later**
  - 许可原文随仓库保存在 `gphoto2/licenses/`
- **产物与文件名映射**：仅 **debug / 测试包** 携带下列独立共享库；正式包不含任何
  `libgphoto2*` 或 `libusb-1.0` 条目。

  | APK 内条目 | 上游模块 |
  |---|---|
  | `lib/<abi>/libgphoto2.so` | `libgphoto2.so` |
  | `lib/<abi>/libgphoto2_port.so` | `libgphoto2_port.so` |
  | `lib/<abi>/libltdl.so` | `libltdl.so` |
  | `lib/<abi>/libusb-1.0.so` | `libusb-1.0.so` |
  | `lib/<abi>/libgphoto2_camlib_ptp2.so` | `libgphoto2/2.5.34/ptp2.so` |
  | `lib/<abi>/libgphoto2_iolib_usb1.so` | `libgphoto2_port/0.12.2/usb1.so` |
  | `lib/<abi>/libgphoto2_driver_probe.so` | 本项目 JNI 探针（MIT） |

- **只编入 PTP 与 USB 端口驱动**：`--with-camlibs=ptp2`，只打包 `ptp2` 与 `usb1`。
  不包含 `canon`、`sony_dscf*`、`fuji`、`topfield`、`mustek`、`minolta-dimagev`、
  `stv0680` 等 camlib，因此不引入上游仅 GPL 授权的历史驱动。
- **是否修改上游**：未修改上游源码。产物仅执行 `llvm-strip --strip-unneeded`，并清空
  libtool 写入的构建机 `RUNPATH` 与构建根路径；SONAME 与导出符号不变。交叉编译使用
  裸 `CC` 名称并逐个模块检查 `llvm-strings`，不允许嵌入构建机 home、用户名或 NDK 路径。
- **可替换方式（LGPL-2.1 §6）**：模块保持为独立 `.so`，JNI 探针只通过 libgphoto2 的公开
  接口调用，不静态合并。任何人可按 `gphoto2/README.md` 重新编译，替换 APK 内
  `lib/<abi>/` 下的同名文件（文件名与 SONAME 必须保持一致），重新签名后安装；替换驱动
  不需要重编应用代码。同一 ABI 内的 7 个模块必须互相兼容。
- **打包前提**：`libltdl` 用 `opendir` 枚举模块目录，因此测试包通过
  `useLegacyPackaging=true` 把模块解压到真实 `nativeLibraryDir`；不能直接从 APK zip 加载。
- **说明**：以上仅为构建与合规声明，尚未进行真机加载验收。

## Little-CMS (lcms2)

- **版本**：2.18
- **源码**：`libraw/src/main/cpp/third_party/Little-CMS/`（git submodule）
- **许可**：MIT
- **链接方式**：静态链接进 `libraw.so`

## libjpeg-turbo

- **版本**：3.2.2
- **源码**：`libraw/src/main/cpp/third_party/libjpeg-turbo/`（git submodule）
- **许可**：IJG / BSD-3-Clause / zlib（详见上游 `LICENSE.md`）
- **链接方式**：以静态库形式链接进 `libraw_wrapper.so`，仅启用编码器；符号通过
  `-Wl,--exclude-libs,ALL` 隐藏，避免与系统 `libjpeg.so` 冲突。

## ONNX Runtime

- **版本**：1.22.0（`com.microsoft.onnxruntime:onnxruntime-android`）
- **源码**：https://github.com/microsoft/onnxruntime
- **许可**：MIT
- **产物**：`lib/<abi>/libonnxruntime.so` 与 Java/Kotlin 绑定，随安装包分发
- **隐私**：Manifest 显式移除上游后加入的遥测 `ContentProvider`
  （`ai.onnxruntime.TelemetryInitializer`），本应用不向 Microsoft 1DS 发送任何数据。

## MODNet

- **版本**：ONNX FP32 导出（`Xenova/modnet`，512×512）
- **源码**：https://github.com/ZHKKKe/MODNet
- **许可**：Apache-2.0（代码与权重）
- **分发方式**：**不内置于安装包**。设置页「AI 模型管理」按需下载（HuggingFace 上游 →
  `hf-mirror.com` 镜像回退），或由用户通过 SAF 导入本地 `.onnx` 文件；两种路径都先校验固化
  的精确字节数与 SHA-256 才会启用模型。旧的 GitHub Releases 主源（`ai-models-v1`）已返回
  404，不再作为镜像。
- **用途**：生成人像主体蒙版，用于主体虚化与透明 PNG 导出。

## MI-GAN

- **版本**：MI-GAN-512 pipeline ONNX 导出（`migan_pipeline_512_v1.onnx`，28,079,181 B）
- **源码**：https://github.com/Picsart-AI-Research/MI-GAN
- **导出来源**：上游社区导出的 pipeline 变体（`andraniksargsyan/migan` 的
  `migan_pipeline_v2.onnx`），由上游仓库发布，**非本仓库自产**；输入为 uint8 `image` + uint8
  `mask`（H/W 动态），输出为 uint8 RGB，掩码语义为 `255 = 保留 / 0 = 待修复`。
- **许可**：MIT（代码 `LICENSE` 与权重 `LICENSE-WEIGHTS` 均为 MIT）；上游模型卡标注
  `license: mit`。第三方镜像 `anyisalin/migan-onnx` 与主源字节一致，但没有许可元数据，因此
  只作为第三兜底，不作首选。
- **分发方式**：**不内置于安装包**。设置页「AI 模型管理」按需下载（HuggingFace 上游 →
  `hf-mirror.com` 同域镜像 → 字节一致的第三方镜像），或由用户通过 SAF 导入本地 `.onnx`
  文件；两条路径都先校验固化的精确字节数与 SHA-256
  （`6f1f3530a1a2324b19752018ce756088b07973cda8d7d890034ace5c8a48c40b`）才会启用模型。
- **兼容识别**：旧的生成器-only 导出（`migan_generator_512_v1.onnx`，28,026,303 B /
  `522048b4fc3fae7adff3af48859cd8d19412d02a8a9420614f3d4474a0901bfe`）从未发布，但仍保留为
  只读目录条目，供本地导入识别与运行时变体探测使用；它不出现在下载按钮上。
- **运行时变体**：安装或首次使用时按 ONNX 输入签名判定执行形态——`PIPELINE_UINT8`（本节的
  uint8 `image` + `mask`）或 `GENERATOR_FIXED_512`（旧 generator 的 float32 `[1,4,512,512]`）；
  目录条目的提示不参与判定，文件签名才是判据。
- **用途**：涂抹区域内容感知修复（智能消除）。
- **合规说明**：仓库自身以 MIT 分发，随应用分发的声明保留在上游仓库
  `LICENSE-WEIGHTS` 与本文件；若上游权重许可发生变化，删除该按需模型即可，不影响安装包其余部分。

## TreeNet Light（RAW 线性降噪）

- **版本**：TreeNet Light ONNX 导出（`treenet_light_v1.onnx`，**1,510,483 B**）
- **上游**：https://github.com/rymuelle/RawForge
- **导出来源**：权重由上游发布，**本仓库不重新导出、不改写权重**；四个镜像逐字节一致
  （2026-11-29 全量下载后 SHA-256 全部命中
  `082612f3de352af7353cb3de893f8dd876b8cb942c53cf5c5f8ab4ae2cc9bf78`）：
  1. `https://huggingface.co/agriggio/smart-onnx-models/resolve/main/treenet-light.onnx`
  2. `https://hf-mirror.com/agriggio/smart-onnx-models/resolve/main/treenet-light.onnx`
  3. `https://huggingface.co/AyedaOk/rawlab-models/resolve/main/models/rawdenoise-rawforge-shadowweightedl1-light/1.0/model.onnx`
  4. `https://hf-mirror.com/AyedaOk/rawlab-models/resolve/main/models/rawdenoise-rawforge-shadowweightedl1-light/1.0/model.onnx`
- **许可（如实写法）**：**MIT**（上游 `rymuelle/RawForge` 仓库 API 实测 `spdx_id: MIT`，
  `AyedaOk/rawlab-models` 的逐模型 `model.json` 也声明 `"spdx": "MIT"`）；
  **但** `agriggio/smart-onnx-models` 的 HuggingFace 卡片是**仓库级 Apache-2.0**（同仓还混放
  SAM2 / Big-LaMa 等模型，统一声明），**与本模型的 MIT 声明不一致**。该不一致记录为规范 `TD-6`；
  若上游或托管方统一声明，本条随之更新。
- **分发方式**：**不内置于安装包**。设置页「AI 模型管理」按需下载（四镜像顺序回退），或由用户通过
  SAF 导入本地 `.onnx` 文件；两条路径都先校验固化的精确字节数与 SHA-256
  （`082612f3de352af7353cb3de893f8dd876b8cb942c53cf5c5f8ab4ae2cc9bf78`）才会启用模型。
- **图契约**：`input` `tensor(float16)` `[1,3,H,W]`（线性 Rec.2020，动态 H/W）+ `cond`
  `tensor(float16)` `[1,1]`（`min(iso,65535)/6400`），输出 `output` 同形 FP16；opset 18、零自定义算子。
  模型自身把输出硬裁剪到 `[0,1]`，因此应用侧对 `>1.0` 的线性高光做逐像素源域保护
  （`HighlightHeadroomGuard`），不依赖模型透传。
- **用途**：高感 RAW 的线性域 AI 降噪（RAW 直出与编辑器烘焙）。JPEG 照片不使用此模型：
  8-bit sRGB 不是它的输入域。
- **合规说明**：跨用户设备分发的只有权重文件与上述声明；删除该按需模型即可移除全部相关字节，
  不影响安装包其余部分。

## 程序化天空（P3）

- **实现**：`editor/src/main/java/cn/devcxl/photosync/editor/domain/ProceduralSky.kt` 与
  `editor/src/main/java/cn/devcxl/photosync/editor/render/SkyShaderSources.kt`
- **许可**：项目自研，随本仓库以 MIT 发布
- **分发方式**：随应用**内置** 4 组 0 KB 程序化大气基准（`clear_blue`、`sunset_glow`、
  `blue_hour`、`warm_dusk`）。它们由 Shader 按解析式实时生成，不包含任何第三方位图或权重，
  不产生额外署名义务。

## 可选 CC0 高清云彩包（P3）

- **分发方式**：**不内置**。仅在用户主动从「AI 模型管理」下载并启用时按需获取，存放于
  `<filesDir>/models/sky-pack-cc0-clouds/`，与 ONNX 模型共享多镜像下载与 SHA-256 校验路径。
- **许可要求**：只接受 **CC0-1.0 / Public Domain** 素材。每个包的作者、原始 URL、许可文本与
  CC0 声明必须在发布说明和本节逐条记录，并固化精确字节数与 SHA-256 之后才可发布。
- **当前清单**：当前版本尚未发布任何 CC0 天空包（`SkyModelCatalog.CC0_CLOUD_PACK` 是未固化
  的预留槽位，`isPinned == false`，安装会以 `NOT_AVAILABLE` 干净失败），因此本节暂无条目。
  新增包时必须先补齐上述出处与校验值。

## Android NDK 运行时

- **libc++_shared**（`lib/<abi>/libc++_shared.so`）：Apache-2.0 with LLVM exceptions。
  `libraw.so` 与 `libraw_wrapper.so` 共享该运行时，以保证跨 `.so` 边界传递 C++ 对象安全。
- **libomp**（OpenMP）：Apache-2.0 with LLVM exceptions。静态链接进 `libraw.so`，其符号
  导出供 `libraw_wrapper.so` 复用，确保进程内只有一份 OpenMP 线程池。

## 报告问题

如发现许可或归属问题，请在仓库 Issues 中提出；如需要替换 LibRaw，可按上文步骤自行重编
`libraw.so` 并重打包。
