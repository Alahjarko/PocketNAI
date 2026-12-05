# PocketNAI 1.1.2 发布核对

2026-12-05 经用户确认后发布并同版更新 [build-56](https://github.com/Alahjarko/PocketNAI/releases/tag/build-56)。本版为实验性对话加入上下文环形仪表、多模型思考强度自适应与创作技能（Skills）体系，升级流式阅读与气泡分支交互，新增导出与分享图片无元数据隐私开关，并修复跨页面复用参数后的画廊占位动效残留问题：

- **对话上下文环形仪表与多模型思考强度控制**：输入框新增上下文进度环与思考档位胶囊，点按展开完整底部面板查看精确服务端用量（或本地估算值）并实时调整思考强度与上下文窗口；按协议精确适配 OpenAI（官方流式 `usage` 回传、非推理模型自动省略 `reasoning_effort`、`gpt-5.2+` / `5.4+` 开放 `xhigh`、OpenRouter 映射 `reasoning` 对象）、Gemini（原生 `/v1beta` 区分 Gemini 3+ `thinkingLevel` 与 Gemini 2.5 `thinkingBudget`，兼容 `/v1beta/openai`）、DeepSeek 及 Kimi（`K3`、`/coding/`、`K2.5` / `K2.6`）；拉取模型列表时展示服务端返回上限并支持一键 `1M` 或自定义整数覆盖。细节见 [对话专题](development/chat.md)。
- **现代对话交互与内置/自定义创作技能**：新消息发送自动推顶留白，思考过程提供两行实时滚动窥窗与计时，连续工具调用收拢为纵向时间轴；用户气泡支持原地变形编辑、同楼层 `< 1 / N >` 分支切换（保护各分支附图引用）与阻尼左滑引用；空对话提供关联生图草稿的建议胶囊；内置三项创作技能（提示词精修、多角色编排、角色考据分镜），支持 `load_skill` 按需读取、会话手动挂载及 `.md` 新建/编辑/重置/导入/导出；同时修复从对话图片详情点击「复用参数」跳回首页时残留旧来源返回状态导致新建生图占位卡补位弹簧失效的问题。细节见 [对话专题](development/chat.md)。
- **导出与分享图片不包含元数据**：设置新增「导出图片不包含元数据」开关（默认关闭），开启后在保存到系统相册（`MediaStoreExporter`）与系统分享（`ImageShareManager`）两条路径同步剥离 PNG / JPEG / WebP / GIF / SVG 容器元数据块，检测并擦除 NovelAI 像素 LSB 隐写（`stealth_pngcomp` / `stealth_pnginfo` / `stealth_rgbcomp`，保留透明背景与 APNG 动图帧），并使用中性文件名且不附带提示词标题，应用内私有历史原图保持不变。

## 构建与签名核对

- APK：`versionCode=56`、`versionName=1.1.2`；正式附件 `PocketNAI.apk`，14,965,294 字节。
- 实际编译源码与标签提交：`40743a994489350590d6139501d4aa2b6658253c`（本发布核对文档提交不改变生产 APK 内容）。
- R8 Release 包在持久 Instabox Android 14 沙箱编译、测试并用既有同源公钥原位签名完成（测试预算 `49/50`、`31/31` JVM 单测通过、`18/18` Android 设备回归测试全绿、`lintVitalRelease` 与 `verify-share-manifest.py` 通过、非签名载荷一致性校验 `payload_parity=true`，对话上下文面板、技能管理、设置无元数据开关与跨路由复用后画廊补位弹簧回归核验通过），拉取后沙箱已主动挂起。
- 公开 APK SHA-256：`bda6a8b50adbd881a6b7f55a7e70f1b90519aaa856b72272db7a4bbafedf9f8d`。
- 签名证书 SHA-256：`d55f01c767abf1f1e4134737582a1ef8265cccb9392a32e863c44de94765cab6`（与 `build-55` 及历次正式版本完全一致，支持直接覆盖安装保留本地数据）。
