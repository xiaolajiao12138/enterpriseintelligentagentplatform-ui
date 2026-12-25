# 创建智能体

收集智能体名称、用途、任务范围和需要绑定的已发布能力。把用途和行为规则写入 `config.systemPrompt`。用户可在预览中选择有权使用的对话模型，已明确的真实模型 ID 写入 `config.modelId`。

用 `lookup_creation_candidates` 查询需要绑定的已发布资源，使用真实 ID。通过 `propose_resource_creation` 提交 `AGENT` 和 `CREATE_RESOURCE` 步骤。子资源草稿先于父步骤，`step:` 引用写入 `dependsOn`。
