# 创建知识库

收集名称、用途和资料。用户在预览中选择有权使用的嵌入模型和本人已上传的资料。通过 `propose_resource_creation` 提交 `KNOWLEDGE` 和 `CREATE_RESOURCE`。

有资料时为每份资料添加 `ATTACH_KNOWLEDGE` 步骤，参数为 `resourceId: "step:前置键"`、`fileId`、`shareConfirmed: false`。个人资料共享由用户在预览控件确认。暂无资料时，请用户在预览中明确选择先建空库。索引进度以实际处理状态为准。
