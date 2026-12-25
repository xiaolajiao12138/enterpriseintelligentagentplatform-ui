# 工作台与开放平台

本次范围：默认聊天与专属智能体聊天、可命名资源包和分配、平台 API Key 及调用审计。全部开发与验证限定在 `newplatform`，复用独立 PostgreSQL 9.2.4 的 `newplatform` schema。

状态：2026-10-25 完成。API/运行回归86项、真实浏览器23个去重场景通过，前后端已重启并保持运行。

- [设计与接口约定](01-设计与接口约定.md)
- [实施计划](02-实施计划.md)
- [子公司 API 接入说明](03-子公司API接入说明.md)
- [审查与问题修复记录](05-审查与问题修复记录.md)
- [验证记录与截图索引](06-验证记录.md)
- [最终交付说明](07-最终交付说明.md)
- [浏览器完整交接与45张截图](../../evidence/open-platform/browser/browser_handoff.md)
- [当前源码与服务最终核验](../../evidence/open-platform/final-verification.json)
- 验证证据：`newplatform/evidence/open-platform/`

不提交或推送 Git，不修改旧平台和其他 schema。允许重启本平台前后端并真实验证。
