# 实验性对话与图片工具

## 外部助手调用（2026-11-13）

PocketNAI 的本机 MCP 与内置绘伴权限相互独立。前者由设置页手动开启、单独配对，默认回到 PocketNAI 确认单张任务；只在用户主动打开本次直接生成后免除逐次确认。支持 NovelAI / OpenAI 静态文生图，不开放内置会话、人格、搜索凭据或任意图库读取。RikkaHub 等客户端使用任务编号查询并取回 MCP 图片预览，不能在超时后新建重复请求。见[本机 MCP](../local-mcp-2026-11-13.md)。

## 入口与配置

- 2026-11-10：连接二级页面使用统一设置分组、图标、按压反馈与方向性过渡；提供商、模型、人设/工具、搜索和Markdown表单共用可滚动编辑面板及固定操作区。编辑退出先完成隐藏动画，再销毁草稿；关闭时取消模型发现，子面板返回保留父草稿。设计对照及设备验证见[连接设置打磨](../provider-settings-polish-2026-11-10.md)。

- 设置页“实验性对话”默认关闭。开启后，在窄屏底部栏、宽屏侧栏增加“对话”；关闭不删除记录。
- 连接配置支持 HTTPS 的 OpenAI-compatible Chat Completions。Base URL 的路径前缀原样保留，在其后追加 `/models` 或 `/chat/completions`，不猜测追加 `/v1`。
- 设置 →「连接与人格」是独立二级页面，管理提供商、人格／工具权限和联网搜索；对话菜单不再包含配置编辑入口。对话顶部仅保留按提供商分组、可搜索的快捷模型选择器。
- 每个提供商使用稳定独立 ID，分别保存名称、Base URL、加密密钥和多个模型；模型按「提供商 ID + 模型 ID」识别，同名模型可以分属不同服务。每个模型独立保存思考协议、思考开关和可选最大输出 Tokens（2026-11-27 起默认留空 `AUTO_MAX_TOKENS = -1`，不向服务端强塞 `max_tokens` / `maxOutputTokens`，直接跟随模型原生最大输出额度；手动自定义范围扩至 `1024–262144`，旧版 `v1` 目录中的默认 `16384` 自动无感升级为不限制，保留用户手动设置过的自定义值）。模型列表由用户点击获取并勾选添加，也允许手动添加／编辑；获取列表不自动保存、更不会调用聊天或生图。
- 旧单连接配置与密文在同一次提交中迁移为默认提供商，不解密再序列化，不丢失空模型、人格名字、思考设置和工具权限。迁移／持久化失败保留原值，损坏配置不得按空列表覆盖。
- 切换模型不修改人格或工具授权；添加第二个提供商不自动切换。删除当前提供商／当前模型后清空选择，不悄悄改用另一个服务。回复或图片工具执行期间禁止切换和编辑连接，当前请求使用开始时的配置快照。删除提供商必须二次确认，不删除聊天或图片历史。
- API Key 不属于 `LlmConfig`，仅在 `pocketnai_llm.xml` 中以独立 Keystore alias `pocketnai_llm_secret_key` 加密保存；该首选项在两套备份规则中排除。输入框不得使用 `rememberSaveable`，也不得回显已保存的密钥。
- LLM 独立客户端不走 NovelAI 公益代理，无自动重试、无正文日志、无自动重定向；错误只显示固定文案和 HTTP 状态。
- 已保存 Key 绑定提供商 ID 和对应 Base URL，密文按提供商与规范化地址分槽；更换地址必须填写新 Key，获取模型时也不能借用其他地址／提供商的密钥。密钥状态使用独立 revision 通知界面，避免仅替换密钥时配置相等而不刷新。阻止把当前 Key 当消息／人格发送，并移除服务端误回显到正文、思考、工具参数中的当前认证值。

设计参考：[Rikkahub 的提供商设置分层](https://github.com/rikkahub/rikkahub/blob/fe5a28f9a25fb6267065881d7738dd909ad9e51e/app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingProviderDetailPage.kt)、[按提供商分组的模型选择器](https://github.com/rikkahub/rikkahub/blob/fe5a28f9a25fb6267065881d7738dd909ad9e51e/app/src/main/java/me/rerere/rikkahub/ui/components/ai/ModelList.kt)。本项目独立实现交互与持久化，不复制其 AGPL 代码；本轮仍使用 OpenAI-compatible 协议，不新增 Claude/Gemini 原生协议或密钥轮换。

## 图片附件（2026-10-05）

- 2026-11-10：每个会话独立持久化输入文字、选区及待发附件；切换前保存，重启后恢复。历史列表支持标题搜索、重命名、置顶与删除，自定义草稿标题在首次发送后保留。移除附件或删除会话前核对全部已发历史和其他草稿的引用，不删除共享副本。图片详情的“交给绘伴调整”只复制图片及白名单参数到当前草稿并切换页面，不自动发送。
- `propose_prompt_edit`是只读建议工具：返回限定长度的提供商、正向/排除词和说明，OpenAI不接受负向词。卡片支持编辑、选择应用字段、差异预览、应用和撤销；只改当前服务的提示词，不改模型/尺寸/Seed/参考图，不调用生成。应用检查建议基于的当前内容，撤销检查服务、修订和文本，手动继续编辑后不能覆盖新词。工具参数、基准快照与草稿沿用认证值隐藏规则，见[创作流程记录](../creation-workflow-2026-11-10.md)。

- 输入框加号只负责添加图片，提供“从相册选择”“从软件画廊选择”；连接与人格在设置二级入口管理，顶部提供模型快捷切换。附件显示可预览、可移除的缩略图，每条消息最多 4 张，也支持只发图片。
- 从图库选图复制为独立聊天附件，不修改原生成图。相册走系统 Photo Picker 的 URI 授权，不申请全图库访问权限。导入按 EXIF 旋转／镜像、最长边不超过 1600，统一 JPEG 并清掉元数据；单张上限 512 KiB，原图读取上限 20 MiB。
- 私有文件路径 `files/chat-attachments/<uuid>.jpg`，`ChatEntry.attachments` 保存索引、尺寸、MIME 和可选生成参数白名单；旧附件默认无参数，无需改变 Room schema。取消／移除待发送图片只删除该附件副本；删除对话时先核对其他对话与草稿的存活引用，再删除不再使用的附件。
- 发送时才将主动添加的附件编码成 `content` 数组中的 `image_url` data URL，与 text 部分一起发至当前 LLM。base64 不写 Room、草稿或日志；未主动添加的生成图片不会发送给 LLM，附件不会自动作为 NovelAI 参考图。图片上下文原始 JPEG 总量上限 8 MiB。
- 2026-11-02：软件画廊选图优先按图片ID和路径校验后读取生成快照（NovelAI/OpenAI），没有快照再读取原PNG白名单元数据，然后才规范化JPEG。仅附提示词、模型、尺寸、步数、CFG、Seed、采样器、质量与角色等生成参数；不附原始Comment、账户、路径或参考文件。OpenAI不借用旧存储字段中的NovelAI参数，质量优先使用响应快照。当前认证值在进入草稿与历史前隐藏，字符串/角色数量限长；参数计入512KiB文本上下文预算。缩略图标记“含提示词”，预览可选“仅发送图片”；用户发送后才作为同一user消息的参考数据附带，不改变人格或工具权限。
- 模型必须支持视觉输入；供应商拒绝图片时提示检查识图能力及参数，不悄悄丢图或自动重试。参考：[Kimi 图片消息格式](https://platform.kimi.ai/docs/guide/use-kimi-vision-model)、[DeepSeek 视觉输入](https://api-docs.deepseek.com/guides/vision/)。

## 可编辑人格文件

- 默认入口是 `app/src/main/assets/chat/soul.md` 与 `tools.md`，分别管理人格／回复风格与工具使用说明。
- 手机上的自定义覆盖在私有目录 `files/chat-agent/`，通过“连接与人格”编辑，也可以使用系统文档选择器导入／导出 `.md`。单个文件上限 128 KiB。
- 每次发送时读取一份人格快照；保存后的修改在下一次发送生效。修改 Markdown 不会新增工具权限、允许任意文件访问或执行任意 API。
- 默认人格不预设内容立场（2026-10-10 起）：人物须明确成年，工具不拦截提示词题材；能否生成由 NovelAI 服务端与账号策略决定，成人内容属于用户与 NovelAI 之间的事。仅保留一条底线：工具拒绝涉及未成年人的性内容（NovelAI 服务条款同样禁止）。

## 思考与工具协议

- 2026-12-04（现代对话交互升级与双模式创作 Skill 系统）：
  - **双模式创作 Skill 系统与对话内技能建议卡**（`ChatSkills.kt`、`AgentFiles.kt`、`ChatSkillDialogs.kt`、`ChatSkillProposalCard.kt`）：默认内置 `tag-craft`（参考图反推与提示词精修）、`multi-character`（多角色互动与坐标编排）、`character-storyboard`（角色考据与连续分镜）三项官方技能，支持在「设置 → 连接与人格 → 创作技能」或聊天输入栏「技能」面板中启停、编辑、导入导出 `.md`、恢复默认及新建自定义技能（单技能上限 64 KiB，自动拦截 API Key 混入）。平时仅将一行轻量简介注入系统目录，由模型通过只读工具 `load_skill` 按需拉取全文；用户也可在当前对话一键「挂载」指定技能使全文全程生效。2026-12-10 新增卡片确认工具 `propose_skill`：模型在用户要求沉淀工作流、新建自定义技能或修改现有自定义/内置技能时可先按需 `load_skill` 审阅原正文，再通过 `propose_skill` 在对话流中生成技能建议卡；工具本身不直接写盘，用户可在卡片内展开预览、编辑名称/触发说明/Markdown 正文，一键「保存到技能库」「保存并挂载」或「撤销保存」（覆盖内置技能仍可撤销或在技能管理中随时恢复默认）。
  - **现代对话交互四件套**（`ChatModernWidgets.kt`、`ChatScreen.kt`）：
    1. **发送推顶留白**：多轮对话发送/重发时将新用户消息平滑推至视口上方并预留底部呼吸区，流式回复在留白内向下生长不抖屏，超出视口下沿时无缝接力平滑跟滚。
    2. **思考流式窥窗与连续动作时间轴**：思考阶段胶囊实时显示秒表与最新 2 行滚动思考摘录，进入正文阶段平滑收合为 `已思考 Xs`；`load_skill`、`get_generation_settings`、`web_search`、`propose_prompt_edit`、`generate_image(s)` 渲染为带连接线的连续动作节点与紧凑来源胶囊。
    3. **气泡原地变形编辑、同楼层 `< 1 / N >` 候选切换与左滑引用**：点击编辑直接在原气泡位置变形展开输入框；重试或改词重发在同一楼层派生候选版本（保留非激活分支图片与附件引用），支持 `< 1 / N >` 原地左右对比；历史消息默认收敛工具栏，支持点击展开、长按菜单及左滑气泡阻尼触发引用追问。
    4. **空对话上下文建议胶囊**：新建空对话时结合当前画板提示词与附图状态展示可点击灵感起点，点击自动挂载对应 Skill 并填入输入框（不自动触发付费请求）。
- 2026-12-04（上下文圆环、多模型思考强度与导入上下文查看/覆盖）：
  - **聊天输入栏圆环与思考胶囊**：`ChatComposer` 右侧发送键旁新增紧凑「思考强度胶囊 + 上下文圆环（`chat-context-ring`）」。无消息时圆环中心显示当前模型窗口容量（如 `1M` / `256K` / `128K`），进入对话后实时显示占用百分比与彩色进度弧（`primary` / `tertiary` / `error`）。点击打开「上下文与思考设置」面板，展示服务端实测校准（自动从 OpenAI/DeepSeek/Kimi SSE `usage` 与 Gemini 原生 `usageMetadata` 提取累计有效上下文 Tokens，不含下一轮自动剥离的历史思考长文）或本地实时估算明细（历史与工具、系统人格、待发草稿），并可直接把模型上下文窗口改为 `128K / 200K / 256K / 1M (100万) / 2M` 或任意 `4096–10000000` 自定义值。
  - **四大主流家族思考强度协议自适应**（`ThinkingEffort`: `OFF / AUTO / LOW / MEDIUM / HIGH / MAX`）：
    - **OpenAI / OpenRouter**：常规非推理模型（`gpt-4.1`、`gpt-4o` 等）自动省略思考字段防 `400`；`GPT-5.2+ / 5.4+` 支持 `xhigh`，其余映射 `low / medium / high`；OpenRouter 使用 `reasoning: {effort | enabled}`。
    - **Gemini**：原生 `/v1beta` 对 Gemini 3 / 4 发送 `thinkingConfig.thinkingLevel`（仅 Gemini 3 Flash 允许 `minimal`，Gemini 3 Pro 与 Gemini 4 关闭档位最低发 `low` 并设 `includeThoughts=false`，Gemini 4 开放 `xhigh`），对 Gemini 2.5 发送 `thinkingConfig.thinkingBudget`（自动处理 `2.5 Pro` 不可设 `0`、最低 `128` 及 `2.5 Flash` 上限 `24576` 的差异）；`/v1beta/openai` 兼容端点同步按上述模型边界映射 `reasoning_effort`。
    - **DeepSeek**：协同发送 `thinking.type`（`enabled / disabled`）与显式档位 `reasoning_effort`（`low / high / max`）。
    - **Kimi / Moonshot**：K3 系列常驻思考映射顶层 `reasoning_effort`（`low / high / max`，默认 `1M` 上下文），Kimi Coding 端点映射 `none / low / medium / high`，K2.5 / K2.6 系列使用两档 `thinking.type`（`enabled / disabled`），`k2-thinking` 等内建常驻型号与 `moonshot-v1` 等旧常规型号省略不兼容开关。
  - **模型列表拉取上下文展示与覆盖**：点击「获取模型列表」时解析接口返回的上下文容量（如 Gemini `inputTokenLimit`、OpenRouter/vLLM/LiteLLM `context_length` / `context_window` / `max_model_len` / `top_provider.context_length`），逐行标明「接口返回上下文」或「接口未返回 · 默认识别值」，支持在导入面板一键设为 `1M`（100 万）或点单个模型微调，亦可在「模型配置」与聊天圆环面板随时修改。
- DeepSeek 使用 `thinking.type`；Kimi 可切换型号使用同一字段，固有思考型号不传不兼容开关。Kimi Code / K3 使用 `reasoning_effort`。
- 不传 `temperature`，避免固定温度的思考模型拒绝请求。
- SSE 同时聚合正文、`reasoning_content`、`reasoning_details` 与分片 `tool_calls`。空的思考字段也保留，不能把“工具阶段没有思考文本”误判成未开启思考。
- 历史 assistant 消息连同思考与原始工具 ID 一起回传，tool 消息用 `tool_call_id` 与之配对。只有完整终止的回复才执行工具；截断、断流不执行半截参数。
- 提供 `get_generation_settings`、`generate_image`、`generate_images`；搜索配置有效且启用时额外提供 `web_search`。不暴露登录、令牌、文件删除、超分、参考图编码等能力。工具参数必须通过白名单与模型参数验证。

## 图片执行与数据

2026-12-12：`get_generation_settings` 返回各模型的精确参考与 Vibe 上限。单张和多张工具均支持 `precise_refs`（按图传 ref_id、kind、strength、fidelity、information_extracted）或 `vibe_refs`（ref_id、strength、information_extracted）。旧单图字段继续可用，但不能和相应数组同传。V5 精确参考强度 0–5，保真度及信息提取固定 1；V4.5 可调到 0–1。精确参考、Vibe 二选一，可另加图生图底图。

`list_lab_artists` 只读查询启用的画师；`propose_artist_lab` 仅发起当前轮有效的确认卡，独立于普通图片授权。确认后由[实验室队列](artist-lab.md)管理，回复只表示已提交，不代表全部完成。

- 2026-11-12：从消息图片进入详情时，使用该消息已生成图片的显示顺序；“对话图片记录”使用记录列表自身的顺序。打开时冻结、去重并排除本地文件已移除的图片，将 ID 列表保存在对应详情导航条目中，不能借用画廊的旧筛选快照。新增成图不在浏览途中插页，返回保留对话回看位置；不改变生成、工具预算或图片持久化。验收见[对话多图浏览修复](../chat-image-pager-2026-11-12.md)。

- 工具权限为“每次确认”“单图自动”“完全允许”，默认每次确认。旧autoGenerate=false/true分别兼容前两项，绝不自动升级为完全允许。新增可空toolPermission保存于既有加密配置文件的非秘密配置对象，不改Room schema。
- 完全允许须用户主动选择并保存；随后发送消息授权本条最多12张及可能费用，多图与费用变化/未知不再弹确认，停止、账号切换、权限改变及失败封锁仍有效。它不自动开启未配置的搜索。另两项中多图始终确认，单图自动仅授权第一张单图。应用向人格末尾及只读工具注入当前权限，不能由Markdown或模型参数自行授予。
- 2026-11-05：每条消息最多12张，计划中每项为独立单张参数，整个数组先校验，再冻结本地宏与旧随机提示词。确认卡展示数量、逐项模型/画布/提示词/报价，可查看完整参数；已知 Anlas 相加，V5 额度和未知费用单列，不伪造总价。多图按顺序执行，间隔至少1秒；每张前复核当前账号、权限与用户停止状态，非完全允许模式下费用分类/金额改变时重新确认剩余计划。使用现有 `GenerationRepository` 的账号指纹校验防止切号竞态。
- `ChatImageBatch` 每条消息独立计数，失败/超时消耗尝试预算并封锁本条消息的后续生成；取消计划也停止该消息的生图。生成完成逐张持久化图片索引；活动预览转移到工具结果时不重复保存。停止按钮可以停止尚未发送的图片，当前请求收尾后保存结果，不取消或重发已发送的请求。进程中断只补工具结果，不恢复计划。最多12次 LLM 工具轮次。
- 确认卡不再嵌套固定高度滚动区：每张是带箭头的完整可点击行，打开对应参数；整卡随消息列表滚动。数量和报价保留，滚动教学和执行说明从正文移除，规则收进ⓘ。等待确认时不再重复显示消息区的等待状态。完整参数入口不得被内层裁切。
- 角色工具支持use_coords；省略坐标默认AI安排，明确传坐标默认手动，数量按模型6/32限制。质量词、负向预设、宏与旧随机语法走统一生成仓库。
- `GenerateViewModel.generateForChat` 与首页共用 `inFlight`，复用原来的 `GenerationRepository`、Seed、图库与余额流水。对话参数独立快照，不覆盖首页草稿；不擅自附加参考图。
- 已发送的真实图片任务不可取消；停止按钮可停止LLM、等待确认或本张完成后的后续图片。
- Room schema 9 只增加 `chat_conversations`；对话保存消息、思考、工具关系与图片索引，原图片表保持不变。删除对话只删对话；从图库删图后对话显示图片已移除。
- 进程重启只补齐中断工具的结果，不重新执行生成。用户需要发送新消息才能发起下一次操作。
- `ChatViewModel`由`AppContainer`持有，页面退出/Activity重建不会清除进行中的回复或工具计划。用户发送消息时先启动共用前台任务保护，再调用LLM；由LLM稍后触发的图片工具沿用该保护，避免退后台后才启动服务受到限制。等待用户确认图片时保留任务通知但释放CPU唤醒锁，确认后再获取；最后一个任务完成/停止时关闭通知与服务。系统强制结束进程后不恢复执行，详见[后台生成记录](../background-generation-2026-11-11.md)。

## 搜索服务（2026-11-05）

- “连接与人格 → 联网搜索”选择 DeepSeek 或 Tavily，独立于聊天模型。默认关闭；搜索 Key 使用既有 `SecretBox` 加密后存于已排除备份的 `pocketnai_llm`，与聊天 Key 分槽、绑定 Base URL，更换服务/地址须填写对应 Key；不回显，不用 rememberSaveable，不自动借用聊天密钥。
- Tavily：POST `<base>/search`，Bearer，`query`、basic、max_results=5，关闭 auto_parameters/answer/raw_content/images。DeepSeek：默认 `https://api.deepseek.com/v1` 后追加 `tools/search`；官方根地址也兼容，传 `query`、count=5、need_content=false。不上传原问题、历史、附件、位置；检索词最多128 Unicode字符。模型不能改请求端点或传任意参数。
- 用户开启后，每条消息最多6个不同检索词，失败后该消息停止搜索，无自动重试/重定向/正文日志；客户端不走NovelAI代理。响应最多512KiB、5条来源，每条标题200字符、摘要2000字符，URL只允许无内嵌凭据的http/https。DeepSeek读summary（回落snippet），Tavily读content；认证值进入展示/上下文/历史前清理。
- 来源标题、URL、摘要作为tool数据回传，并在聊天显示可点击来源；只在用户点链接时打开外部页面，不下载图像、不自动附成参考图。系统说明和结果中标记网页为参考资料，不能授予生成权限。搜索改善角色资料检索，不保证模型识别或跨图角色一致性。
- 协议依据：[DeepSeek Search](https://api-docs.deepseek.com/guides/search/)、[Tavily Search](https://docs.tavily.com/documentation/api-reference/endpoint/search)。按搜索服务规则收费；不把提供商当前价格硬编码为应用保证。

## 长文与动画

- 正文超过 2000 字才默认折叠，不根据空行／列表行数判断。长文预览最多 1800 字，优先在 1200–1800 字之间的完整段落末尾停止；普通回复不截成 8 行。思考过程默认折叠。流式长文也保留开头预览，提供“查看已收到内容”的阅读快照；完成后通过“查看全文”打开阅读器。折叠、显示投影和阅读分页不改变原始正文、思考或复制内容。
- Markdown 使用 Apache-2.0 的 `mikepenz/multiplatform-markdown-renderer-m3:0.33.0` 原生 Compose 渲染。段落解析在后台完成，已完成段落保留稳定槽位；变化中的末段串行合并解析，解析期间沿用上次结果，不按每帧取消重启。最多缓存24份已完成段落和1份最新末段，进入对话仅预热最近4条的有界预览，只在进程内存中保存。流式显示暂时隐藏未闭合的行内加粗／代码标记，结束后提交原文。阅读器懒加载分页，长代码块分页补齐语言与围栏上下文；超长表格等跨页结构不保证与整篇一次排版完全相同。不自动加载远程 Markdown 图片，链接仅在用户点击时打开 http/https。
- 网络流全部聚合，约每120ms提交显示快照；正文按积压量和帧间隔逐帧分批显示，不再叠加固定延迟，避免切断代理对、组合符和常见ZWJ emoji。页面不产生帧时暂停显示推进，原始流继续接收。流式状态只由当前回复的懒加载条目订阅，顶部、输入区与历史列表不随每个正文片段重新订阅；消息列表使用稳定key与contentType，流式和最终回复沿用同一个消息ID，在同一次状态更新中交接，磁盘保存放在其后。
- 列表按实际布局位移跟随，不为每个片段重启动画；用户拖动回看立即暂停，拖动/惯性结束且确实到底才恢复。最近24个会话保留独立回看位置，这个上限仅限界面书签，不截断历史。悬浮“回到最新”不改变输入区尺寸。生成图片阶段使用同一变形光核。
- 停止、断流或错误仍提交最后已收到的显示快照，并保存正文／思考和中断说明；中断条目移除所有工具调用，不把半截参数作为后续可执行工具。完整终止校验、图片工具预算和零自动重试保持有效。
- `ChatComposer` 使用原生 `BasicTextField`，保留 `TextFieldValue` 的选区和组合输入；输入区最多6行，附件与发送／停止放在下方工具行。发送后主动收起输入法（2026-10-10 用户要求，首页生成按钮同理），停止按钮不动键盘。设备具有系统语音识别Activity时才显示语音按钮，识别结果插入当前选区；未提供服务时不显示，不新增应用录音权限。
- 聊天键盘避让由页面框架统一负责：底栏始终保留布局高度，内容先消费底栏边距，再只补足 IME 的剩余高度，总避让量为两者的较大值；底栏按键盘实际高度裁切绘制。不能按 `isImeVisible` 移除/重建底栏，否则收起键盘时输入框会先下沉再被顶起。编辑器继续使用 `TextFieldValue` 保留光标、选区和中文组合输入。
- 聊天头部与整个输入区域（含圆角外侧空隙）通过 `ChatPageLayout` 注册为共享图片动画的前景。消息列表保持裁切，返回详情时图片位于输入区下层；不能只给圆角输入框提层，留下周围空隙。“回到最新”是消息区右下角的40dp圆形悬浮箭头，独立注册共享动画前景，出现／消失不占额外行、不改变列表或输入框高度，保留无障碍描述。
- 跟随滚动监听实际列表布局，由单一协程顺序执行，不轮询、不按 token 重启动画；用户拖动回看后暂停跟随，点击悬浮箭头恢复。状态提示使用实际阶段文字与三点透明度动画，不虚构服务端百分比。页面淡入160ms、淡出100ms，悬浮箭头淡入140ms、淡出100ms并轻微缩放。
- 历史 JSON 解析与保存走后台 IO，同一订阅缓存未变更的对话，避免保存一条消息后重复解析全部历史。2026-11-27 起会话摘要仍留 Room（零 schema 变更），完整消息体落盘至 `files/chat-conversations/<id>.json`（`AtomicFile`，单会话上限 64 MiB），彻底绕开 SQLite `CursorWindow` 单行 1.5 MiB 限制并自动兼容旧库内嵌 JSON；出站请求对 DeepSeek/OpenAI 等已完成旧轮次剥离冗余长文 `reasoning_content`，但对 Google Gemini（原生 `/v1beta` 与 `/v1beta/openai`）全程保留每轮 `thought_signature`（无签名旧工具调用切至 Gemini 3/4 时自动为首项补 `skip_thought_signature_validator`），对开启思考的 Kimi 全程保留 `tool_calls` 助手消息的原始 `reasoning_content`（缺失时自动补非空占位）；中断无正文的旧助手条目自动补齐占位正文防空消息 `400`。裁剪后的文本传输预算放宽至 16 MiB，图片识图预算按最新优先提升至 20 MiB，单条消息连续工具轮次提升至 24 轮。
- 2026-10-10 扩展既有聊天设备测试，涵盖原生Markdown、长文流式回放、悬浮箭头不挤动布局、图片返回遮挡及真实测试IME组合输入；未增加测试方法。历史长文/帧率测试记录保留在下方，不代表当前渲染方案的性能。
- 0.1.11 MuMu 验收：20 条消息、295034 字，最长 66892 字；真实滑动采样历史 273 帧、全文 737 帧，P95 分别 3.88 ms、2.11 ms，超过 32 ms 为 0。`ChatStreamingLayoutTest` 对生产气泡进行 40 次本地增量更新，正文从 5 万增至 10 万字，40 帧 P95 为 3.24 ms，超过 32 ms 为 0。该结果只代表此次模拟器环境，不是所有手机的性能保证；本地排版测试不替代真实服务验收。

## 验证记录

- 2026-10-10 对话界面重做：32项JVM与18项设备测试全绿，仍为50项。新增行为扩展已有测试，HTTP使用本机MockWebServer验证截断流保留末段但不执行工具。优化包使用原签名覆盖安装，已有聊天中截图确认悬浮箭头与正文、输入区的实际位置；本轮未发送真实LLM消息或生图。语音入口仅完成可用性判断与构建检查，MuMu没有系统识别服务，未验收真实语音转写。
- 选型核对：Stream AI仓库当前根[许可证](https://github.com/GetStream/stream-chat-android-ai/blob/develop/LICENSE)带有客户与使用限制，不按MIT引入。采用的Markdown库[许可证为Apache-2.0](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/develop/LICENSE)，[0.33.0的MarkdownState](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/v0.33.0/multiplatform-markdown-renderer/src/commonMain/kotlin/com/mikepenz/markdown/model/MarkdownState.kt)支持后台解析；项目未升级Kotlin、AGP或compileSdk配置。该版本不是完整的增量语法树引擎，当前优化来自应用侧段落稳定性与显示节流。
- 纯协议、分段重组、参数验证使用 JVM 测试；数据库升级用 `MigrationTest.migrate8To9AddsChatAndKeepsImageHistory`。
- 自动化测试不联网。真实联调仅在当前会话获得用户明确授权后进行，使用临时凭据并在结束后清理和恢复原配置；旧 `LiveChatAcceptanceTest` 入口已删除。
- 本次用户已明确授权使用提供的限额 LLM Key 进行普通聊天，以及模拟器已登录账号的 V4.5 单张 SFW 生图验收。授权不扩展到 NSFW 测试、其他付费工具或未来自动运行。
- 真实生图验收使用单次 marker 防止重复发出请求；出现不确定结果先读回图库／记录，不清 marker 后自动重发。
- 本次真实服务结果：DeepSeek `deepseek-flash` 与 Kimi Code `kimi-for-coding` 普通聊天、思考返回、只读工具与思考回传均通过；V4.5 Curated 一张 832×1216 的 SFW 图片完成真实生成，在聊天、图片时钟入口与原图库中读回。临时凭据删除并恢复原配置。后续长文优化未重复生图。
- 0.1.12 附件验证使用已有 SFW 图、相册 URI、真实私有文件与内存 Room，完成附件发送和重读；HTTP 格式／拒绝路径由本机 MockWebServer 验证，不声称本轮已进行真实服务识图联调。`ChatComposerInteractionTest` 的辅助 IME 仅在测试 APK 中，用真实 Android IME 窗口与 InputConnection 验证避让和中文组合输入，结束后恢复原输入法；不会进入发布包。
- 0.1.12（2026-10-05）：629 项 JVM 测试与 10 项设备测试通过，包含附件持久化、中文组合输入／光标／换行／删除、实际 IME 高度、软件图库选图／移除、短列表不折叠、长文／流式排版与生成链路回归。扩大预览后的最终样本为历史 270 帧 P95 4.07 ms、全文 734 帧 P95 2.16 ms、增量排版 40 帧 P95 3.41 ms，超过 32 ms 均为 0；边界同上。

官方协议参考：[DeepSeek 思考与工具回传](https://api-docs.deepseek.com/guides/thinking_mode/)、[Kimi 思考模型](https://platform.kimi.ai/docs/guide/use-thinking-models)、[Kimi Code 模型配置](https://www.kimi.com/code/docs/en/kimi-code/models.html)、[OpenAI Function Calling](https://developers.openai.com/api/docs/guides/function-calling)。以当前服务实际返回为准。
