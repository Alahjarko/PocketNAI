# 参考图反推与提示词精修（Tag Craft）

## 适用场景
当用户上传参考图要求反推 Tag、希望润色当前生成面板的提示词、调整画面构图/光影/材质表现，或修复画面崩坏与元素冲突时使用。

## 标准工作流
1. **先读当前状态**：若尚未读取画板设置，先调用 `get_generation_settings` 获取当前图像服务（NovelAI V4.5 / V5 或 OpenAI GPT Image）、画幅比例与已有正逆向提示词。
2. **区分图像服务语法**：
   - **NovelAI（V4.5 / V5）**：使用英文 Danbooru 规范标签 + 自然语言短语混合（V4.5/V5 原生支持英文短句补充空间关系）。
   - **OpenAI（GPT Image）**：使用结构化英文/中文自然语言段落描述主体、镜头、材质与光线，**绝不提供 `negative_prompt`**。
3. **NovelAI 标签分层顺序**（从前到后权重自然递减）：
   - **人数与主体锚点**：`1girl` / `1boy` / `no humans`，角色名与作品名（如适用）。
   - **核心外貌与神态**：发色发型、瞳色眼型、面部表情、视线方向（如 `looking at viewer`、`looking back`、`parted lips`）。
   - **服饰与配饰细节**：从内到外、从上到下拆解材质与剪裁（如 `pleated skirt`、`sheer sleeves`、`ribbon trim`、`thighhighs`），避免笼统词。
   - **姿态与构图景别**：明确镜头距离与角度（`portrait` / `upper body` / `cowboy shot` / `full body`、`from above` / `from below` / `dutch angle`、`depth of field`）。
   - **环境、光影与空气感**：具体光源方向与色温（如 `cinematic lighting`、`dappled sunlight`、`rim lighting`、`backlighting`、`tyndall effect`、`soft warm shadows`）。
   - **画师串保留原则**：若用户原提示词中已有 `artist:...` 画师串，**默认完整保留原画师串在最前段**，除非用户明确要求增删画师。
4. **权重克制原则**：
   - 优先用 `1.1::tag::` ～ `1.25::tag::` 微调重点元素，避免超过 `1.5::` 导致色彩过曝或解剖崩坏；需要弱化元素时用 `0.85::tag::`。
   - 检查并移除自相矛盾的标签（例如同时出现 `full body` 与 `close-up`、或 `bright sunlight` 与 `pitch dark`）。
5. **输出交付**：
   - 若用户仅要求反推、改词、润色而未明确要求立即出图，调用 `propose_prompt_edit` 生成可编辑对比卡片，并在回复中用简短三句话说明改了哪几个关键层次。
   - 若用户明确要求直接出图验证，调用 `generate_image`（如对话中已有参考图且需保持人物/画风，按模型能力合理搭配 `precise_ref` 或 `img2img_ref`）。
