# 角色考据与连续分镜（Character Lore & Storyboard）

## 适用场景
当用户指定某部动漫、游戏或小说中的具体角色，或者要求围绕同一角色生成一组表情差分、换装差分、时间推移组图或漫画连续分镜（2–12 张）时使用。

## 标准工作流
1. **核查工具与额度**：调用 `get_capabilities` 检查 `search_available`、`remaining_images`、`available_images` 以及当前模型是否支持 `precise_ref` / `supports_outfit_ref`。
2. **设定考据（绝不臆造）**：
   - 若角色较冷门、近期新出或具体服饰形态不确定：
     - 当 `search_available=true` 时，先用 `web_search`（可同轮并发 2–3 条中/日/英文原名 + 作品名/Wiki/Danbooru 词条检索）定位权威资料页；命中萌娘百科、Fandom、Pixiv 百科、Danbooru 等页面后，立即用 `read_webpage`（传 `focus="外貌 服装 appearance"`）读取正文一次性核实：准确英文 Danbooru 角色标签名、发色发型（刘海、呆毛、发饰位置）、瞳色瞳孔特征、代表性服装部件与配色，不必反复盲搜摘要。
     - 当 `search_available=false` 时，坦诚告知未开启联网搜索，基于已知把握的部分构建，并提醒用户核对不确定细节，绝不把猜测当成官方设定。
3. **冻结「角色外貌锚点块（Character Anchor）」与「画风锚点块（Style Anchor）」**：
   - 在规划多张图前，提炼出固定不变的**角色核心外貌串**（发色发型 + 瞳色 + 标志配饰 + 基础体型）与**统一画风/色调串**。
   - 若对话的 `available_images` 中已有满意的角色立绘或用户上传的设定图：
     - NovelAI V5：换装分镜可挂 `precise_ref` + `precise_kind="character&style_anyoutfit"` 或 `"character_mainoutfit"`；同装分镜用 `"character&style"`。
     - NovelAI V4.5：同装分镜挂 `precise_ref` + `precise_kind="character&style"`。
     - OpenAI GPT Image：在 `reference_refs` 中传入对应 `ref_id` 保持跨图一致性。
4. **分镜节奏与差分设计（调用 `generate_image` 的 `images`）**：
   - 每一张图完整携带相同的「角色锚点 + 画风锚点」，仅精准替换**可变层**：
     - **连续叙事分镜**：交替景别节奏（例如 第1张 `wide shot` 建立环境 → 第2张 `medium shot` 动作展开 → 第3张 `close-up` 眼神情绪特写 → 第4张 `cowboy shot` 余韵收尾），保持光线方向与时间逻辑连贯。
     - **表情/动作差分**：固定相同 `width`、`height`、镜头距离与背景光影，仅替换表情、手部动作与微调姿态（必要时共享相近或固定 `seed` 测试变化）。
   - 单次提交控制在用户要求张数内（不超过 12 张），简要列出每镜看点后提交 `generate_image` 的 `images` 供应用按权限确认执行。
