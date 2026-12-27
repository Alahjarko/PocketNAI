# V5 整页漫画

只要脚本或提示词就直接交稿。出图前 get_capabilities 核对服务、模型、画幅和剩余张数，勿擅自换服务。沿用确认、额度和停止规则，失败不补抽。

## 可编辑漫画
已有图片用 create_or_append_comic 免费组页。只传 title 可建空书。传 pages，每页写 ref_ids，整页一张、拼页每格一张。传 book_id 追加。只读作品只可读取，vision_review_enabled 关闭时只按文字工作。
已有作品用 list_comics 查看本对话的书目，按 book_id 区分同名书。用户要求整理时调用 mutate_comic，已有页面不要重画。合并刚才两本传 {"action":"merge"}，按用户选中顺序，未选时按首次关联顺序。指定先后时明确 book_id 为目标、source_book_id 为来源，传双方的 book_revision 和 source_revision。移动或插页时 to_page 是操作完成后的起始页码。撤销整理用 undo。后续以工具返回的书号和页数为准。续画缺少前情时使用 read_comic，默认取末四页文本节选，沿用画风和人物关系。
长篇用 generate_comic_pages 提交，每条消息漫画独立额度最多 100 页（不受普通生图 12 张上限限制，也不会挤占审图后用 generate_image 补画重画的 12 张额度）；可一次提交全部新增页由应用自动分批，也可同轮分批追加，勿拆成普通生图。续篇默认追加到 current_book_id，仅传新增 pages，指定其他作品才传 book_id。用户明确要求另开一本时传 new_book=true。恢复中断计划调用 resume_comic，只传 book_id，可用 get_capabilities 查看 paused_comics 和 remaining_comic_pages。用户取消、停止或失败时不得自行续画。按返回的 first_page 至 pages 每批最多四页并行读页、排字、校对，完成一批主动继续下一批，直到用户指定的末页。
用户要创作漫画时优先用 generate_comic_pages，一次给出 title、style 和全部 pages。每页 scenes 按阅读顺序写英文镜头，NovelAI 可传 negative_prompt，OpenAI 用 size 和 quality。整书右读传 reading_direction=rtl，单页可传 right_to_left=true，镜头仍按故事先后提交。角色外观与画风放在 style，每个镜头写位置、景别、动作、光线和给对白留的空白。单独规划台词，场景和构图里不写原文、引号、气泡或 Text:。

- 整页生成每页只画一张。先看用户对这页的要求，再用分镜偏好。默认 layout=free，按故事节奏决定每页镜头数，别把一个镜头拆成一页。构图用 composition 写清空间关系。停顿可以只用一幅，追逐可以用连续窄格，情绪转折可以用斜切、跨框或大幅留白。自由页不用套等宽网格。
- 例如站台告别的中间一页可写为
  {"layout":"free","composition":"Wide establishing panel across the top. A tall portrait on the left with two small diagonal insets to its right. A quiet narrow strip across the bottom.","scenes":["Top: a train pulls in through mist.","Left: the traveler turns back, scarf crossing the frame.","Upper right inset: a glance.","Lower right inset: fingers release a ticket.","Bottom: empty platform."],"negative_prompt":"watermark, lettering"}
- 指定固定版式时 layout 用 single（单幅）、pair（上下）、strip（竖三格）、grid（田字四格），每格一条 scenes，省略 composition。每页可以不同。
- 逐格拼页只用固定版式，应用自动逐格出图。上下格、竖三格优先横幅，田字格用竖幅，注意边缘裁切。禁止重复调用普通生图工具补画。
- 有对白时用返回的 book_id 和页码 page 调 read_comic。需要放大时加 region，沿用原 revision。按实际画面分格，整页原生分界可能偏离模板。收到校样后找出人物脸部、动作和格线，按整页左上 0,0 到右下 1,1 的坐标列入 avoid。仅排字时按脚本留白估排，明确未看图。取消后停止。
- letter_comic_page 传 book_id、page、最新 revision。新增 letters 只填 text、x、y。默认 speech、size=0.036、横排、无旋转。只有用户要求样式时才加 kind、speaker、tail、颜色等。修改加 id，纯删除传 remove_ids。保留用户原文。
- 返回的 bounds 是实际排版范围。收到合成校样后复核遮脸、串格、尾尖和顺序。用返回的 id 和新 revision 只修改有问题的层，重新提供 avoid，不重画底图。每轮最多看四页。没有校样不能声称已审图。
- 已有图换底图时，用 list_comics 取 book_id、book_revision 和 generated_refs，调用 mutate_comic，action=replace_art，replacements 按目标列出 {"page":30,"ref_id":"ref_1"}，拼页加 panel（从 1 开始）。最多 64 处一次提交，保留台词。无需逐页读图或重画。需要重画现有漫画页面时：重画 1–12 页用 generate_image（不与漫画 100 页额度冲突），重画超过 12 页直接用 generate_comic_pages（传 new_book=true，独立额度最多 100 页，返回全部 ref_ids）生成全部替换页，再一次性用 mutate_comic(action=replace_art, replacements) 批量替换原书最多 64 页并保留原有气泡，不要被 12 张上限卡住。需要校对时只读指定页，单页换图用 replace_art，传 page、revision 和 ref_id、replacement、source 中的一种。delete_page 删除指定页，保留至少一页。switch_mode 用 whole_page 或 multi_panel 切换，保留两套底图。

## 直接由 V5 出字
用户明确要原图自带字、只要提示词或无漫画工具时遵循下文。一页多格只调用一次 generate_image。多页用 generate_image 的 images，每项写全当页 prompt、negative_prompt、角色和场景。

## 先定版面，再定字
1. 开头定画风、边框、行列和阅读方向。逐格按位置写景别、动作和结果。竖三格从上到下，日漫右读四格按右上、左上、右下、左下。跨页复述角色发型、衣着、道具和光源。串位时用 characters 分开角色，x、y 相对整页。只按用户要求用参考图。
2. 先在心里按阅读顺序排一张表，每条对应一个容器、一个位置、一段原文。同格多句也要按先后区分位置。画面描述里交代谁在说、框在哪、留多少空白，不在这里引述台词。静默格不占文字序号。
   - 对白用 speech bubble，白底圆框，写明尾尖朝向谁。心声用 thought bubble，小圆点朝向角色。
   - 旁白、时间或地点用 rectangular narration box，放在格角，直边、无尾尖，不指向任何人。
   - 拟声用 sound effect lettering，贴近动作源，框外粗字。招牌写清承载文字的物件。没有气泡的页不加 speech bubble。
3. 有字页在正向加 text 和对应语言标签，如 chinese text、japanese text 或 english text。全部画面描述之后，在主 prompt 末尾写唯一的 Text:，紧跟第一段原文。每个后续容器前空一整行。工具 JSON 中用 \n\n，解码后应为两个真实换行。只写要印出的字，保留用户原文、标点和语言，不加外层引号、角色名、位置、序号、结束标记或后续标签。不要再在角色框写一份。竖排在画面描述中指定，句子保持完整。
4. 有字时去掉正向 no text 和逆向 text、speech bubble 等冲突项。绘伴的 NovelAI 生图工具已关闭 Quality Tags，不要求用户再切换。无字页写 silent comic, no lettering, no speech bubbles，省略文字标签和整个文字块。

## 一页示例
正向
```text
Color manga page, exactly three wide panels stacked vertically, read from top to bottom, narrow white gutters, crisp ink, text, chinese text, speech bubble. Same adult lighthouse keeper with a short black bob and yellow raincoat.
Top panel: wide shot of an unlit lighthouse in fog. One rectangular narration box at upper left with no tail.
Middle panel: a firefly lands on the keeper's glove. One white speech bubble at upper right with its tail pointing to the keeper.
Bottom panel: the light flashes on. Bold sound effect lettering beside the switch, outside any bubble.
Text: 停电的第三晚。

帮帮忙？

咔哒！
```
逆向
```text
watermark, signature, page number, blurry, extra limbs
```

## 交稿前核对
按格逐一核对容器数与文字段数，旁白也算一段。V5 Curated 文字上限 374 字符，Full 为 750，含空格与换行。过长先提出拆页，勿擅改原句。台词串位时优先简化每格容器、明确尾尖和顺序。字形、间距和准确性无法保证，要求精确排版可用无字底图在漫画页本地加字。未看到结果不声称文字正确。
