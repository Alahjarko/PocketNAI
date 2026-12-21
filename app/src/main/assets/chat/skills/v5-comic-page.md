# V5 整页漫画

只要脚本或提示词就直接交稿。要出图时先用 get_generation_settings 核对模型、画幅和剩余张数。以下写法用于 NovelAI V5，勿擅自换服务。一页多格只调用一次 generate_image。多页用 generate_images，每项写全当页 prompt、negative_prompt、角色和场景。只有要求分开出图才把一格拆成一张。沿用确认、额度和停止规则，失败不补抽。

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
