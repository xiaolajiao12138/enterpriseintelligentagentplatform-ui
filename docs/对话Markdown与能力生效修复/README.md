# 对话Markdown与能力生效修复

2026-10-26，范围仅 `newplatform/`。

用户要求助手回答按 Markdown 展示，并修复为“平台使用助手”添加 Skill、工具后未生效的问题。

- 根因：历史回答与流式回答均使用 Vue 文本插值；智能体编辑只调用草稿保存接口，实际运行仍使用已发布 v1。当前草稿已有新增绑定，发布快照仍只有原模型和知识库。
- 处理：共享 Markdown 组件覆盖历史与流式助手回答，禁用原始 HTML；用户输入保持原文。智能体编辑提供“保存并生效”和“仅保存草稿”，发布操作使用原有接口和服务端权限。失败时保留草稿及最新记录版本以便重试。
- 运行语义：生效后，已有会话下一条消息创建的 Run 使用最新发布配置；已开始的 Run 使用既定快照。
- 已将用户当前选好的“平台使用助手”草稿通过原发布 API 发布为 v2，未覆盖用户提示词、模型和绑定选择。
- 发布接口增加可选 `recordVersion`，在现有资源锁内确认仍是本次保存的草稿，避免多人编辑时误发布别人的后续修改；原空请求保持兼容。无数据库DDL或配置项变更。

源文件：`web/src/components/MarkdownContent.vue`、`AgentEditor.vue`，`web/src/views/WorkbenchView.vue`、`ResourcesView.vue`，`web/package.json`、`web/package-lock.json`，`server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceController.java`、`ResourceService.java`。

发布操作证据：`evidence/assistant-markdown/capability-activation.json`。

构建证据与限制见 [验证记录](06-验证记录.md)，交付状态见 [最终交付说明](07-最终交付说明.md)。
