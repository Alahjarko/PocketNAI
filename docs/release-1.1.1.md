# PocketNAI 1.1.1 发布核对

2026-12-03 经用户确认后发布 [build-55](https://github.com/Alahjarko/PocketNAI/releases/tag/build-55)。本版解除实验性对话针对百万上下文推理模型的本地硬上限并重做输出与落盘策略，同时接入官网同款 V5 免费额度张数及回血预测，并恢复订阅与购买 Anlas 池构成展示：

- **实验性对话百万上下文适配与输出限制重做**：出站请求仅保留当前活跃工具链的思考字段与 Google `thought_signature`，自动剥离已完成历史轮次的冗余思考长文与过期签名（本地界面完整保留历史思考回看），裁剪后的客户端文本传输预算提升至 `16 MiB`（单条输入上限扩至 `256K` 字）；模型 `maxTokens` 默认改为不限制（留空跟随模型原生最大输出额度，自定义范围扩至 `1024–262144`），旧版 `v1` 目录中的默认 `16384` 配置启动时自动无感升级；会话完整消息体通过 `AtomicFile` 独立落盘至 `files/chat-conversations/<id>.json`（上限 `64 MiB`，零 Room schema 变更），绕开 SQLite `CursorWindow` 的 `1.5 MiB` 单行限制并兼容旧会话；历史附图识图预算按最新优先提升至 `20 MiB`，单条消息连续工具轮次提升至 `24` 轮。细节见 [对话专题](development/chat.md)。
- **官网同款 V5 免费额度张数预测与积分池拆分**：对齐官方前端模块 `185764` 公式（`floor(17.3 * percent + 0.5)`，并支持 `purchasedPercent` Extra Usage 加成与 `timeUntilNextPercent` 每日恢复折算），生成面板底栏紧凑展示 `V5 19% ~329`；设置账户卡与生成面板账户弹窗内聚右上角刷新按钮，统一右对齐轴线展示总余额、`订阅 X · 购买 Y` 池构成、`19% ~number` 剩余张数及 `每日恢复 X%（~Y）` 预测，零额外网络请求。细节见 [计费专题](development/billing.md)。

## 构建与签名核对

- APK：`versionCode=55`、`versionName=1.1.1`；正式附件 `PocketNAI.apk`，14,874,934 字节。
- 实际编译源码与标签提交：`add87aeb34a339c83f11c74114cabef20f63e6f9`（本发布核对文档提交不改变生产 APK 内容）。
- R8 Release 包在持久 Instabox Android 14 沙箱编译、测试并用既有同源公钥原位签名完成（测试预算 `49/50`、`31/31` JVM 单测通过、`18/18` Android 设备回归测试全绿、`lintVitalRelease` 与 `verify-share-manifest.py` 通过、非签名载荷一致性校验 `payload_parity=true`，首页底栏、余额弹窗与设置账户卡实际界面截图核验通过），拉取后沙箱已主动挂起。
- 公开 APK SHA-256：`899b9527d72696c2b498319e45364719f063f1e9bec739263aa4ea04101f6349`。
- 签名证书 SHA-256：`d55f01c767abf1f1e4134737582a1ef8265cccb9392a32e863c44de94765cab6`（与 `build-54` 及历次正式版本完全一致，支持直接覆盖安装保留本地数据）。
