# 0015 — 线性光 RAW AI 降噪：TreeNet Light、预览缓存与三档烘焙

- 状态：已采纳
- 日期：2026-11-29
- 影响范围：`:editor/vision`（`RawDenoiser`、`RawDenoisePlan`、`RawDenoiseSpec`、`RawDenoiseConditioning`、`RawDenoiseTileCodec`、`RawDenoiseTileWeight`、`HighlightHeadroomGuard`、`Rec2020Matrix`）；`:editor/domain`（`RawDenoiseOps`、`EditValidator`、`EditGraphJsonCodec`、`CopyMask`、`SourceSlicePlanner`）；`:editor/ui`（`EditorRawDenoiseCoordinator`、`RawDenoisePanelBinder`、`EditorPanelController`）；`:editor/render`（`BackgroundPreviewRenderer`、`EditorPreviewSession`）；`:editor/export`（`RawDenoiseBakeStage`、`BakeSourceTextures`、`BakeBandEncoder`、`BakeExporter`）
- 规格：`docs/dev/plans/archive/settings-nav-and-raw-denoise/spec.md` §6.3、§8
- 研究：`docs/research/2026-11-29-raw-denoise-treenet-baseline.md`

## 背景与目标

RAW 直出与编辑器此前只有显示域的小半径降噪（Pass C 的 `NoiseReductionOps`）。高感 RAW 的噪声在
线性域就已进入每个像素，先发展到显示域再平滑只能压掉已经混叠的色块，无法恢复被噪声淹没的细节。
本 ADR 记录把端侧线性域 AI 降噪接入编辑器非破坏性链路与全分辨率烘焙的决策，以及明确不做的事。

## 关键决策

### 1. v1 只分发 TreeNet Light

选型来自桌面基准（2 线程 CPU、ONNX Runtime 1.22.0，见研究文档 §1–§3）：

| 维度 | Light | Full | 决策依据 |
|---|---|---|---|
| 权重体积 | 1,510,483 B | 10,073,980 B（6.7×） | 首装成本与镜像失败面 |
| 24 MP 单次耗时 | ≈38 s | ≈2.2 min | 编辑器预览与导出可接受性 |
| 峰值 RSS 增量 | ≈110 MB | ≈306 MB | 低端机与 512 MB 导出预算 |
| 高 ISO 观感 | 更好 | 略逊 | 目标区间是 ISO 1600–6400 |
| 低 ISO 合成平场 PSNR | 39.58 dB | 41.50 dB | 该区间被 `AutoHighIsoGate` 默认跳过 |
| ETA 可预测性 | tile 耗时稳定 | `ReduceMean` 双峰 | 没有可信实测就不报秒 |

结论：v1 固定 `AiModelCatalog.RAW_DENOISE_TREENET_LIGHT`；Full/Heavy 只作为 `TD-2` 记录，未来若需要
只需新增目录项，不改管线。`variantHint` 保持 `null`，`InpaintVariant` 与降噪无关。

### 2. 输入必须走线性 sRGB ↔ Rec.2020 往返

上游声明 `linear-rec2020-rgb`。App 侧只做三步：`linear × autoBrightGain → clamp(0,∞) → Rec.2020 →
clamp(0,1) → FP16`，输出再 `Rec.2020 → sRGB → ÷ gain`。矩阵由 CIE 1931 基色与 D65 推导（不是抄表）：

```
sRGB → Rec.2020                          Rec.2020 → sRGB
[ 0.6274039  0.3292830  0.0433131 ]     [ 1.6604910 -0.5876411 -0.0728499 ]
[ 0.0690973  0.9195404  0.0113623 ]     [-0.1245505  1.1328999 -0.0083494 ]
[ 0.0163914  0.0880133  0.8955953 ]     [-0.0181508 -0.1005789  1.1187297 ]
```

float32 往返误差 `< 1e-5`（单测固定种子）。**禁止二次归一化**：模型内部已有
`mean = 0 / std = 0.066650390625`。

### 3. 高光用逐像素 guard，不整体缩放白点

`w_hl = 1 - smoothstep(0.92, 1.0, peak)`，`peak = max(r,g,b)`（线性、已乘 `autoBrightGain`）。
`peak ≥ 1.0` 时 `w_hl = 0`，模型无法把高光余量压成 1.0；`peak ≤ 0.004` 时深阴影地板
`w_lo = smoothstep(0.004, 0.02, peak)` 防止把纯黑"编"出约 0.011–0.029 的洗白。最终
`guarded = w × den + (1-w) × src`，再 `lerp(src, guarded, strength/100)`。0.92 / 0.004 是**设计选择**
（锚定实测伪影幅度），不是实测拐点；写进 ADR 与真机观感门禁。

### 4. 分块规格与全局锚定

`RawDenoiseSpec` 只有两档：`STANDARD 448/64/384`、`LOW 256/64/192`，全部为 16 的倍数，避免模型内部
补边节点（约 6–7% 节点时间与 16–32 px 边缘差异）。末列/末行用 `origin = extent - tile` 回退，保持
tile 尺寸恒定；图像小于 tile 时单块向上取 16 倍数并用边缘复制填充。

tile 原点在**源坐标**上全局锚定（`k × step`），任何路径都不按各自的裁切/切片原点重新排布。重叠
权重与 `InpaintTileWeight` 同一不变式：双线性积，任意像素权重和为 1；末列回退产生的加宽重叠按
实际宽度算 ramp。Tier 2 切片用 `RawDenoisePlanner.planRegion` 保留全局 `k × step` 相位，只有切片
首/末 tile 被夹到区域边界（残余风险见 §6）。

### 5. 编辑器只存参数与 guarded 预览缓存

`RawDenoiseOps`（`enabled` / `strength` / `isoOverride` / `modelId`）是纯参数，schema 仍为 2，
旧文档缺字段解码为中性。**不落盘线性帧**：24 MP 线性 RGBA16F = 183 MiB，远超
`AiAssetStore.MAX_ASSET_BYTES = 64 MiB`；非破坏性本来就只需要参数。代价是每次打开重算，
由预览缓存承担：

- 键 = `(sourcePath, modelId, condIso)`；`condIso = isoOverride ?: effectiveIso`，因为 `cond` 只由它决定；
- 值 = `guarded`（strength = 100 的结果，与用户强度无关）；
- 强度变化只做一次 CPU `lerp(src, guarded, s)` 并重传纹理，不重跑推理；
- 失效：换图、关开关、`modelId` / `condIso` 改变、`release()`。

`effectiveIso` 而不是相机 ISO：`autoBrightGain` 把暗部提亮到显示白点，提亮一挡等于等效 ISO 翻倍。
`cond = clamp(min(iso, 65535)/6400, 0, 10.24)`。

### 6. 烘焙 Tier 1 / 2 / 3 与残余接缝风险

| 路径 | 时机 | 备注 |
|---|---|---|
| 预览缓存 JPEG | 线性预览写入前，`rawBakeMutex` 内 | 缩略图与进编辑器后的观感一致 |
| Tier 1 `FULL_RESIDENCY` | `decodeToLinearRgba16F` 后、`inpaint` 前 | 整幅一次，无接缝 |
| Tier 3 `HALF_SIZE` | 同上（半尺寸解码后） | 分辨率按既有 Tier 3 语义 |
| Tier 2 `NATIVE_SLICE` | `extractRgba16fSlice` 后、`inpaint` 前 | 切片 + `denoiseHaloPx = 64` |
| Tier 2 超限回落 | `uploadReducedFullFrame` 内整幅降噪一次并缓存 | 整幅帧，无接缝 |

固定顺序：`decode → RawDenoise → InpaintOverlay → downscale / Pass A–D`。修补补丁是用户明确替换的
像素，降噪在其之后会二次平滑并破坏"洞外 alpha = 0 逐像素不变"的承诺。

Tier 2 的残余风险：切片窗口截断会改变 SE 的 `GlobalAveragePool` 统计；桌面实测同内容"单独推理
vs 大图内推理"平均差 0.0042、最大 0.067。相邻 band 的全局增益差在平滑天空上可能形成 1/255 量级
低频斑块。因此真机门禁设专用接缝用例（列梯度必须低于画面自身最大梯度）；若失败，备选方案是
"整幅 native 缓冲先做一次降噪再切片"（`TD-4`，不在 v1 范围）。

### 7. 预览 OOM 只放弃预览，烘焙仍降噪

预览帧常驻 `src + guarded ≈ 45 MB`（2.8 MP）。`OutOfMemoryError` 时预览回退原源并记一条
`Timber.e`；烘焙路径独立降噪，不因预览失败而放弃。烘焙 OOM 仍按既有语义整体失败，不产生半成品。

### 8. `CopyMask` 默认不携带降噪

噪声是帧相关属性：同一场景不同 ISO 的两张需要不同强度；跨图携带还会让"粘贴一次参数"意外触发
176 块推理。`includeAiRawDenoise` 默认 `false`，需要时用户显式勾选；勾选也只搬运参数，不搬像素。
预设（`PRESET_MASK`）同样不含该轴。

## 降级矩阵

| 场景 | 行为 |
|---|---|
| 模型未安装 | 任何路径跳过推理；编辑器开关保留并显示"未安装"，烘焙/预览保持原像素 |
| JPEG 源 | 面板置灰；渲染端按 `EditorSource.isLinear` 静默 no-op，不报错不弹窗 |
| 预览 OOM | 仅预览放弃，烘焙仍降噪 |
| 烘焙 OOM | 整个 bake 失败（既有语义） |
| `strength = 0` | 恒等，不创建会话 |
| 非法 ISO | 夹到 50；上限 65535（`cond` 公式自身饱和） |
| `modelId` 未知 | `EditValidator` 清空 id 并关开关 |

## 技术债

- `TD-1` fp32 重导出（Cast 占 24.2% 未实测）；
- `TD-2` Full/Heavy 不进 v1；
- `TD-3` 直出仍整幅线性解码（无 ROI）；
- `TD-4` Tier 2 全局统计漂移；
- `TD-5` 16 px 周期频响凹陷；
- `TD-6` 上游 MIT 与托管卡片 Apache-2.0 差异；
- `TD-7` x86 与 ARM64 性能/EP 未测；
- `TD-8` 文档过期（本次已清理 ADR 0009 与 `CONTEXT.md` 的 `BatchBake`）。

## 相关

- ADR 0007（LibRaw + column-band bake）定义 Tier 1/2/3 的既有语义；
- ADR 0011/0012（MI-GAN tile 与渐进提交）提供 `withSession`、tile 权重和取消契约；
- 研究文档 `docs/research/2026-11-29-raw-denoise-treenet-baseline.md`。
