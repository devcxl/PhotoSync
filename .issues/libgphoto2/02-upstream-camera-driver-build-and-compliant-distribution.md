# 上游相机驱动如何构建和合规分发

Type: research
Status: open
Assignee: unassigned
Parent: [用 libgphoto2 全面替代自研 PTP 协议栈](map.md)
Blocked by: none

## Question

把 libgphoto2 及其相机驱动（camlib）引入 Android 并随 APK/AAB 分发，需要一手核实哪些事实：

1. **构建面**：给定版本号的 libgphoto2 + libgphoto2_port + 依赖（libusb / libltdl / libxml2 / libjpeg 等），用 NDK + CMake 交叉编译 `arm64-v8a` / `armeabi-v7a`（及是否需要 `x86_64`）的可行性与坑；哪些 camlib 必须编入才能覆盖 Canon EOS / Nikon / Sony 及通用 PTP（`ptp2`），哪些 iolib 可以裁掉。
2. **产物与体积**：各 camlib 与 `libgphoto2.so` / `libgphoto2_port.so` 的 stripped 体积量级，静态链接与动态链接的取舍；与 `libraw/` 现有 `c++_shared` / OpenMP 布局是否冲突。
3. **许可证与分发义务**：libgphoto2 与 camlib 的确切许可证（LGPL 版本、是否含 GPL 部分），在闭源应用内以动态库形式分发需要履行哪些义务（可替换性、源码与构建脚本提供方式、`THIRD_PARTY_NOTICES.md` 写法），并与现有 LibRaw LGPL-2.1 独立 `.so` 做法是否一致。
4. **运行时前提**：camlib 依赖的 udev/hotplug、`/proc`、环境变量（`CAMLIBS`、`IOLIBS`）在 Android 沙箱内的替代方案；是否需要把 camlib 内嵌进 APK 的 native lib 目录并显式设置搜索路径。
5. **事实出处**：上游构建文档、`configure.ac`/`CMakeLists.txt`、许可证原文，以及现成 Android 移植先例的实际结论。
