# 创建业务 Skill

收集名称、用途、触发场景以及要生成的规则或已有 ZIP。通过 `propose_resource_creation` 提交 `SKILL` 和 `CREATE_RESOURCE`，配套 `IMPORT_SKILL`。

`IMPORT_SKILL` 的 `resourceId` 指向 `step:前置键`，并在 `fileId` 与 `skillMarkdown` 中填写一项。生成的原生 `SKILL.md` 包含 `name`、`description` YAML 元数据和可执行的工作指引。使用用户在预览中选定的真实文件 ID。
