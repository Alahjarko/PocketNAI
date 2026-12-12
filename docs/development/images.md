# 图片、参考条件与元数据

本文件是 [根开发约定](../../AGENTS.md) 的专题补充。修改相关功能前必须阅读；跨模块改动需同时阅读索引指向的其他专题。历史实测记录保留其日期，不构成自动发起真实生成、登录或付费调用的授权。

## GIF 与 SVG 输出（2026-11-06）

- OpenAI 返回的 GIF/SVG 保留原字节、扩展名、尺寸与哈希，不用 `Bitmap.compress` 落盘。GIF 制作由独立实验开关控制，关闭不影响已有动图查看。详情和全屏播放当前可见GIF；画廊保持原比例和静态首帧，右下角使用小型GIF下标，避免整屏同时播放。
- GIF静态、播放和SFW模糊请求使用独立缓存键；遮罩始终取小尺寸静态首帧。页面离开、应用后台、详情图片移出可视区或进入全屏时停止下层动画，恢复后可重新播放。不应给所有静态卡片添加动画状态监听。
- 静态首帧使用独立的 `GifFirstFrameDecoder`，Android 9及以上走 `ImageDecoder.decodeBitmap`，在解码前指定目标大小，最多同时解码两张。Android 8仅绘制Movie的零时刻，输出静态位图。不能仅以几十像素的合成GIF验证兼容性；设备测试包含实际返回的512px、带较大C2PA扩展的GIF。
- SVG仅接受有界的静态矢量文档，拒绝DTD、实体、脚本、事件属性、外部引用、嵌入图片和动态元素。预览使用AndroidSVG/Coil静态渲染，不使用WebView；原SVG通过安全检查后原样保存和分享。SVG无“继续编辑/重绘”入口；GIF的“编辑首帧”只转换静态首帧为参考图。
- 分享按实际文件提供PNG/JPEG/WebP/GIF/SVG MIME，多格式批量分享使用 `image/*`。GIF导出到Pictures，SVG导出到Downloads/PocketNAI并明确显示保存位置；均为复制，历史原件保持不变。
- 依赖固定为与既有Coil相同的2.7.0，新增coil-gif与coil-svg。依据：[Coil GIF](https://coil-kt.github.io/coil/gifs/)、[2.7 GIF解码实现](https://github.com/coil-kt/coil/blob/2.7.0/coil-gif/src/main/java/coil/decode/ImageDecoderDecoder.kt)、[2.7 SVG解码实现](https://github.com/coil-kt/coil/blob/2.7.0/coil-svg/src/main/java/coil/decode/SvgDecoder.kt)。设备测试扩展原OpenAI集成项目，覆盖原字节保留、静态/动画解码、遮罩不播放、SVG安全拒绝、导出MIME和字节一致，未增加测试项目数。

## 参考图的请求形态

- 图生图：`action` 换成 `img2img`，`parameters.image` + `parameters.strength`。
- Precise Reference：发 `director_reference_*` **五个数组**，作为附加条件独立于生成模式。无底图时 `action=generate`；与图生图合用时为 `img2img`；V4.5 与局部重绘合用时为 `infill`（仍用专用 inpainting 模型），而 V5 的 `charRefInpainting=false`，重绘时自动停用精确参考且不收附加费。
  数组按下标一一对应，**任何一项缺失都不能跳过**（必须补默认值），
  否则"这个角色的强度"会落到"那个角色"上，而服务端不报错。
- Precise 的 `secondaryStrength` 在界面、草稿和历史中保存 **Fidelity 原值**；V4.5 请求构造时转换为 `1 − Fidelity`（默认 Fidelity 1 对应线上 `secondary_strength` 0），V5 官网不开放 Fidelity/Information Extracted 滑块并固定提交 `secondary_strength=0.0`、`information_extracted=1.0`。Strength 区间在 V4.5 为 `0–1`、V5 为 `0–5`（默认均为 `1.0`）。五个数组保持同序，描述为 `caption` + `legacy_uc: false`。
- Precise 新导入默认取「角色与画风」（`character&style`），保留已有明确的取用类型；V5 额外支持独立服装参考（`costume`）以及「保持同款服装」联动开关（`character` ↔ `character_mainoutfit`、`character&style_anyoutfit` ↔ `character&style`）。切回 V4.5 时，`costume` 保留在草稿并自动跳过，两个同款服装变体自动归一化为 `character` / `character&style`。
- 导入时统一保存未补黑边的归一化原比例 PNG，提交时再按当前模型分支处理：V4.5 从 `1024×1536`、`1536×1024`、`1472×1472` 中按长宽比绝对差最小选择并用 `ImageTransform.DirectorCanvas` 等比缩放居中补黑边；V5 按对数宽高比匹配官方 97 个分桶之一，用 `ImageTransform.DirectorBucket` 等比覆盖缩放并居中裁切，绝不把 V4.5 的黑边带进 V5。2026-10-11 与 2026-11-25 官网源码核对见 [Precise Reference 核对记录](../precise-reference-audit-2026-10-11.md) 与 [V5 精确参考与服装参考记录](../v5-precise-reference-2026-11-25.md)。
- Vibe Transfer：`action` 也保持 `generate`，发 `reference_*_multiple` **三个数组**，
  内容是 `encode-vibe` 的产物 base64（实测服务端收编码产物，不收原图）。
  编码缓存在 `files/vibes/<hash>.vibe`，键含模型 + 图片 sha256 + Information Extracted。
- **Vibe 与 Precise Reference 不能同时发**：服务端会拒绝
  （`cannot mix reference and director_reference at the same time`）。界面必须互斥。
  图生图可分别与 Vibe 或 Precise 同时发。添加 Precise 不清底图/蒙版，添加底图不清 Precise；换底图仍须作废旧蒙版。模式按重绘、图生图、单独 Precise、文生图判定。
  Precise 附加费按当前模型实际启用的 DIRECTOR 数量计算，不依赖模式是否为 PRECISE_REFERENCE。

## 局部重绘（Inpaint）

**一句话：功能已完成并真机验证通过（2026-09-14 晚），四个模型全部开放。**
请求形态已与官方网页前端对齐且被服务端接受，别再重新设计。

**请求形态（已实测验证，技术决策记录第十七、十八节）**

- `action` 用 `infill`；**`model` 必须换成专用的 `-inpainting` 模型 ID**
  （`ImageModel.inpaintingApiModelId`，例如 `nai-diffusion-4-5-curated` →
  `nai-diffusion-4-5-curated-inpainting`）。用常规模型 ID 发 infill 必然 400
  （`doesn't support action infill`）—— 历史上的拒绝全是这个原因。
  映射含一条反直觉项：V5 Curated 回落到 `nai-diffusion-4-5-curated-inpainting`
  （`5-curated-inpainting` 服务端不存在，suggest-tags 实测 400）。
- 底图放 `parameters.image`、蒙版放 `parameters.mask`；重绘路径还按官方恒发
  `add_original_image=false`、`sm=false`、`sm_dyn=false`、`extra_noise_seed=seed-1`。
- 重绘强度默认 **1.0**（官方滑块初值，计价乘数也读它）：等于 1 时**不发**嵌套
  `img2img` 对象；不等于 1 时发 `img2img={strength, color_correct: true}`。
- 蒙版与底图**同尺寸**、**硬边（关抗锯齿）**、二值语义，约定 `PAINTED_IS_WHITE`
  （白=重画、黑=保留、不透明 PNG）—— **已实测确认**：蒙版涂 3.91%，出图蒙版内
  98.9% 重画、蒙版外仅 0.74% 变动。翻转点在 `MaskConvention`。
- 编辑器蒙版属于原图坐标；提交时用 `MaskCover` 与底图共用居中裁切，再按生成画布的 **8×8 网格**最近邻缩小再放回，保持二值；这与 2026-10-10 官网提交管线的精度一致。网格对齐不是消除成图边缘异常的保证。
- **服务器返回图还需与原图融合，再裁切和落盘**（`InpaintCompositor` / `OutputImageProcessor`）。官网用低分辨率蒙版扩张 4 格，放大 8 倍，再做半径 20px、两轮方框模糊，作为本地混合 alpha。App 使用当次请求已经编码的底图与蒙版，ZIP/SSE 最终图共用处理；柔化蒙版不提交给 API，也不改变用户的笔刷扩张参数。
- 原图远离混合边缘的区域保持原像素；白名单里的 NovelAI 文本元数据保留，合成/裁切后重算尺寸、体积与哈希。合成失败保留服务器产物并通过 `ItemError` 提示，不能丢图或重发请求。来源与验证见[重绘边缘核对记录](../inpaint-edge-audit-2026-10-10.md)。
- 扩张用"笔刷半径加 N"实现（Minkowski 和），**不要**改成对位图做形态学卷积 ——
  那样会毁掉实时预览。橡皮不参与扩张。
- 蒙版编辑预览（2026-10-11）：缓存已完成笔画的路径，在同一绘制帧中合成已完成笔画和当前笔画，最后统一透明叠加；橡皮只清除独立墨迹层。不得在 `LaunchedEffect` 中修改同一 Bitmap 后依赖下一次触摸刷新。实时与已提交笔画统一使用原图坐标，再整体缩放，避免松手后笔宽变化。
- 2026-11-16：`MaskGeometry.zoomedFit` / `clampPan` 支持 `1x–5x` 双指捏合缩放与有界平移（第二指在触控容差内落下时自动取消未移动的单指落点，避免误触墨点）；离屏 `saveLayer` 必须与视口求交集以防高倍缩放分配超大纹理；拖动笔刷或扩张滑块时在画布中心显示等比例实时预览圈。见[人机交互与动效留痕](../hci-motion-polish-2026-11-16.md)。
- 空蒙版提示隐藏时保留原布局高度，不能因首笔完成、撤销或清空改变画布尺寸并重新 Fit 底图。
- 重绘支持附加 Precise Reference（2026-10-11 官方文档与前端源码核对）；Vibe 的重绘限制保持不变。换底图必须作废旧蒙版，
  **移除底图同理**（`onRemoveReference` 连坐清蒙版）。蒙版与底图必须同时在场：
  缺底图的残留蒙版曾经漏过校验，发出"常规模型 ID + infill"的自相矛盾请求被
  服务端 400（技术决策记录 §18.5）。校验侧有 `MissingInpaintBase` 兜底，
  构造侧 action 与 model 共用同一个"载荷是否齐备"的判定，不许再脱钩。
- 计费：Opus 免费单张对重绘同样生效（已实测：余额 400 → 400），
  计算器按官方规则（强度乘数 = 重绘强度）即可，无附加费。

**历史教训：三条死路（别再试）**

| 试过的路径 | 结果 |
|---|---|
| `infill` + 常规模型 ID（Curated 与 Full 都试过） | `HTTP 400 Model ... doesn't support action infill` —— 模型 ID 错了，不是功能没了 |
| `img2img` + 蒙版 | **请求成功、出图，但蒙版被完全忽略**（定量证据：蒙版覆盖 3.55%，输出却变了 52.6%、96.7% 的变化在蒙版外） |
| 无鉴权探测 action 是否开放 | 401 先于模型校验，学不到东西 |

第三条尤其危险：`img2img` 会把蒙版字段当空气，用户会得到"整张图被重画"的结果 ——
比没有按钮更糟，因为它看起来是成功的。

**不要做的事**

- 不要绕过 `ImageModel.inpaintingApiModelId` 给 `infill` 发常规模型 ID；
- 不要把 `img2img` + 蒙版当作重绘的"降级路径"（蒙版会被静默忽略）；
- 不要删除编辑器与蒙版渲染的代码。

## 自定义分辨率

- 预设档位为 Normal / Large / Wallpaper。Wallpaper按官方公开前端提供竖1088×1920、横1920×1088，不提供方图；切入时优先保留方向，原为方图时回落竖图。它是原生请求画布，不附加裁切；仍由原面积计费规则报价。来源及验证见[尺寸控件记录](../resolution-controls-2026-11-02.md)。

- **一个尺寸不能承担三种含义**：`params.size` 是**提交给 NovelAI 的画布**（64 对齐，
  请求、计费、底图预处理都用它），`params.outputSize` 是**用户要的最终尺寸**
  （可空；非空才裁切）。`CustomResolution`（编辑器状态）只决定输入框显示什么。
  写入 `params` 的唯一入口是 `GenerateViewModel.applyCustomResolution`，不要在别处改尺寸。
- **对齐方向**：精确模式用**向上**取整（`ceilToStep`），不是官方的"取最近" ——
  用户要 `1050×1050` 时最近值 `1024` 比目标还小，根本没法裁。官方的"取最近"只在
  仿官方模式（不裁切）里用。
- **裁切规则只定义一处**：`ResolutionPlanner.centeredCrop`。居中，奇数差值多给右下 1 px。
  规划器与落盘后处理都调它 —— 两处各写一遍迟早会不一致。
- **裁切必须在落盘之前**（`OutputImageProcessor`，在 `commitImages` 之前）：
  历史文件、数据库宽高、缩略图、相册导出都以落盘那一刻为准。
- **不裁切时一个字节都不动**：预设尺寸的历史不受影响，SHA-256 与体积保持原样。
- **裁切后必须写回 NovelAI 元数据**：`Bitmap.compress(PNG)` 会丢掉 `tEXt`，不写回去
  会让元数据导入在"裁过一次"之后静默失效。写回走白名单（见 `PocketNaiOutputMetadata`），
  另加一条 `pocketnai_output=output=..;generation=..;crop=x,y`；
  **绝不篡改 NovelAI 的 `Comment` 里的尺寸**（那是生成画布，改掉同 Seed 就复现不出来）。
- **尺寸约束分两套**：官方（步长 64、面积 3,145,728）与本地护栏（边长 256–2048）。
  注释里必须写清哪条是谁的，不要把本地限制说成 NovelAI 的限制。
- 元数据导入遇到"不在预设但合法"的尺寸时**按自定义尺寸接住**，不要悄悄取整。
- **Custom 是分辨率下拉里的一项**（`Normal` / `Large` / `Wallpaper` / `Custom`），不是旁边的独立按钮 ——
  官方也是这么放的。独立 chip 试过：它在一行里会被挤成没有文字的空药丸。
  选中 Custom 时横竖方按钮要整体禁用（方向由宽高决定）。
  用文件内的 `ResolutionSizeOption` 表达"档位 / 自定义"，**不要给 `ResolutionTier` 加 `CUSTOM`**。

## 图片元数据导入（选图时读参数）

- **必须在图片归一化之前读原始文件**：`ReferenceImageProcessor` 会解码再重新编码 PNG，
  `tEXt` 文本块在那一步全丢。正确顺序是 `onReferencePicked` 里先
  `metadataInspector.inspect(source)` 再 `referenceImporter.import(source)`；
  反过来功能会**静默失效**（不报错，永远没有元数据）。
- 用途在归一化前分开（2026-10-01）：读到参数先展示选择；确认读参数不挂图生图参考，
  只有明确选择“仅作参考图”才执行图片归一化。取消对话框不挂图、不改参数，不自动生成。
- 只有 `Software` 含 `NovelAI` 才算元数据（与官方一致）。`Comment` 解析失败不算致命：
  仍给出"这是 NovelAI 图"，只是没有参数。
- **字段白名单**，只取我们认识的：`prompt/uc/width/height/steps/scale/cfg_rescale/
  sampler/noise_schedule/seed`。不认识的值留空 + 逐项说明，**绝不反射进请求**。
- 模型靠 `Source` 的哈希查表（`NovelAiModelHashes`，已用本机数据验证）——
  `Source` 的可读名字分不出 Curated/Full。2026-12-12 用用户原图和公开前端交叉确认：V5 Full High 新增 `81E2A1BD`，Curated 为 `AD5A716B` / `DB276663`。缺少 Source 时尝试 Comment 中的 model_name + model_hash；未知 V5 哈希保持当前模型并提示，不根据步数或有无参考猜测。
- **尺寸不是内置预设时不改成"最接近的"**：尺寸一变，同 Seed 也复现不出原图。
- **质量标签去重**：先验证并还原自动文字段，再只识别基础块的完整模型后缀（兼容旧App后缀），保留官方随机块、后续角色块和手写Text。不匹配就保留原文并设None。
- 负向 `tag_hint_uc_preset` 有效且完整前缀匹配时恢复预设与用户自定义部分；未知负向文本完整保留并设None，不能再叠加默认Heavy。
- **导入后模板与提交值必须一致**：编辑器绑定的是 `promptTemplate`，
  而质量标签是在提交时追加到 `params.prompt` 的。只改一个会让标签翻倍。
- **Characters 随提示词一起导入**（2026-09-19）：解析 `v4_prompt` / `v4_negative_prompt`
  的 `char_captions`，按 `CharacterPrompt` 落成"正/负向词 + 二维坐标"。
  三条纪律：超出 `CharacterPrompt.limitFor(model)`（V4.5为6，V5为32）的部分**截断并进 notes**；
  V5有效 x/y 原样保留；V4.5提交时沿用官方5×5网格；读取 `use_coords` 保留自动/手动布局；越界坐标限制到 0–1 必须进 notes。
  角色词**绝不拼进基础提示词**冒充导入。导入是**整组替换**当前角色，
  不是与草稿里的角色合并（混在一起会得到谁也没画过的组合）。
- 导入**不自动生成**（同 Seed 同参数很容易再产出一张几乎一样的图，而那要花 Anlas）。
- 元数据是外部输入：读取有限额（单块 1 MiB、解压 1 MiB、总量 2 MiB），
  且**不把 `Comment` 原文写进日志**（AGENTS.md 的安全约束）。
- PNG 文本编码（2026-10-02）：`tEXt` / `zTXt` 先严格验证 UTF-8 以兼容已有图片，失败后按
  PNG 规范回退 Latin-1；`iTXt` 仅接受 UTF-8。不要用宽容解码把 Latin-1 的 `0xA0` 空格变成 `�`，
  也不要把已存在的 `�` 一律替换为空格。构造样本已覆盖此路径，用户截图的原始来源仍待原图确认。

## 流式中间预览（技术决策记录 §24）

- **2026-11-04 已按用户要求停用**：设置入口移除，生产 `AppContainer` 固定 `streamingEnabled = { false }`，旧安装保存的启用值也不能发起流式生成。以下为保留的协议与历史记录；不再提供重新开启入口。普通生成仍只发送一次，不以流式失败回退的方式调用。

- **默认关闭**（2026-09-16 用户真机实测后决定）：功能已验证可用，但拿到的是服务端
  **原始采样帧**，观感与官方网页版（用 MessagePack 流 + 对中间图做过平滑）差距明显，
  且生成只要几秒时画面一闪而过。`SettingsStore` 的默认值因此是 `false`
  （设置页标注"实验性"）——**没有明确理由不要改回 `true`**；
- **协议已实测**（2026-09-16，免费组合）：`POST /ai/generate-image-stream`，
  请求体与普通生成相同并显式声明 `parameters.stream = "sse"`；SSE 的 `event:` 字段
  区分 `intermediate` / `final`，负载 JSON 键为 `event_type, gen_id, image, samp_ix, sigma, step_ix`
  （final 帧没有 sigma / step_ix）；
- **中间图是 JPEG、final 才是 PNG**：预览解码必须宽容（PNG / JPEG / WebP / GIF 魔数 +
  剥掉 `data:image/...;base64,` 前缀）。**不要改回只认 PNG** —— 中间图会被逐帧丢弃，
  而 final 正常、生成照样成功，看起来像"功能没坏"，只有真机能发现；
- 进度：服务端只给 `step_ix`（**不给总步数**），百分比用本次请求的 steps 自己算；
- 预览写 `cache/previews/<generationId>/0001.png`（同序号覆盖），生成收尾与启动清理时删除；
  **预览不进入 files 目录、不参与历史清理的存活集合**；
- 流式失败**不自动降级**到普通 ZIP（规划书 §6.3："不自动发起第二次生成"），只失败并计数；
  连续 3 次自动关闭流式预览（`SettingsStore.recordStreamingFailure`），用户可在设置页重开；
- DEBUG 诊断日志（tag `PocketNaiStream`）**只允许记结构**：事件名、data 长度、
  JSON 顶层键名、图片 magic —— 不得添加任何字段值。

## 模型切换后的参考图（2026-10-10，2026-11-25 更新）

- `UiState.allReferences` 是保留的编辑素材，草稿持久化与文件存活集合使用它；`activeReferences` 仅包含当前模型与生成模式实际支持的条件，请求与报价使用它。
- Vibe 切到 V5、V5 的独立服装参考（`costume`）切回 V4.5、以及在 V5 进入局部重绘时的 Precise 参考均保留图片和数值，不进入请求、不编码 Vibe、不计附加费，切回支持的模型或移除蒙版后自动恢复。
