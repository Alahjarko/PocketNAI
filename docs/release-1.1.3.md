# PocketNAI 1.1.3 发布核对

2026-12-07 经用户确认后发布 [build-57](https://github.com/Alahjarko/PocketNAI/releases/tag/build-57)。本版集中修复 Gemini 与 Kimi 模型在多轮工具调用、跨模型切换及思考强度边界下的 `HTTP 400` 校验失败问题：

- **Gemini 3 / 4 多轮 `thought_signature` 保留与思考档位边界修正**：原生 `/v1beta` 与 `/v1beta/openai` 均完整保留历史及当前轮次所有工具调用与回复上的 `thought_signature`（仅剥离明文 `reasoning_content`），解决上一轮执行过生图或读取设置工具后继续发消息报 `400` 的问题；对话中途从其他无签名模型切至 Gemini 3 / 4 时自动仅在首个并行工具调用上补官方 `skip_thought_signature_validator` 占位；OpenRouter 渠道保留工具轮次 `reasoning_details`，流式聚合器防止空 `extra_content: {}` 覆盖已有签名；同时将 Gemini 3 Pro 与 Gemini 4（含 `gemini-4-hydrogen`）关闭思考档位修正为最低合法值 `low`（仅 Gemini 3 Flash 发 `minimal`），并为 Gemini 4 开放 `xhigh`。细节见 [对话专题](development/chat.md)。
- **Kimi 多轮 `reasoning_content` 保全补齐与中断空消息防护**：开启思考时完整保留所有含 `tool_calls` 助手消息的原始 `reasoning_content`（缺失时自动补非空占位 `" "`），关闭思考时统一剥离，并对 `moonshot-v1` 等常规型号省略不兼容 `thinking` 开关；思考阶段手动中断的无正文助手条目在出站时自动补齐占位正文；细分 `HTTP 400` 本地诊断分类，不再把历史曾附图的签名或档位错误误报为识图拒绝。细节见 [对话专题](development/chat.md)。

## 构建与签名核对

- APK：`versionCode=57`、`versionName=1.1.3`；正式附件 `PocketNAI.apk`，14,965,294 字节。
- 实际编译源码与标签提交：`2cff1f30379558adc6df49f2c48c108446f063e9`（本发布核对文档提交不改变生产 APK 内容）。
- R8 Release 包在持久 Instabox Android 14 沙箱编译、测试并用既有同源公钥原位签名完成（测试预算 `49/50`、`31/31` JVM 单测通过、`18/18` Android 设备回归测试全绿、`lintVitalRelease` 与 `verify-share-manifest.py` 通过、非签名载荷一致性校验 `payload_parity=true`），拉取后沙箱已主动挂起。
- 公开 APK SHA-256：`1b0027b0629053fb57a3eef75d2640b012f9da4201e841dd09e2df3d0afb113b`。
- 签名证书 SHA-256：`d55f01c767abf1f1e4134737582a1ef8265cccb9392a32e863c44de94765cab6`（与 `build-56` 及历次正式版本完全一致，支持直接覆盖安装保留本地数据）。
