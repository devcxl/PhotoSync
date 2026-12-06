# RawForge TreeNet Light 降噪基线（2026-11-29）

- 状态：**桌面基线已实测**；真机（ARM64）金标**待补测**（§8）
- 日期：2026-11-29
- 关联规范：`docs/dev/plans/archive/settings-nav-and-raw-denoise/spec.md` §2、§6、§7.2、§9、§10
- 关联工单：`docs/dev/plans/archive/settings-nav-and-raw-denoise/issues/02-r1-treenet-light-distribution-and-denoise-engine.md`
- 现场证据：`/tmp/opencode/raw-denoise-bench/`（`REPORT.md`、`probe_results.txt`、`bench_final.jsonl`、`bench2_sizes.jsonl`、`matrix2_sizes.log`、`models/*.onnx`、`opt_light.onnx`）

> **本文所有耗时、内存与 PSNR 都是桌面基线（Linux x86_64 / AMD Ryzen 5 3600 / ONNX Runtime 1.22.0 / CPU 2 线程），不是手机结论。**
> 它们只用于**选型、数值契约与相对行为**；移动端耗时、峰值 RSS 与主观画质是独立门禁，必须在
> Redmi K20 Pro（`raphael`）上另测并把结果回填到 §8。桌面测量机当时带负载（load average
> 2.5–4.8），报告原文已逐项标注波动。

---

## 1. 结论摘要（决定本实现的部分）

| # | 事实 | 依据 |
|---|---|---|
| 1 | 4 条镜像逐字节一致：`1,510,483 B` / `082612f3…c9bf78`（全量下载 4/4 命中） | §2、报告 §1 |
| 2 | opset 18 / IR v8 / 805 节点，全部 `ai.onnx` 标准算子，**零自定义算子**；ORT 1.22.0 实测支持到 opset 22 | 报告 §2.1、§2.2 |
| 3 | 输入 **FP16** `input[N,3,H,W]` + `cond[N,1]`，输出 FP16 `[N,3,H,W]`；fp32 送入直接 `INVALID_ARGUMENT` | 报告 §5.6 |
| 4 | 模型内部把 H/W 补零到 16 的倍数再裁回 → 任意尺寸可跑，非 16 倍数会多一次 `Pad`+`Slice`（约 6–7% 节点时间）与 16–32 px 边缘差异 | 报告 §3.4、§2.2 |
| 5 | 输出被模型自身 `Clip(0,1)` 硬裁：`>1.0` 的线性高光**必然丢失**，`-0.05` 会被"编"成 `+0.011` | 报告 §5.3 |
| 6 | `cond` 是弱门控：ISO 100 上对近净图像 PSNR **从 51.1 dB 掉到 39.6 dB**；ISO ≥3200 才净收益 | 报告 §5.2 |
| 7 | 分块与整图**本来就不等价**（SE 全局统计）：同内容单独跑 vs 大图内跑 mean 0.0042 / max 0.067 | 报告 §5.5 |
| 8 | 接缝：overlap 0 → 46.98 dB；overlap 64 → **48.45 dB**（max 误差 0.050 → 0.026）；边缘伪影只在 ≤2 px | 报告 §5.5 |
| 9 | CPU EP 不是原生 fp16：`ORT_ENABLE_ALL` 插入 **259 个 Cast**（全 `to=FLOAT`），Cast 占耗时 9.8–24.2% | 报告 §4 |
| 10 | 24 MP 推算（6000×4000）：Light 448/64 → **176 块 ≈ 38 s**（桌面 2 线程）；256/64 → 651 块 ≈ 58 s | 报告 §3.5 |
| 11 | 峰值 RSS 增量：tile 256 → **≈33 MB**；tile 448 → **≈110 MB**（Full 448 则 ≈306 MB） | 报告 §3.3 |
| 12 | 确定性：同进程重复推理 **bitwise 一致**；ORT 1.22 与 1.32 输出等价（末位 1 count） | 报告 §5.7 |

选型（Light 而非 Full/Heavy）的理由、以及 `448/64/384` 与 `256/64/192` 两档几何，见规范 §2.3 /
§6.3 / §11 决策 5–6；本文只记录支撑它们的实测数字。

---

## 2. 模型身份与分发

| 项 | 值 |
|---|---|
| 目录 id / version | `treenet-denoise-light` / `1` |
| 文件名 | `treenet_light_v1.onnx` |
| 字节数 | **1,510,483** |
| SHA-256 | `082612f3de352af7353cb3de893f8dd876b8cb942c53cf5c5f8ab4ae2cc9bf78` |
| 许可 | MIT（上游 `rymuelle/RawForge`）；`agriggio` 仓库卡片为 Apache-2.0（不一致，规范 `TD-6`） |

四条镜像（顺序即 `AiModelCatalog.RAW_DENOISE_TREENET_LIGHT.mirrorUrls`，由
`tools/verify-ai-model-catalog.sh` 逐条 HEAD + `Range: 0-65535` 探针并至少全量校验一条）：

1. `https://huggingface.co/agriggio/smart-onnx-models/resolve/main/treenet-light.onnx`
2. `https://hf-mirror.com/agriggio/smart-onnx-models/resolve/main/treenet-light.onnx`
3. `https://huggingface.co/AyedaOk/rawlab-models/resolve/main/models/rawdenoise-rawforge-shadowweightedl1-light/1.0/model.onnx`
4. `https://hf-mirror.com/AyedaOk/rawlab-models/resolve/main/models/rawdenoise-rawforge-shadowweightedl1-light/1.0/model.onnx`

探针实测：8/8（本模型 4/4）返回 HEAD 200、`accept-ranges: bytes`，`Range` 探针 206 且
`content-length` 与 pin 完全一致；HF 的 `x-linked-etag` 即文件 SHA-256，因此仅 HEAD 也能校验完整性。

---

## 3. 图契约（载荷与 dtype）

| 张量 | 形状 | dtype | 语义 |
|---|---|---|---|
| `input` | `[1,3,H,W]`（NCHW，H/W 动态） | **FP16** | `linear × autoBrightGain`，先 `clamp(0,∞)`，再 sRGB→Rec.2020，最后 `clamp(0,1)` |
| `cond` | `[1,1]` | **FP16** | `clamp(min(iso,65535)/6400, 0, 10.24)` |
| `output` | `[1,3,H,W]` | **FP16** | 线性 Rec.2020，已被模型裁到 `[0,1]` |

- 图首归一化常量 `mean = 0`、`std = 0.066650390625`（= 1/15.0037）：**App 侧不得做二次归一化**。
- `cond` 只在 1 处被消费（SE 式 FiLM 标量注入），不是逐层注入；`cond = 100` 直接崩坏
  （PSNR 24.6 dB），因此必须夹到 `[0, 10.24]`（公式上限 `65535/6400 = 10.2398`）。
- `cond ≈ 0` 与 `cond = 0.01` 输出几乎相同 → **低 ISO 没有"关闭"模式**，只能由 App 侧跳过推理
  （这条直接决定 `AutoHighIsoGate` 与 `strength == 0` 前置短路的存在）。
- 官方 manifest 与实测图结构互相印证：`input.kind = linear-rec2020-rgb`、`tileSize = 256`、
  `tileOverlap = 64`、`conditioning = iso-v1`、`normalization = min(iso,65535)/6400`。

---

## 4. 性能基线（桌面，2 线程，关 arena/mem_pattern）

单块耗时中位数（3 个独立进程 × 7 次计时）：

| 模型 | 256² | 320² | 384² | 448² | 512² |
|---|---|---|---|---|---|
| **Light** | 0.089 s（1.36 ms/MP） | 0.117 s（1.15） | 0.167 s（1.13） | **0.214 s（1.06）** | 0.415 s（1.58） |

- Light 的 per-pixel 成本近似线性；512² 因行跨度 2048 B 出现约 50% 的 cache 冲突惩罚。
- 非 128 倍数（320、448）在该环境更稳更快；非方形/非 2 幂尺寸表现正常（600×400 = 1.02 ms/MP 为全表最佳）。
- 会话初始化（读盘 + 图优化 + Cast 插入）：Light 0.106–0.114 s（桌面；手机预计 3–5×）。

24 MP 推算（`tile 数 × 单块中位耗时`，**未跑真实 24 MP**）：448/64 最快（176 块 ≈ 38 s），
256/64 为 651 块 ≈ 58 s，512/64 为 126 块 ≈ 52 s。

峰值 RSS（`VmHWM`，解释器基线 ~70 MB）：Light 256² → 103 MB（净 +33 MB）；448² → 180 MB（净 +110 MB）；
512² → 199 MB（净 +129 MB）。开启 arena 后 RSS 下降但不变快 → 关 arena 买到的是**可预测性**。

---

## 5. 数值行为与由此固化的契约

### 5.1 高光余量（`HighlightHeadroomGuard` 的来源）

| 输入 | Light 输出（ISO 6400） |
|---|---|
| −0.20 | 均值 3.7e-5（99.85% 被裁到 0，局部"洗白"到 0.029） |
| −0.05 | 均值 **+0.011**（负值被"编"成正，max 0.2017） |
| 1.00 | 均值 0.9980，81.5% 恰为 1.0，min 0.877 |
| 1.20 / 1.5 / 2.0 / 4.0 / 10.0 | **全部恒等于 1.000000** |

→ 引擎在**源域**逐像素保护：`w_hl = 1 - smoothstep(0.92, 1.0, peak)`、`w_lo = smoothstep(0.004, 0.02, peak)`，
`w = w_hl × w_lo`；`peak ≥ 1.0` 的像素保持源值（bit-exact），`peak ≤ 0.004` 的深阴影不被"编"出灰值。
0.92 / 0.004 两个阈值锚定在实测伪影幅度（0.011 洗白、0.029 局部过白、硬 1.0 裁剪），**不是实测拐点**。

### 5.2 ISO 门槛（`AutoHighIsoGate` 的来源）

| ISO | cond | 输入 PSNR | Light 输出 |
|---|---|---|---|
| 100 | 0.015625 | 51.11 dB | **39.58（−11.5）** |
| 800 | 0.125 | 42.06 | 38.71（−3.3） |
| 3200 | 0.5 | 36.00 | 37.64（+1.6） |
| 6400 | 1.0 | 32.96 | 37.32（+4.4） |
| 25600 | 4.0 | 26.65 | **35.49（+8.8）** |

→ 拐点在 **ISO ≈2000–3200**；默认门槛 1600（配合默认强度 70%）与默认模式 `AUTO_HIGH_ISO`
的可调档位（1600/3200/6400）见规范 §6.2。若真机在 ISO 1600–2000 上出现"编结构"，把默认改成
3200 即可（无 schema 变更）。

### 5.3 色域（`Rec2020Matrix` 的来源）

| 指标 | 结果 |
|---|---|
| 直接喂 sRGB PSNR | 36.39 dB |
| sRGB→Rec.2020→模型→sRGB PSNR | 35.63 dB（差 0.76 dB，非决定性） |
| 两条路径输出差 | mean 0.0030，p99 0.0161，max 0.0526 |
| 灰轴偏差 | ≤0.4%；饱和色 ≤1.8%（强绿 +1.3%/+1.1%） |

→ 模型**不是逐通道独立**（绿块 (0.1,0.5,0.1) 的 R 被抬到 0.1143）。按 manifest 做往返，代价只是
两次 3×3 矩阵；不做不会崩，但会留下"已知 1–2% 偏差"。

### 5.4 分块与接缝（`RawDenoiseSpec` / `RawDenoiseTileWeight` 的来源）

| 重叠 | 方式 | PSNR vs 整图单次 | mean\|Δ\| | max\|Δ\| |
|---|---|---|---|---|
| 0 | 硬切 | 46.98 dB | 0.0033 | **0.0503** |
| 32 | 羽化 | 47.70 dB | 0.0030 | 0.0293 |
| **64** | 羽化 | **48.45 dB** | 0.0027 | **0.0264** |
| 64 | 硬切 | 48.47 dB | 0.0027 | 0.0300 |

→ overlap 64 相对 0 是 +1.5 dB 且最大误差减半；羽化与硬切几乎无差别（块间差异是低频全局统计漂移，
不是突变）。边缘伪影只在 ≤2 px，因此 overlap 64 对卷积边缘绰绰有余，真正的成本是全局统计漂移。

---

## 6. 复现命令（摘要）

```bash
cd /tmp/opencode/raw-denoise-bench

# 1) 8 条镜像探针（HEAD + Range 0-65535）
./probe.sh                       # → probe_results.txt

# 2) 4 镜像 × 2 模型 + super-light 全量下载与 SHA-256
./download.sh                    # → models/*.onnx

# 3) 图结构与算子集
.venv122/bin/python inspect_onnx.py models/light_m1.onnx models/full_m1.onnx
.venv122/bin/python analyze_graph.py models/light_m1.onnx models/full_m1.onnx models/super_light.onnx

# 4) 单点计时与优化后图 dump（--save-opt 会写出 opt_light.onnx）
.venv122/bin/python bench.py --model models/light_m1.onnx --h 448 --w 448 --iters 7 --save-opt opt_light.onnx

# 5) 尺寸矩阵 / 最终数据
.venv122/bin/python run_matrix2.py sizes
.venv122/bin/python final_bench.py

# 6) 数值行为：平场、噪声、动态范围、细节、色域、接缝、补边、profile
.venv122/bin/python numeric.py flat light,full
.venv122/bin/python numeric.py noise light,full,superlight
.venv122/bin/python numeric.py range light
.venv122/bin/python mtf.py light
.venv122/bin/python gamut.py light
.venv122/bin/python seam.py light
.venv122/bin/python padcheck.py light
.venv122/bin/python prof.py models/full_m1.onnx 256 2
```

环境：Python 3.11（uv venv），`onnx 1.23.2`、`onnxruntime 1.22.0`（与 `onnxruntime-android:1.22.0`
同版本对齐），另备 `onnxruntime 1.32.0` 对照。

---

## 7. 代码侧落地（R1）

| 机会点 | 落地 |
|---|---|
| 模型分发护栏 | `AiModelCatalog.RAW_DENOISE_TREENET_LIGHT` + `tools/verify-ai-model-catalog.sh` 的 `url1..url4` |
| 分块几何 | `RawDenoiseSpec`（`448/64/384`、`256/64/192`）+ `RawDenoisePlanner`（全局锚定、末列 `extent - tile`、小图补到 16 倍数） |
| 重叠融合 | `RawDenoiseTileWeight`（`r_x × r_y`，按实测重叠宽度，双块/四块求和恒为 1） |
| 高光/深阴影 | `HighlightHeadroomGuard`（w = w_hl × w_lo，端点 bit-exact） |
| 色域 | `Rec2020Matrix`（D65 双向 3×3，行和为 1） |
| ISO 门控 | `AutoHighIsoGate` / `decideRawExportDenoise`（六条判据 + 三条前置短路） |
| 引擎 | `RawDenoiser`（单 session 串行 tile、进度、协作取消、OOM 关闭会话、`BAD_SIGNATURE` 前置） |
| 设置键 | `EditorSettings.aiRawDenoiseExportMode` / `…IsoThreshold` / `…Strength` + `ai_raw_denoise_tile_ms_` 动态前缀 |

---

## 8. 真机门禁（待补测，桌面数字不得直接当验收阈值）

| 用例 | 通过标准 | 状态 |
|---|---|---|
| 模型下载 | 四镜像至少 2 条 200 + Range 206；`1,510,483 B`；SHA-256 通过 | **待测** |
| 会话初始化 | 首次加载不崩；记录 `Cast` 是否存在（XNNPACK 未测，`TD-7`）；`activeSessionCount ≤ 1` | **待测** |
| 预览降噪（2048 帧，2.8 MP） | 软目标 ≤10 s、硬上限 ≤20 s；取消 ≤500 ms；不 ANR | **待测** |
| 24 MP 直出（ALWAYS） | 软目标 ≤5 min、硬上限 ≤10 min；进度按 tile 推进 | **待测** |
| 峰值 RSS | 直出 ≤400 MB；编辑器预览 ≤450 MB（含 GL 纹理）；不被 lmkd 杀 | **待测** |
| 高光余量 | `peak > 1.0` 区域降噪前后**逐字节相等** | **待测** |
| 平滑天空接缝 | 列梯度 ≤ 画面自身最大梯度（桌面判据 0.0032–0.0037 vs 0.0084）；Tier 2 强制路径单测一次 | **待测** |
| 主观画质 | ISO 1600/3200/6400 各 3 张：噪声下降可辨、细节不糊、16 px 周期凹陷不成"格子" | **待测** |
| 直出观感一致性 | 同一 RAW：旧 8-bit 直出 vs `strength = 0` 的 AI 路径逐像素 diff ≤1 级、p99 = 0 | **待测** |
| 低端档 | 强制 `tier = LOW`：tile 256 生效、651 块可完成、OOM 回落生效 | **待测** |

> 第一轮为**测量轮**（产出基线，不设硬指标）：记录 `ai_raw_denoise_tile_ms_<tier>`（448² 与 256²
> 各 5 次中位）、预览 2048 帧总耗时、24 MP 导出总耗时、`dumpsys meminfo` 的 `TOTAL PSS`；
> 第二轮回填本表并转为回归门禁。

---

## 9. 本文不能得出的结论

1. **手机端耗时/内存**：x86-64 AVX2 + 独立 L3 与 ARM64 的缓存层次、NEON/FP16、线程调度完全不同。
2. **XNNPACK / NNAPI EP**：完全未测；这是唯一可能真正吃到 fp16（或加速 `ReduceMean`）的方向。
3. **真实 RAW 主观画质**：全部为合成平场/合成噪声/正弦光栅，没有与 Lightroom/DxO/ART 的主观对比；
   ISO 拐点是 PSNR 判据，不代表观感。
4. **离线转 fp32 权重的收益**：仅由 profile（Cast 占 24.2%）推出的推论，未构造 fp32 版本实测。
5. **满幅 24 MP 端到端时间**：§4 是"tile 数 × 单块中位耗时"的推算，未跑真实 24 MP。
6. **super-light / heavy 变体**：super-light 只做单源校验（835,451 B），heavy 只有 `x-linked-etag`
   哈希（21,863,084 B，未下载、未跑图）→ 两者都**不进 v1 分发**（`TD-2`）。
