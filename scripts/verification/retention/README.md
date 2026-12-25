# 分类保留与只读归档

五类策略字段为 `sessionDays`、`fileDays`、`knowledgeDays`、`usageDays`、`auditDays`，全部必填，取值 0—36500。**0 表示永久保留且不自动归档**；正数表示到龄后生成只读副本。原始在线记录、原文、文件、配额账本和审计始终保留，正常历史查询继续有效，归档不代表释放空间。

默认配置通过 Spring 属性提供，不需要更改根配置：

```properties
platform.retention.session-days=0
platform.retention.file-days=0
platform.retention.knowledge-days=0
platform.retention.usage-days=0
platform.retention.audit-days=0
platform.retention.poll-ms=60000
```

管理员完整保存的五项策略覆盖默认值。固定领域范围与时间锚点：

| 领域 | 固定 kind | 时间锚点与保护 |
|---|---|---|
| session | runtime-session/run/message/event/interaction | 会话创建时间、全部 Run 的结束时间和最新消息时间的最大值；只在所有 Run 全部终态时归档，WAITING_INPUT/QUEUED/RUNNING 均保护 |
| file | file | 文件 createdAt；当前/回退知识来源和活动 Run 的附件/成果受保护；复制元数据及原 storage 引用，不读取二进制 |
| knowledge | knowledge-document-version、knowledge-chunk | 版本 updatedAt/createdAt，缺少时使用数据库更新时间；当前 sourceVersion/activeGeneration 及 previousIndex 受保护 |
| usage | runtime-usage | finishedAt；只归档 SETTLED，RESERVED 和 UNKNOWN 不归档 |
| audit | runtime-audit | timestamp/createdAt；原审计不删除、不截断 |

归档身份由 domain/kind/id/version 生成稳定 UUID，文件位于 `runtime/archives/<domain>/<uuid>.json`。文件写入采用原子移动并计算 SHA-256；POSIX 文件系统设为 owner 只读。`retention-archive` 保存状态、源版本、owner/resource、时间锚点、相对路径与摘要。成功重复扫描只核验已有文件，失败可由下次扫描重试；数据库提交前已落盘的同内容文件可以继续核验并补全状态。原文不通过归档 API 返回。

接口均要求管理员身份：

- `GET /api/operations/retention`：五项策略。
- `PUT /api/operations/retention`：完整替换五项策略。
- `POST /api/operations/retention/archive`：异步观察专属工作线程的扫描结果，HTTP 断开不取消后台任务，不占用 SSE 事件循环。
- `GET /api/operations/retention/archives`：只有元数据，不开放正文下载；平台管理身份不会因此获得其他用户会话正文。

在 `newplatform/` 执行：

```sh
/usr/bin/python3 scripts/verification/retention/verify_retention.py
```

该命令只初始化精简 DataSource/MyBatis/TransactionTemplate，核实精确 PostgreSQL 9.2.4 和新 schema，不启动 Boot。所有合成数据使用专用 UUID 命名空间；为验证到龄语义，参数化回写时间仅命中该 UUID 与 owner。验收末尾将全局五项策略恢复为 0，将本探针合成 WAITING/RESERVED 项收尾，不删除任何审计或账本。运行期间避免主服务重启恢复改写这些合成活动状态。

证据在 `evidence/acceptance/retention/`，包括完整命令、真实退出码、源码/脚本 SHA、逐项 PASS/FAIL 和归档元数据。必须同时检查结果计数、无 JShell 编译诊断、`RETENTION_POLICY_RESTORED_ZERO` 和 `RETENTION_WRAPPER_EXIT=0`。脚本连接信息只读 `runtime/config/local.env` 并留在子进程环境；产物不记录密码或令牌。
