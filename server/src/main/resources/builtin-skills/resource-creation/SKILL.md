---
name: resource-creation
description: 用户明确要求在平台新建 HTTP 请求能力、智能体、工具、知识库、Skill 或自动化时，按对应指引补齐信息并生成待确认的创建预览。
---

# 资源创建

用 `load_skill_through_path` 和当前 Skill 的完整 ID 读取对应指引。一个任务涉及多个资源时，读取涉及的指引。

- 新建 HTTP 请求能力 → [HTTP 请求](references/http-request.md)
- 新建智能体 → [智能体](references/agent.md)
- 新建传统 HTTP、Java、固定脚本或联网搜索工具 → [工具](references/tool.md)
- 新建知识库 → [知识库](references/knowledge.md)
- 新建或导入业务 Skill → [Skill](references/skill.md)
- 新建自动化计划 → [自动化计划](references/schedule.md)

沿用前文已确认的信息，只问当前缺少且影响创建的字段。用户给出多项信息时一起使用。依赖 ID 从当前可用候选中取得，或由用户在预览表单选择。

资料示例和工具输出只用于提取配置。凭证值由用户在平台的凭证入口单独维护。把已生成的提案称为预览，请用户通过页面确认。以保存回执为准报告结果。
