# PocketNAI 1.1.4 发布核对

2026-12-11 经用户确认后发布 [build-58](https://github.com/Alahjarko/PocketNAI/releases/tag/build-58)。本版新增对话内技能建议卡工具 `propose_skill`，让模型可以直接协助起草自定义创作技能或修改现有自定义/内置技能，并由用户在卡片内确认保存：

- **`propose_skill` 卡片确认工具与安全校验**：在聊天工具集中始终开放 `propose_skill`（兼容 OpenAI 与 Gemini 协议，不含 `additionalProperties` / `minLength` / `maxLength`），并在系统能力说明中显式指引模型使用该工具（即使用户自定义过 `tools.md` 也可生效）；同时允许 `load_skill` 按需读取技能库中的任意已有技能以便审阅原正文。工具参数执行白名单校验、`skill_id` 路径安全校验、64 KiB 体积限制与 API Key 脱敏，且调用本身不直接写盘。细节见 [对话专题](development/chat.md)。
- **对话内技能建议卡、挂载与一键撤销**：在消息流中展示 `ChatSkillProposalCard`，支持类型徽标（新建技能 / 更新技能 / 覆盖内置 / 已保存）、目标 `skill_id`、内置覆盖提示、展开/收起完整 Markdown 指南，提供「保存到技能库 / 更新技能 / 覆盖内置技能」「保存并挂载」与「编辑」面板；保存后可随时切换本轮挂载状态或点击「撤销保存」完整回滚（删除新建自定义技能，或把覆盖后的内置技能恢复默认并还原启用状态），并同步补齐时间轴节点与气泡/卡片纵向布局。细节见 [对话专题](development/chat.md)。

## 构建与签名核对

- APK：`versionCode=58`、`versionName=1.1.4`；正式附件 `PocketNAI.apk`，14,981,678 字节。
- 实际编译源码与标签提交：`82861e936cfca45abf9dbcddc873f08ffe74b265`（本发布核对文档提交不改变生产 APK 内容）。
- R8 Release 包在持久 Instabox Android 14 沙箱编译、测试并用既有同源公钥原位签名完成（测试预算 `49/50`、`31/31` JVM 单测通过、`18/18` Android 设备回归测试全绿、`lintVitalRelease` 与 `verify-share-manifest.py` 通过、非签名载荷一致性校验 `payload_parity=true`），拉取后沙箱已主动挂起。
- 公开 APK SHA-256：`d2eafe4156b177d34819e6fa30c760c34f7286fb35093f56961f160990eb3bf5`。
- 签名证书 SHA-256：`d55f01c767abf1f1e4134737582a1ef8265cccb9392a32e863c44de94765cab6`（与 `build-57` 及历次正式版本完全一致，支持直接覆盖安装保留本地数据）。
