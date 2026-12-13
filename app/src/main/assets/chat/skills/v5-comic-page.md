# V5 整页漫画

## 先数页面
一页四格是同一张画布上的四个格子。用户只要脚本或提示词时直接交稿，不调用生图。要出图时先用 get_generation_settings 核对模型、画幅和剩余张数。适用于 NovelAI V5，其他模型先说明区别，勿擅自换服务。

- 一页调用 generate_image 一次。把整页构图、各格画面与对白写进同一个 prompt，另填 negative_prompt。
- 多页使用 generate_images，一页对应 images 中的一项。每页写全设定，不依赖模型记得上页。只有明确要分开出图时才把每格拆成一张。沿用现有确认、额度和停止规则，失败不自行补抽。

## 写一页
1. 开头定画风、格数、阅读方向、边框和行列。先用 2–4 格。竖向三格写三个横向长格上下堆叠。日漫右读明确写 top right → top left → bottom right → bottom left。
2. 固定角色的发型、服装、标志物及场景。逐格按位置写景别、一个动作和可见的结果。让物品、视线和光源前后衔接。留一格给反应或停顿。不要把分格编号画进画面。
3. 台词紧跟说话者，直接引用原文，每个气泡尽量短。只给实际要印出的字加引号。PocketNAI 会处理引号里的 V5 文字，已有显式 Text: 时不要再追加第二份。检查正向的 no text 和逆向的 text、speech bubble 是否与对白冲突。无字页去掉引号和对白，明确写 silent comic, no lettering, no speech bubbles。
4. 先试完整页面描述。多人串位时，按出场格拆为独立 characters 项，写清所在格、人物外观与动作，必要时用 use_coords 和相对于整页的 x、y 中心坐标。格子没有专用 API 字段。仅在用户指定时使用参考图，角色参考优先选清晰单人图，整页作参考可能带入原分格。

## 可直接试画的例子
正向
Color manga page, exactly three wide panels stacked vertically, read from top to bottom, narrow white gutters, crisp ink lines, soft teal shadows and warm amber light. Same adult lighthouse keeper throughout, short black bob, bright yellow raincoat. Night at a seaside lighthouse.
Top panel, wide shot. The dark lighthouse stands in thick fog. The keeper is tiny at its base.
Middle panel, close-up. A firefly lands on her open palm. She whispers in one small speech bubble, “帮帮忙？”
Bottom panel, wide shot. A spiral of glowing fireflies surrounds the unlit lantern room. The keeper looks up in wonder. Silent panel.
逆向
watermark, signature, page number, blurry, extra limbs

## 修正
先看格数和阅读顺序，再核对角色、道具和对白。缺格就缩短动作并明确每行几格；串台词就减少同格说话者；跨页变装就重申衣物和标志物。只改出错的部分，标明可能变化的地方。无法看到结果时不声称文字正确。
