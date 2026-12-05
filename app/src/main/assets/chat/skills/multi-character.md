# 多角色互动与坐标编排（Multi-Character Choreography）

## 适用场景
当画面包含 2 名及以上独立角色（双人互动、群像、主从对峙、前后景人物），需要防止发色/瞳色/服饰互相串色（attribute bleeding）并精准控制站位时使用。

## 标准工作流
1. **检查模型槽位与坐标机制**：先通过 `get_generation_settings` 核对当前模型：
   - **NovelAI V4.5**：最多 6 个独立角色；开启 `use_coords=true` 时坐标落入 5×5 离散网格（推荐横纵值取 `0.1, 0.3, 0.5, 0.7, 0.9`）。
   - **NovelAI V5**：最多 32 个独立角色；支持 `0.0–1.0` 连续自由坐标。
   - **OpenAI GPT Image**：无独立 `characters` 数组，改用清晰的方位词（左侧人物 A、右侧人物 B、前景/中景）与服饰对比句式组织单段描述。
2. **基础提示词（Base Prompt）与角色槽位（Characters）严格分责**：
   - **基础 `prompt` 只写全局信息**：总人数（如 `2girls`、`1girl, 1boy`）、整体关系与互动总述（如 `back-to-back`、`holding hands`、`eye contact`）、镜头景别、公共场景背景、统一光影与画师/质量词。**不要**在基础 `prompt` 里混写单个角色的发色或专属衣服！
   - **每个 `characters[i]` 只写该角色自身特征**：性别主体（`girl` / `boy`）、外貌（发色、发型、瞳色、身高体型）、专属服装配饰、个人表情与动作。
3. **双向互动语法（NovelAI V4.5 / V5）**：
   - 发起方角色槽位加入 `source#<动作>`（例如 `source#hugging`、`source#feeding`），受动方角色槽位加入 `target#<动作>`（例如 `target#hugging`、`target#feeding`）；双方共同动作使用 `mutual#<动作>`（如 `mutual#holding hands`）。
4. **防串色逆向隔离**：
   - 若角色 A 与角色 B 特征反差明显（例如 A 为银发红瞳黑裙，B 为金发蓝瞳白衬衫），可在各自角色的 `negative_prompt` 中针对性填入对方最显眼的 1–2 个冲突色签（例如给 A 排除 `blonde hair`），大幅降低串色概率。
5. **何时启用手动坐标 `use_coords`**：
   - **推荐 `use_coords=true`**：并排站立/坐姿、左右对峙、明确的前后或左右构图（如左人 `x=0.3, y=0.5`，右人 `x=0.7, y=0.5`）。
   - **推荐 `use_coords=false`（交由 AI 安排）**：紧密拥抱、背靠背交叠、大透视俯仰角等人物包围盒高度重合的姿势，强行分左右网格反而会拉开人物距离。
