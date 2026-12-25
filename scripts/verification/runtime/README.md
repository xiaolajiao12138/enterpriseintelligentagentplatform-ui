# 运行时 HTTP 验收

执行目录为 `newplatform/`。脚本仅创建名称以 `accept-run-` 开头的新平台资源、会话、配额和调度；认证令牌只保留在内存。不会启动、停止、构建后端，也不访问数据库。

显式协议夹具使用专属本机端口 19104，提供可控 OpenAI SSE 和只读 HTTP 查询，不代表真实模型效果。夹具入口：

```sh
/usr/bin/python3 runtime/fixtures/runtime/protocol_fixture.py --port 19104
```

后端由主代理确认 `http://127.0.0.1:18080/api/health` 的 application/schema 均为 `newplatform` 后执行：

```sh
/usr/bin/python3 scripts/verification/runtime/accept_runtime.py --phase core
```

核心检查覆盖 Bearer/用户隔离、仅 EDIT 的草稿调试边界、DAG 条件/并行/汇合、人工重复响应、同会话串行、重复提交、浏览器断流后的后台继续、SSE 游标重连、取消和配额释放、原生工具循环逐次计量、并发配额与到限告警去重、ONCE/INTERVAL/CRON 和触发幂等。自动创建的周期计划在检查结束时停用。工作区清理检查只在本次 API 创建的一个 Run 目录写入固定 marker，断言人工等待时保留、完成后目录消失；不会触碰其他 Run 目录或持久成果。

心跳检查在 HUMAN 等待时从当前游标建立观察，等待约 15 秒收到仅含 `keepalive` 注释的帧，断开观察后核对仍为 WAITING_INPUT 且业务 sequence 不变，再提交人工响应并等待完成。

重启检查必须拆为两阶段，后端只由主代理重启；第一阶段创建运行中、同会话排队中和人工等待中的任务，必须在运行中夹具模型的 120 秒等待期内重启后端：

```sh
/usr/bin/python3 scripts/verification/runtime/accept_runtime.py --phase before-restart
```

主代理重启后端并确认健康后执行：

```sh
/usr/bin/python3 scripts/verification/runtime/accept_runtime.py --phase after-restart
```

完整结果、源码 SHA256、重启检查点保存在 `evidence/acceptance/runtime/`。退出码 0 表示本阶段所有实际检查通过；1 表示检查失败；2 表示后端/认证/夹具等前置条件阻塞。必须同时检查 `RUNTIME_ACCEPTANCE_RESULT` 及 JSON 明细，不能把夹具成功当成真实模型或数据库版本验收。

原生持久存储另用精简 DataSource、真实 Mapper XML、RecordStore 和 TransactionTemplate 直接验证 PostgreSQL 9.2.4，不初始化 Boot、不恢复或重放 Run。此命令仅向新 schema 的独立 UUID 命名空间写入探针状态，不改表结构或旧 schema；凭证只读取 `runtime/config/local.env` 后传入子进程内存：

```sh
/usr/bin/python3 scripts/verification/runtime/verify_native_stores.py
```

该脚本隔离编译指定生产源码到 `evidence/acceptance/runtime/native-stores/classes/`，30 项检查覆盖原生 AgentStateStore 和 BaseStore 的完整替换、列表缩短、单值/CAS冲突、8线程唯一赢家、用户/null/元组命名空间隔离、删除重建及稳定分页。结果、命令、数据库精确版本和源码 hash 在同目录 `result.json`；必须同时有 30 PASS、0 FAIL、无 JShell 编译诊断和 `RUNTIME_NATIVE_STORE_WRAPPER_EXIT=0`。

完整节点链另行验证 END 的单 input 映射，以及已发布 Agent/Skill/知识/图谱的真实组合；借用资源只读核对，不修改。图谱起点选择现有关系的 `fromId`，避免把合法孤立实体没有邻接关系误报为执行缺陷：

```sh
/usr/bin/python3 scripts/verification/runtime/accept_workflow_nodes.py
```

结果在 `evidence/acceptance/runtime/workflow-nodes-results.json`。模型使用显式本机协议夹具，知识召回和图谱数据读取真实已索引资源；不能将夹具证明表述为真实模型效果。

调度策略专项通过 HTTP API 新建本轮 `accept-run-schedule-policy-*` 计划，验证 UTC/上海时区的 ONCE/CRON 计算与实际触发、错过 30 秒的 SKIP/COALESCE、人工等待期间的 overlap SKIP/QUEUE、队列容量和幂等键、队列出队顺序、创建者身份和站内通知隔离：

```sh
/usr/bin/python3 scripts/verification/runtime/accept_schedule_policies.py
```

结果在 `evidence/acceptance/runtime/schedule-policies-results.json`。不直接写数据库，不修改系统时间；退出前停用本轮全部计划并将本轮 Run 收尾，不删除任何记录。当前 `maxQueued=1` 用于验证一条排队受理和下一条 `SKIPPED_QUEUE_FULL`，不会改变其他用户计划。

额度边界与幂等结算专项加载当前构建 jar 中的真实 `UsageService`，用精简 MyBatis/事务连接精确 PostgreSQL 9.2.4。只创建独立 UUID 命名空间的合成用户、模型引用、配额和账本，不启动 Boot，不重启主服务，不调用提供商，不改 schema：

```sh
/usr/bin/python3 scripts/verification/runtime/verify_usage_policies.py
```

结果在 `evidence/acceptance/runtime/usage-policies/result.json`。23 项覆盖 maxCalls/maxTokens/maxConcurrent 的等于上限与超过上限、重复拒绝告警去重、首次结算后 success/failed/settle 不再改写、8 线程重复结算仅写一次、UNKNOWN 保留 token 预留并释放并发、取消时实际用量留档、未知输入界限明确 ESTIMATED。产物保留 jar/source SHA256、真实进程/包装器退出码与日志；结束时本命名空间无 RESERVED 账本，所有合成记录保留用于复核。
