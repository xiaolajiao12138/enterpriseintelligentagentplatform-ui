# 创建自动化计划

收集计划名称、执行目标、输入和触发时间。用户在预览表单选择已发布的智能体或工作流。绝对时间与时区不明确时先询问。

通过 `propose_resource_creation` 提交 `SCHEDULE` 和 `SAVE_SCHEDULE`。参数包括 `name`、`resourceId`、`input`、`kind`、`timeZone`、`misfirePolicy`、`overlapPolicy`、`maxQueued` 和 `enabled: false`。根据 `ONCE`、`INTERVAL`、`CRON` 分别填写 `at`、`intervalSeconds`、`cron`。确认后保存为未启用计划。
