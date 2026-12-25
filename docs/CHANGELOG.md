# 项目变更记录

本文件从 2026-11-03 起维护每次变更的可追溯摘要，不补造此前历史。更早的设计、实施与验收材料见 [文档索引](README.md)，提交历史以 Git 为准。维护规则见 [文档维护规范](standards/documentation.md)。

## 2026-12-25

### GitHub 首次导入与 Python 后端独立复验

- 首次导入项目源码、迁移脚本和技术文档。新增本机配置与验收临时导出的忽略项，将隔离测试配置中的口令值改成显式占位符。私有配置、运行数据、构建产物和汇报附件留在本机。
- 用独立 PostgreSQL 与回环服务复跑 Python 全量用例 152 项、Windows 优雅停机 9 项和 Java/Python 同样本对照 7 组，均通过。真实结构文字层、纯图像与 16 页 PDF 通过模拟 Docling 索引及故障恢复，切回 Java 后文件与索引可读。
- 附加回环验证发现 Docling 当前按响应进度检查超时，配置 1 秒，分段延迟的请求在约 1.25 秒返回预期错误。此路径尚无严格的整次请求时间上限。真实非生产外部依赖和目标 Windows 服务管理器仍待验收。参见 [Python 后端迁移清单](../server-python/MIGRATION.md)。

### 补齐外部注入同步真实网络 `httpx.Client` 硬超时并消除超时测试全局线程计数竞态

- **变更原因与影响模块**：复验发现显式注入真实网络同步 `httpx.Client` 时，`server-python/service/docling_parser.py` `_request_json_sync` 仍仅受单次 socket 读写超时与 `iter_bytes()` 后置检查约束，在 `timeout_seconds=1`、`0.62s` 响应头 + `0.62s` 正文场景下耗至 `1.250s` 才中断；同时 `server-python/tests/test_docling_pdf_timeouts.py`（及独立回归套件 `test_09`）依赖全局 `threading.active_count() == threads_before`，在全套单测连续运行时易受前序测试 daemon/handler 线程延迟退出干扰报 `2 != 3`。本次改动涉及 `server-python/service/docling_parser.py`、`server-python/tests/test_docling_pdf_timeouts.py` 与 `server-python/tests/test_docling_hard_timeout_regression.py`。
- **核心改动**：
  - 在 `DoclingParser._request_json_sync` 中为非 `MockTransport` 的同步 `httpx.Client` 引入单一 `self._clock()` 截止时间双重控制：通过 `httpcore` `extensions={"trace": _trace}` 在建连/TLS 完成与各 `.started` 阶段登记当前活动 `network_stream`（含经 `transport._pool._requests` 解析复用的 keep-alive 连接）并按剩余预算动态收紧 `request.extensions["timeout"]`（跳过 `response_closed.started` 避免干扰清理）；同时以 `docling-sync-deadline` watchdog 定时器在到期时加锁执行 `shutdown(SHUT_RDWR)` + `close()` 主动断开底层流，立即唤醒阻塞在 `recv()`/`send()`/`start_tls()` 的同步调用。
  - 在退出 `with client.stream(...)` 归还 keep-alive 连接池前封锁定时器（并二次校验 `timed_out`），杜绝误关已归还连接，确保超时后复用**同一个同步 `httpx.Client`** 立即可正常发请求；`finally` 中 `cancel()` + `join()` 回收定时线程（零僵尸线程）；`MockTransport` 保持零额外线程开销且兼容自定义假时钟；完整保留 `DOCLING_UNAVAILABLE`/`NOT_SUBMITTED`、`DOCLING_SUBMISSION_UNKNOWN`/`UNKNOWN` 与 `DOCLING_TIMEOUT` 保留 `taskId` 续查契约。
  - 将 `test_docling_pdf_timeouts.py` 与 `test_docling_hard_timeout_regression.py` 中的线程泄漏断言统一改造为 `set(threading.enumerate())` 线程身份差集 + `docling-*` 线程名硬断言 + 显式 `join()` 本测试服务端线程，彻底消除无关测试线程退出竞态；分别在两套测试中补充注入真实同步 `httpx.Client` 的跨头体 1s 硬超时、keep-alive 复用、分段慢流、短剩余全局预算、TLS 建连超时、服务端断连/EOF 观测及超时后复用同一客户端回归用例（共 13 + 15 = 28 用例）。
- **兼容与迁移影响**：无新增配置项、DDL 或接口协议变更，完全向后兼容 `DoclingParser` / `parse_knowledge_document` 调用方式与 Java 21 基线 JAR 数据格式；未改动 Vue 前端、部署脚本或 `.cache/` 复验脚本。
- **验证命令与实际结果（环境：`.cache/python-backend-venv/Scripts/python.exe`、`httpx 0.29.0`、`httpcore 1.0.9`，均为本地回环与临时 PostgreSQL 实测，不含真实非生产外部联调）**：
  - `.cache/python-backend-venv/Scripts/python.exe -m compileall -q server-python`：**EXIT 0（PASS，`0.324s`）**。
  - `.cache/python-backend-venv/Scripts/python.exe .cache/codex-docling-deadline.py`（修复前 `elapsed=1.250s` FAIL -> 修复后 4 次复跑）：`elapsed=1.000s / 1.016s / 1.016s / 1.016s`，均报 `DOCLING_SUBMISSION_UNKNOWN` 且 `PASS subsequent request`。
  - 连续 3 轮 `$env:PYTHONPATH='server-python'; .cache/python-backend-venv/Scripts/python.exe -W default -m unittest tests.test_docling_pdf_timeouts tests.test_docling_hard_timeout_regression -v`：**3/3 轮 28/28 OK**（`46.846s` / `47.316s` / `47.399s`，零失败、零 Warning）。
  - 全套单测 `$env:PYTHONPATH='server-python'; .cache/python-backend-venv/Scripts/python.exe -W default -m unittest discover -s tests -p "test_*.py" -v`：**172/172 OK**（`280.890s`，退出码 `0`），`test_sync_parse_inside_running_event_loop_enforces_hard_timeout_cleanly` 在全套上下文 100% 通过（`submitMs=1016`）。
  - `$env:PYTHONPATH='server-python'; .cache/python-backend-venv/Scripts/python.exe -W default -m unittest tests.test_rag_graph_memory -v`：**13/13 OK**（`0.488s`）。
  - `.cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_nonprod_and_pdf_pipeline.py --mode local`：**EXIT 0（wall `64.767s`，全项 PASSED）**：3 类真实结构 PDF（文字层 E2E `1880ms`、扫描件 E2E `1716ms`、16 页大 PDF E2E `2639ms`）、4 项故障注入续查恢复及 Java 21 回滚兼容校验全项通过。
- **关联文档与未验证项**：同步更新 [迁移清单](../server-python/MIGRATION.md)（2026-12-25 第四批）；未验证项：真实非生产 Docling 集群及外部 HTTPS 证书链下的同步/异步超时端到端联调（需授权非生产配置后执行 `--mode nonprod`）。

### 修复 Docling 整次 HTTP 请求硬超时缺陷（基于 `httpx.AsyncClient` + `asyncio.wait_for` 单一截止时间取消）

- **变更原因与影响模块**：复现确认 `server-python/service/docling_parser.py` 旧同步 `httpx.Client.stream(..., timeout=httpx.Timeout(T))` 仅约束单次 socket 读写空闲，当 `request_timeout_seconds=1.0` 且上游 `0.62s` 发响应头、再等 `0.62s` 发正文时，旧实现在 `1.25s`（`submitMs=1250ms`）收到正文后才在应用层中断；若发头后再等 `2.0s`，旧实现因读空闲重置拖至 `1.656s` 才超时。本次修复涉及 `server-python/service/docling_parser.py`、`server-python/tests/test_docling_pdf_timeouts.py` 及独立回环回归测试 `server-python/tests/test_docling_hard_timeout_regression.py`。
- **核心改动**：
  - 在 `DoclingParser` 中通过 `_compute_effective_timeout` 为整次 HTTP 请求建立单一 `time.monotonic()` 截止时间，取 `min(request_timeout_seconds, global_deadline - now)` 并覆盖 `submit`、`poll`、`result` 全三阶段。
  - 默认真实网络路径（及外部 `httpx.AsyncClient`）切换为 `httpx.AsyncClient` + `asyncio.wait_for(..., timeout=effective_timeout)`，全阶段覆盖建连、上传请求体、等待响应头、分段慢流正文与读空闲；到期立即取消协程并由 `async with client.stream(...)` 关闭底层连接，不使用易泄露阻塞线程的 `ThreadPoolExecutor`。
  - 基于 `httpcore` `extensions={"trace": _trace}` 区分建连阶段超时（`DOCLING_UNAVAILABLE` / `NOT_SUBMITTED`）与发请求后超时（`DOCLING_SUBMISSION_UNKNOWN` / `UNKNOWN`），严格保留既有错误码、防盲目重发、`DOCLING_TIMEOUT` 保留 `taskId` 续查、503 重试、响应容量上限、独立权限复核与 6 段分段计时契约。
  - 兼容无事件循环与已有运行中事件循环两种同步调用上下文（无事件循环复用 `parse()` 级 `asyncio.Runner` + `AsyncClient`；已有事件循环用短生命周期独立事件循环线程运行 `asyncio.Runner` 并在完成/取消后立即 `join()` 回收，零线程泄露与零 `GeneratorExit`/`ResourceWarning`），同时保留对外部注入同步 `httpx.Client`（如 `MockTransport` 单测）的兼容。
- **兼容与迁移影响**：无新增配置项、DDL 或接口协议变更，完全向后兼容 `DoclingParser` / `parse_knowledge_document` 签名与 Java 21 基线 JAR 数据格式；不涉及原 Vue 前端或生产部署配置改动。
- **验证命令与实际结果（本地回环与临时 PostgreSQL 实测，不含真实非生产外部联调）**：
  - `.cache/python-backend-venv/Scripts/python.exe -m compileall -q server-python`：**EXIT 0（PASS）**。
  - `$env:PYTHONPATH='server-python'; .cache/python-backend-venv/Scripts/python.exe -W default -m unittest tests.test_docling_hard_timeout_regression tests.test_docling_pdf_timeouts tests.test_rag_graph_memory -v`：**35/35 PASS**（28.317s，零 `ResourceWarning`/`RuntimeWarning`）：Codex 1s（`0.62s` 头 + `0.62s` 体）submit `1015ms`、poll `1030ms`、result `~1031ms`；分段慢流 `1015ms`；短剩余全局预算（`0.5s`）按剩余预算切断（全真实时钟 3.0s 预算下 `fetchMs=437ms, total=3014ms`）；建连/响应头/读空闲与 16MB 上传阻塞均准时取消；连续 5 次超时 5/5 服务端及时 EOF、零 `docling` 线程残留。
  - `.cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_nonprod_and_pdf_pipeline.py --mode local`：**EXIT 0（全项 PASSED）**：3 类真实结构 PDF（文字层 E2E `2300ms`、扫描件 E2E `2014ms`、16 页大 PDF E2E `2939ms`）6 段耗时、4 类故障注入恢复与 Java 21 基线 JAR 回滚读取全部通过。
- **关联文档与未验证项**：同步更新 [迁移清单](../server-python/MIGRATION.md)（2026-12-25 第三批）；未验证项：真实非生产 Docling 服务集群及 HTTPS 外部网络环境实测超时联调（需授权非生产配置后执行 `--mode nonprod`）。

### 补齐 Python 后端四项生产差距：MIMS 游标窗口隔离、S3/MinIO 与金属图纸视觉索引、Docling PDF 超时与分段耗时、Windows 优雅停机退出码 `0`

- **变更原因与影响模块**：围绕 Java 21 正式切换准入的剩余差距，在不修改原 Vue 前端、不触碰默认端口与生产配置的前提下，并行补齐附件采集游标安全、S3/MinIO 对象存储与 MIMS 视觉索引、Docling PDF 超时判定与观测、以及 Windows 受控停机退出码 4 个领域。涉及 `server-python/service/`（`mims_cursor.py`、`file_storage.py`、`metal_drawing.py`、`attachment_sources.py`、`attachment_migration.py`、`docling_parser.py`、`deployment_config.py`、`knowledge_documents.py`、`personal_files_and_memory.py`、`knowledge_runtime.py`、`local_knowledge_index.py`、`knowledge_worker.py`、`knowledge_jobs.py`、`uvicorn_runner.py`、`text_chat_recovery.py`）、`server-python/controller/local_session.py`、`server-python/main.py`、`server-python/start.ps1` 及验证脚本 `scripts/verification/verify_nonprod_and_pdf_pipeline.py`、`scripts/verification/verify_uvicorn_graceful_shutdown.py`。
- **核心改动**：
  1. **MIMS 补采游标窗口隔离（`service/mims_cursor.py`、`service/attachment_sources.py`）**：严格区分显式 `mimsFrom` 手动补采与定时增量同步；显式 `mimsFrom` 不读写、不推进共享游标 `kb_attachment_target('MIMS', '').cursor_time`，定时增量按游标回退 120 秒扫描且仅在完整到达空页、无 `limitPerKind`、无 MIMS 失败时单调推进（含已跳过下载的 DWG 最大时间）。
  2. **S3/MinIO 原件存储、显式重建/对账与 MIMS 视觉索引（`service/file_storage.py`、`service/metal_drawing.py`、`service/attachment_*`、`service/knowledge_*`）**：新增纯标准库 + `httpx` AWS SigV4 S3/MinIO 存储后端（支持 `If-None-Match: *` 条件写、409/412 重试、写后回读长度/SHA-256 校验、Range 206/416 与 HTML 动态水印不改写原件，元数据兼容 Java `file_write_job`/`file_object`）；实现模型换版 `409 ATTACHMENT_EMBEDDING_REBUILD_REQUIRED` 门禁、显式 `rebuild`、向量点数对账与项目 `reconcile` 孤立来源清理；实现 MIMS 金属监督图纸视觉识读（沿用 `prompts/mims-drawing/v1/*` 与 Java `prompt_hash` 字节一致、短事务读写 `kb_metal_page_report` 复用 `VALID` 报告与 `NO_FACTS` 终态）。
  3. **Docling PDF 超时语义修复与 6 段耗时观测（`service/docling_parser.py`、`scripts/verification/verify_nonprod_and_pdf_pipeline.py`）**：修复慢流分块响应突破 `request_timeout_seconds` 的整次请求硬超时漏洞、收紧 poll/result 剩余预算超时、修正 `socket.gaierror`/`ConnectionRefusedError` 未建连归类（`DOCLING_UNAVAILABLE` + `NOT_SUBMITTED`）及空环境变量回退；为 Docling 全链路补充 `submitMs`/`pollMs`/`fetchMs` 结构化分段耗时（写入 `kb_job.operation_options_json.parser.timings` 与脱敏日志）；新增双模式验证脚本支持 `--mode local`（真实文字层/扫描件/16 页大 PDF 6 段耗时 + 4 类超时/503 故障注入恢复 + Java 21 回滚读取）与 `--mode nonprod`（严禁读取私有/生产配置，缺授权环境明确报 `SKIPPED_NO_AUTHORIZED_ENV`）。
  4. **Windows 受控优雅停机退出码 `0`（`service/uvicorn_runner.py`、`start.ps1`、`service/text_chat_recovery.py`）**：通过 `ManagedUvicornServer` 与 `start.ps1`（保留 UTF-8 with BOM）外层 Win32 控制台信号透传，解决裸 Uvicorn 在 Windows 收 `CTRL_BREAK_EVENT` 返回退出码 `3` 导致 SCM/NSSM 误判异常的问题；受控停机返回 `0`，同时严格保真非法配置（`1`）、数据库不可达/端口占用/单活锁拒绝（`3`）与运行期崩溃（`1`）等非零退出码。
- **兼容与迁移影响**：无新增 DDL 或表结构变更；S3 元数据、`kb_metal_page_report`、`kb_job.operation_options_json.parser` 与会话 Cookie 均保持与 Java 21 基线 JAR 双向兼容；`start.ps1` 保持原有参数与 UTF-8 BOM 契约不变。
- **验证命令与实际结果（均为独立临时 PostgreSQL + 本地回环替身实测，非真实外部环境联调）**：
  - MIMS 游标回归（`unittest tests.test_attachment_migration tests.test_mims_cursor_window -v`）：**7/7 OK**（游标读写 SQL 各 1 次）。
  - S3/MinIO、重建对账、MIMS 视觉索引及 Java 21 回滚互通（`unittest tests.test_attachment_s3_metal_rebuild -v` + 6 套关联回归）：**3/3 OK** 及 **27/27 OK**（Java 21 JAR 直连同库同 S3 成功下载原件并 0 次重调视觉模型复用 `kb_metal_page_report`）。
  - Docling 超时单测与 PDF 双模式脚本（`unittest tests.test_docling_pdf_timeouts ...` + `verify_nonprod_and_pdf_pipeline.py --mode local` + `--mode nonprod`）：单测 **27/27 OK**；`--mode local` **EXIT 0**（3 份真实结构 PDF 6 段耗时、4 类超时/503 故障恢复及 Java 21 JAR 回滚读取全部 PASS）；`--mode nonprod` **EXIT 0**，7 项外部系统因无授权非生产环境全部如实输出 `SKIPPED_NO_AUTHORIZED_ENV`（传入 `config/credentials.local.yml` 被护栏拒绝 EXIT 1）。
  - Windows 优雅停机专项（`unittest discover -s tests -p "test_*graceful*.py" -v` + `verify_uvicorn_graceful_shutdown.py --pg-bin D:/PostgreSQL/bin`）：单测 **19/19 OK**；端到端 **9/9 PASS**（`start.ps1` UTF-8 BOM 与 PS 5.1 AST 0 错误，受控停机退出码 `0`，4 类异常场景全部保留非零退出码）。
- **SQL 性能说明**：单文件上传/下载/预览及 MIMS 游标读写同模板 SQL 均 `<= 2` 次；`POST /api/knowledge-attachment-migrations` 批量采集/重建（`service/attachment_sources.py` `accept()` / `_rebuild_existing()`）与后台 MIMS 按页识读（`service/metal_drawing.py`）沿用 Java 逐件/逐页短事务隔离模式，单批超过 5 件/页时按件/页执行且批量外网下载+S3 写入预计超 5 秒（可在 `accept()` 复用目标库快照并以异步队列分页调度优化）。
- **关联文档与未验证项**：同步更新 [迁移清单](../server-python/MIGRATION.md) 与 [Python 后端说明](../server-python/README.md)。未验证项：7 大企业外部系统（UserHub、SSO、GIMS、MIMS、模型网关、向量集群、Docling）及真实 MinIO 的授权非生产联调、纯矢量 CAD PDF 高清渲染依赖（目标环境可按需评估 `pypdfium2`）、以及真实 Windows 服务管理器（SCM/NSSM/WinSW）宿主注册启停演练。

### 补齐 Python 后端生产装配、修复 OpenAPI 与 Windows 打包、完成 Java/Python 全量生产对照与上线前复验

- **标准启动生产装配（`main:create_app`）**：新增 `server-python/service/deployment_config.py` 与 `server-python/service/knowledge_runtime.py`，在 `server-python/main.py` 自动从部署配置（`NEWPLATFORM_CONFIG_FILE` / Spring YAML / 环境变量 + `DB:<name>` 加密凭证）装配知识库后台索引 worker、LangChain 嵌入与多向量检索后端（支持普通库与自定义向量连接）、投资项目授权客户端（修正 `service/knowledge_extras.py` 对齐真实 GIMS 路由）、UserHub 目录服务、投资外部认证适配器、应急登录受保护凭证及三源附件采集器（实际覆盖 `GIMS PROJECT`、`GIMS GLOBAL`、`MIMS`）。在 `service/agent_runtime.py`、`service/agentscope_bridge.py`、`service/model_resources.py`、`service/knowledge_documents.py` 与 `service/attachment_migration.py` 对齐 Java `AccessService.requireUse`、项目策略跳过工具注册、只读检索/原件下载实时项目权限及定时采集 `star` 主体审计边界。
- **OpenAPI 唯一性、协议契约与 Windows 跨平台 Vue 打包**：为 `controller/external_login.py`、`controller/local_session.py`、`controller/operations_audits.py` 共用路由补齐唯一 `operation_id`（170 操作 0 重复告警）；`service/model_resources.py` 补齐 `AGENT` 顶层 `agentRole`/`invocation` 投射；`main.py` 注册 `StarletteHTTPException` 对齐 Java `AuthenticationFilter`（未登录未知 `/api/*` 返回 `401 UNAUTHENTICATED`，登录后 `404 NOT_FOUND`，非法方法 `405 METHOD_NOT_ALLOWED`）。重写 `web/scripts/package-dist.mjs` 为纯 Node.js 标准库生成 POSIX 正斜杠 `web/dist.zip`，彻底解决 Windows 缺少 `zip` 命令和路径反斜杠问题（原 `web/src/` 与 `vite.config.ts` 未改动）。
- **性能优化与运维/回滚演练**：基于 SQLAlchemy 事件探针定位并修复 `GET /api/resources` 的 N+1 重复查询（`server-python/service/model_resources.py` 批量预取发布快照、作者名与收藏集），28 资源单页查询由 71 条 SQL（136.9 ms）降至 12 条 SQL（93.73 ms，0 重复 SQL）。新增 `scripts/verification/verify_java_python_production_parity.py`（以 `newplatform-server-1.0.0.jar` SHA-256 `3A19AB1EEC8F5F3A7F8383DBFFB398F05CD04D7492404D9F1064AC516CE587A5` 为可追溯基线，7 组生产模块 Java/Python 100% 一致 PASS）与 `scripts/verification/verify_operations_and_rollback_drill.py`（验证存量造数、`pg_dump/pg_restore`、Python 切流、10 并发压测、多实例单活锁、重启恢复、回滚切回 Java 读取 Python 新增数据及 Windows 原生 CLI `Ctrl+Break` 退出码 3 风险）。
- **全量复验与文档更新**：新增 4 套生产装配与契约集成测试，全量复跑通过（Python 122/122、隔离 PG 30/30、既有 Java 对照 9/9、新增生产 Java 对照 7/7、前端 SSE 243/243、Vue `npm run build`、原 Vue 代理回归、3 组迁移专项、4 组优雅停机专项、存量运维演练 7/7，以及原版 Vue 真实浏览器 5 大页面场景零报错验收）。同步更新 [迁移清单](../server-python/MIGRATION.md) 与 [部署说明](../server-python/README.md)，明确列出待非生产授权环境联调的外部依赖清单。

## 2026-12-24

### 修复 AgentScope 流式运行中的 Uvicorn 优雅停机与 SSE 终态冲刷

- **宽限期后台任务排空与上游流清理**：在 `server-python/service/text_chat_recovery.py` 新增 `ChatShutdownRegistry` 并自动挂接宿主 `uvicorn.Server` 宽限期等待入口（早于 Uvicorn 超时强制取消 SSE 请求），在 `server-python/main.py` 与 `server-python/controller/local_session.py` 注册 `TextChat` 与 `AgUiService`。`server-python/service/text_chat.py` 新增 `shutdown_drain` 与进程内事件实时唤醒：宽限期内自然完成的运行保留 `COMPLETED` 与 `run.completed`；截止时仍在运行的任务被主动取消并等待 AgentScope 模型流、HTTP 响应流及工具子任务关闭（`MeteredModel` 单次幂等结算且不再产出增量），持久化唯一一次 `INTERRUPTED` + `SERVICE_SHUTDOWN`，向仍连接可写的 SSE 客户端发送一次 `run.interrupted` 后优雅结束响应，在 `Application shutdown complete` 前清空任务表。同步更新 [迁移清单](../server-python/MIGRATION.md)。
- **回归验证**：新增单元测试 `server-python/tests/test_uvicorn_graceful_shutdown.py`（5 项）与真实 Uvicorn 进程隔离 PostgreSQL 验收脚本 `scripts/verification/verify_uvicorn_graceful_shutdown.py`（覆盖宽限期内自然完成、超时中断且客户端连接、超时中断且客户端提前断开、以及原生 `uvicorn --factory --timeout-graceful-shutdown 2` CLI 信号停机 4 类场景）。复跑全量 Python 单测 **115/115 OK**、`verify_uvicorn_graceful_shutdown.py` **4/4 PASS**、`verify_migration_fixes_e2e.py` **3/3 PASS**、`verify_identity_sql.py` **30/30 PASS**、前端 SSE 检查 **243/243 PASSED**。

## 2026-12-23

### 修复 AgentScope 流式任务关闭资源清理与 `GeneratorExit` 未处理异常

- **根因与分层修复**：定位 `asyncio.run()` 关闭期偶发/复现的 `RuntimeError: async generator ignored GeneratorExit` 源于 AgentScope 2.0.13 并发工具生成器（`_execute_concurrent_tool_calls`）与 `_reply_impl` 未用 `aclosing` 关闭子生成器，且前者在取消/关闭分支再次 `yield`；同时补齐 `MeteredModel.stream` 的 `GeneratorExit` 计量结算、`provider_adapters.py` 的 `aiter_lines` 显式关闭以及 `TextChat.cancel()` / `run_with_agentscope` 的终态立即停流与取消语义保护（不将主动取消改写为 `COMPLETED`/`FAILED`/`INTERRUPTED`）。改动涉及 `server-python/service/agentscope_bridge.py`、`server-python/service/agent_runtime.py`、`server-python/service/provider_adapters.py`、`server-python/service/text_chat.py`。
- **回归测试与复验**：新增 `server-python/tests/test_agentscope_cleanup.py`（6 项回归测试，审计事件循环关闭零未处理异常与零悬挂异步生成器，覆盖正常完成、首增量后取消、子智能体工具中途取消、SSE 客户端断开、上游 502 及工具/委派环异常），并强化 `scripts/verification/verify_migration_fixes_e2e.py` 的取消后无新增量、后续请求与服务日志零 `GeneratorExit` 断言。复跑结果：`compileall` 退出码 `0`、全量单测 **110/110 OK**（零未处理异常日志）、`verify_migration_fixes_e2e.py --pg-bin D:/PostgreSQL/bin` **3/3 PASS**。同步更新 [迁移清单](../server-python/MIGRATION.md)。

## 2026-12-22

### Python 后端标准启动模型装配、`debug`/`projectId` 对齐与 AgentScope/LangChain 接入

- **标准启动默认模型装配**：在 `server-python/service/provider_adapters.py` 新增 `default_text_model`，`server-python/main.py` 的 `create_app()` 默认以 `_UNSET` 哨兵自动装配该适配器（保留 `text_model=None` 的 `503 MODEL_UNAVAILABLE` 与自定义测试注入能力），并更新 `server-python/service/text_chat.py` 使纯 `MODEL` 路径兼容结构化流式块（`thinking`/`text`/`usage`/`tool_call`）。支持按已发布资源配置解析模型版本、`baseUrl`、`chatPath`、自定义头与 `DB:<name>` 加密凭证引用，及可选 `NEWPLATFORM_MODEL_ALLOWED_ORIGINS` 白名单。
- **对齐聊天参数 `debug` 与 `projectId`**：在 `server-python/service/text_chat.py`、`server-python/repository/text_chat.py` 与 `server-python/service/agent_runtime.py` 对齐 Java `RuntimeController`/`RunService`/`AccessService.diagnosticScope` 与 `RunKnowledgeContext.select`：`debug=True` 校验 `EDIT` 权限并按 `FROZEN` 模式以入口草稿+下游发布版执行；`projectId` 支持注入 `project_authorizer` 并输出顶层 `projectId`/`projectKnowledgeResourceId` 投影（剥离内部 `_knowledgeContext`），无权返回 `403 PROJECT_PERMISSION_DENIED`；同一 `clientRequestId` 重放核对 `debug`/`projectId`/`thinkingEnabled`/输入/附件，不一致返回 `409 ACTION_CONFLICT`。
- **接入 AgentScope 2.0 与 LangChain**：新增 `server-python/service/agentscope_bridge.py`（`agentscope==2.0.13` 原生 `Agent`、`ReActConfig`、`Toolkit`、`FunctionTool`）承担已发布智能体多步对话与受控只读工具执行循环；新增 `server-python/service/langchain_embeddings.py`（`langchain-openai==1.8.11` `OpenAIEmbeddings`）并在 `service/local_knowledge_index.py` 与 `service/provider_adapters.py` 承担文本向量化、维度校验、批处理与索引换版。更新 `server-python/requirements.txt`、`server-python/README.md` 与 [迁移清单](../server-python/MIGRATION.md)。
- **修复回环脚本受系统代理干扰导致 `502` 并完成全量复验**：查明上次 `--workflow-java` 合成登录 `502` 由 Windows 系统代理（`127.0.0.1:7897` + `127.*`）与 `httpx.Client` 默认 `trust_env=True` 及 `ready()` 未检 `200` 引起；修复 `scripts/verification/verify_workflow_http.py` 与 `verify_frontend_e2e_success.py` 回环客户端后，复跑全部验证通过：Python 单测 **104/104**（原 97 + 新增 7）、隔离 PostgreSQL **30/30**、Java/Python 同样本回环对照 **9/9**、前端 SSE 检查 **243/243**、原 Vue 代理回归 **PASS**，以及新增 `scripts/verification/verify_migration_fixes_e2e.py`（标准 `start.ps1` + 原 Vue 代理 + 回环模拟上游）**3/3 PASS**。真实外部 LLM/嵌入服务、真实向量集群与浏览器 DOM 渲染留待具备联调环境后验证。

### Python 后端独立验收

- 在 [迁移清单](../server-python/MIGRATION.md) 记录独立复跑的 Python 单测、前端 SSE、构建结果和替换阻断项。此次只记录验收结果，兼容性与运行配置无变更。隔离数据库及页面端到端验收状态见清单。

## 2026-12-09

### Python 聊天两步本地只读业务工具调用

- 在 `server-python/service/text_chat.py` 接入本地只读业务工具调用循环，并通过 `controller/text_chat.py`、`controller/local_session.py`、`main.py` 显式透传 `local_tools` 与 `max_tool_rounds`（默认 4 轮，未配置时保持原有纯文本流式行为）。新增固定计算工具 `fixed_calculation_tool` 与合成知识库检索工具 `knowledge_search_tool`，沿用既有知识库 `USE` 权限及已发布校验、Draft 2020-12 参数校验与轮数上限限制。同步 [迁移清单](../server-python/MIGRATION.md)。
- 新增隔离单元测试 `server-python/tests/test_chat_tools.py`，运行 `$env:PYTHONPATH='server-python'; python -m unittest discover -s server-python/tests -v` 共 26/26 项全部通过（覆盖模拟模型两步顺序工具调用、流式增量回复、历史保存、知识库权限拒绝、参数校验拒绝与超轮数拒绝）。未连外网或真实库、未运行任意脚本、未改动现用 Java 后端。

## 2026-12-07

### 模拟登录页展示演示账号

模拟登录表单上方显示本地演示账号和密码，方便开发环境手动登录。

### 修复 Windows PowerShell 解析 Python 启动脚本

- 将 `server-python/start.ps1` 保存为带 BOM 的 UTF-8，修复 Windows PowerShell 5.1 将中文提示误读为脚本语法的问题。启动参数和流程沿用原约定。同步 [Python 后端说明](../server-python/README.md)。
- 用 Windows PowerShell 5.1 和 PowerShell 7 的 `Parser.ParseFile` 验证脚本，无解析错误。此次未执行启动命令。

## 2026-12-04

### Python 通用运营审计与 CSV

- 迁移运营审计列表、详情、CSV 下载、MCP 审计读取和只读链校验，保留管理员及本人范围、可选分页、时间边界和明细权限。候选后端新增同路径实现，Vue 调用接口沿用原约定。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 的隔离回归验证日期、排序、空结果、分页、越权、脱敏、公式防护和下载范围；带 `--workflow-java` 的两端 HTTP 对照通过管理员和普通员工的列表、详情权限及 CSV。全量导出在内存组装，真实历史数据量下未做耗时和峰值内存实测。

### Python API Key 普通聊天与工作流

- 开放 Bearer 密钥访问既有普通聊天与工作流入口，复用会话隔离、资源包 USE 权限和 SSE。运行与文本调用账本保存 Key 和请求关联。只提供增量时用量记为 UNKNOWN。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 完整回归通过，覆盖普通聊天、工作流、越权、重放、过期、撤销和用量关联。带 `--workflow-java` 的独立回环对照也通过，覆盖 API Key 工作流终态、输出、运行审计关联与撤销。文本聊天仅验证 Python 模拟模型，实际 token 结算、通用运营审计、Vue 与多进程验收待补。
- 新增运行侧资源授权查询在创建会话、接收运行和开始执行时各核验一次。文本模型每次调用新增一条账本 INSERT。生产负载耗时未测。

### Python API Key 管理与开放调用审计

- 迁移原有密钥管理接口，包括轮换、有效期、资源包和墓碑，增加受限的资源详情认证及开放审计分页与用量汇总。明文只出现在单次创建/轮换响应。同步 [迁移清单](../server-python/MIGRATION.md)。
- 隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 覆盖失效、越权、列表脱敏、用量关联和关系写入故障回滚。带 `--workflow-java` 的独立回环进程对照覆盖密钥管理生命周期。未连接真实模型、服务或现用库。开放执行、通用运营审计、Vue 和多进程验收仍未完成。
- 请求列表及汇总采用 SQL 聚合和分页；对包含超过五项新增或需重新校验资源包的密钥，每包可能超过五次重复同模板读取。可迁移批量包元数据和依赖投影，未测真实负载耗时。

### Java/Python 普通工作流回环接口对照

- 新增隔离 HTTP/SSE 对照入口，运行独立 Java 和 Python 测试进程，使用同一合成工作流输入。Python 补并行人工待办，与 Java 对齐取消及超时后保留等待节点快照的行为。同步 [迁移清单](../server-python/MIGRATION.md)。
- 对照命令 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java <Java 21 可执行文件>`，覆盖版本、节点结果、条件、汇合、审批重放、超时和取消。未执行真实工具、生产服务或 Vue 验收。性能沿用节点逐事件 SQL 的既有记录。

### Python 普通工作流人工等待超时

- 新增生命周期超时扫描。使用 PostgreSQL 到期时间和运行锁，持久化 TIMEOUT 与一次 INTERACTION_TIMEOUT 终态，遵循 Java 的 SSE 及审计边界。同步 [迁移清单](../server-python/MIGRATION.md)。
- 隔离 HTTP/SSE 专项 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 覆盖未到期、重建应用、竞争、重复扫描、同一运行多个已到期待办及事件续读。待办并行生成、Java 同样本 HTTP 和实际 Vue 尚未验收。
- 每轮最多扫描一百条。如果超过五个独立运行同时到期，运行锁和终态 SQL 逐运行执行，同模板超过五次。可以批量预分组候选，再按运行加锁处理；未测正式负载。

### Python 普通工作流人工等待和审批恢复

- 迁移 HUMAN 节点与既有交互响应端点。保存等待状态、固定版本、人工输出和事件，保留 Java 原有所有者授权，并于恢复重验 USE。并发响应只接受第一笔提交，审批结果用于后续条件分支。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过隔离 PostgreSQL 和 HTTP/SSE，覆盖重建应用恢复、跨用户、当前授权、并发幂等、批准与拒绝、取消及审计。未使用生产服务。独立审批人配置、后台超时终结和 Java/Vue 对照未实现或验收。
- 单次响应查询与写入的同模板调用未超过五次；工作流节点写入和 SSE 轮询的既有性能限制仍适用。未测真实负载。

### Python 工作流节点详情和并行汇合

- 运行详情、运行分页和取消响应加入 Java 原有节点投影。纯数据流程按就绪批次并发并等待前驱，持久化状态与事件同事务。同步 [迁移清单](../server-python/MIGRATION.md)。
- 隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0，覆盖分支同时运行、汇合、分页、失败、取消和终态。未接外部服务或改现用配置。人工审批、Java HTTP 同样本、多进程负载验证仍待完成。
- 节点读取单页批量执行；运行中超过五个状态变更时，写入模板仍逐事件重复超过五次，可按就绪批次批写并保持事件序号。未测真实负载。

### Python 普通纯数据工作流草稿、发布与运行

- 接入 WORKFLOW 草稿、编辑、发布和历史。定义、节点、边存入 Java 原 PostgreSQL 表。运行按发布版本读取定义，经平台 SSE 输出节点与运行事件。支持字段映射、条件分支和纯数据合流。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 在隔离库通过，覆盖草稿与固定快照、版本冲突、循环拒绝、发布与审计同事务回滚、两种条件结果、节点运行状态和越权拒绝。未调用外部工具、真实模型或执行上传内容。
- 节点按拓扑顺序调度。超过五次节点状态更新后，同一持久化与 SSE SQL 模板累计超过五次，可为同批就绪节点合并持久化写入，同时保留事件序列。未测正式负载。真实并行、人机交互、非纯数据节点、Java 和 Vue 对照仍待完成。

### Python 会话目录、附件引用和中断续读

- 增加会话改名、置顶和删除。文本运行接受已获权的附件引用，读取历史时按当前权限筛除不可读原件。配置文本模型后恢复本 Python 实例未结束的运行，保留已持久化部分输出。同步 [迁移清单](../server-python/MIGRATION.md)。
- 隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过，覆盖会话操作、越权拒绝、附件权限变化和 SSE 中断事件续读。未调用模型或执行附件。Java 同样本 HTTP、附件内容解析、工作流及真实运行验证未完成。
- 单次运行关联超过五个附件时，附件授权会重复读取同一 SQL 模板超过五次。历史也按附件加载，可批量读取文件元数据并批量计算共享范围。未测业务量级耗时。

### Python 普通文本聊天和原格式 SSE

- 迁移 Python 本人会话、消息与运行读取，按已发布模型受理文本和保存消息、事件及终态。增加异步模型注入、幂等请求和事件游标，支持失败与取消保存部分输出。同步 [迁移清单](../server-python/MIGRATION.md)。
- 隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过。模拟模型覆盖增量、结束、历史、失败、取消和跨用户隔离。未连接真实模型或修改 Java/Vue 默认配置。真实 AgentScope、重启恢复、全事件 HTTP 对照与前端仍待验收。
- 每个增量单独写事件和序号，超过五个增量时同一写入模板会重复超过五次。无新事件时按短间隔轮询，连接等待也会重复读取。可按短时窗口批写连续增量并用数据库通知唤醒订阅，同时保留续读。未测正式负载。

### Python 知识库持久化认领与模拟向量归并

- 知识任务独立提交 RUNNING 状态并用 PostgreSQL 会话锁排除重复处理。超时后的任务再次认领时复核当前版本。向量候选与数据库活动代际和空间范围交叉检查。同步 [迁移清单](../server-python/MIGRATION.md)。
- 隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过，使用固定嵌入和内存向量替身，验证失败重试、认领锁互斥、过期恢复以及即使向量仍返回旧候选也不会泄露旧原文。未使用真实模型、向量库或现用服务。真实外部清理、长时间多进程压测和 Java HTTP 对照仍待完成。
- 单轮超过五项时，加锁、认领与状态收尾仍各自执行超过五次同模板，可按数据库批量预筛选后分 worker 处理；每个活动任务保留所需的会话锁。未测业务量级端到端耗时。

### Python 知识库异步任务与检索入口

- 增加可注入的任务轮询、任务分页查询、文档与任务重试、知识检索和管理审计。离线关键词只读当前活动来源，同来源重试在新代成功时再清理旧离线代。同步 [迁移清单](../server-python/MIGRATION.md)，默认启动与 Java/Vue 配置未改。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0，隔离 HTTP 覆盖后台处理、失败状态与错误码、重试、搜索、换版与删除后的可见性。未启用真实向量或模型。持久 RUNNING 认领、崩溃恢复、固定模拟向量、正式向量集成和 Java 对照仍待完成。
- 轮询逐任务加载状态，单轮超过五个任务时同一模板超过五次。可批量认领任务 ID，再按文档串行处理与记录结果。未测业务量级耗时。

### Python 知识文档版本写入和离线索引验证

- 迁移知识空间文档绑定、换版和删除，沿用原 HTTP 接口、EDIT/原文权限、固定文件来源、管理审计和任务持久化。换版与索引任务同事务，删除立即隐藏文档和切片并保存清理任务。保留既有数据库结构和默认配置。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。使用真实 Python 上传 HTTP 获得文件，验证绑定、读取、历史、个人与知识库授权、处理中冲突、任务插入故障回滚、删除和审计。以任务显式驱动离线 UTF-8 解析、GENERAL 切片和关键词检索，验证激活版本与逻辑删除边界。未调用外部服务或执行文档。
- 普通路径的写入模板每次执行一次。跨库共享原文的校验仍可能逐库进行，关联超过五个知识库时会超过五次同模板读取，可批量取目录和配置。未测业务量级耗时。FastAPI 自动任务处理、生产模型和向量索引、完整旧代补偿快照及 Java HTTP 对照未完成。

### Python 普通知识库和数据库原文接口

- 迁移普通知识库草稿、发布、详情及历史，校验切片配置并冻结模型依赖。提供知识空间文档和文件版本的只读分页，支持 UTF-8 文本类上传、纯文本预览与数据库原文下载。沿用文件私有权限及审计。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 的隔离 HTTP 测试覆盖发布冻结、文档筛选、跨空间拒绝、数据库下载、私有文件隔离、普通文件上传和文件入口写入失败后的原子回滚。知识文档记录使用合成测试种子，未运行解析与向量处理。
- 有权限检查的下载可能逐知识库读取目录和配置。如果一个原件关联超过五个知识库且靠后的知识库才授予访问，同一模板可执行超过五次，可批量读取候选库配置和动作。深层目录上传也会逐段查询父目录。未测业务量级耗时。文档绑定写入、删除、索引检索、项目策略、非文本和 S3 尚未完成。

### Python 脚本与技能包上传、读取和发布绑定

- 迁移脚本 multipart 固定版本上传、技能 ZIP 导入、清单、只读文件预览和原包下载。沿用 PostgreSQL 的不可变正文与包元数据、EDIT/VIEW 权限、资源锁和发布版本。正文、元数据、草稿绑定及维护审计同事务写入。增加 `python-multipart` 依赖，未调整 Vue、部署配置或数据库结构。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离库验证 SHA-256、精确下载、越界 ZIP 拒绝、仅 USE 时原文拒绝、跨资源版本拒绝、新草稿独立于已发布包及审计故障回滚。测试只传入合成文件，不执行上传内容。Java HTTP 实例同样本对照、知识库文件、部署和执行验收未完成。
- Skill 上传批量写入文件元数据与内容。历史技能包若有超过 5 个元数据缺失大小的文件，清单回退逐文件读取，会执行超过 5 次同模板正文查询。可按内容键批量查询正文大小并保留完整性检查。未测业务量级耗时。

### Python 普通 HTTP 工具与固定包资源发布

- 将原资源草稿、详情、发布和版本扩展到普通只读 HTTP 工具，以及引用既有固定包的 SCRIPT、SKILL 元数据。新增 Draft 2020-12 校验依赖，校验只解析文档内引用。采用现存类型化定义表，沿用固定依赖、权限与事务审计。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 HTTP 回归覆盖恶意外部引用拒绝、输入默认值检查、非法输出 Schema、非只读拒绝、依赖冻结、配置历史、审计回滚及固定包归属校验。包均为合成数据库记录，未访问真实地址或执行文件。
- 普通工具与包型资源复用现有依赖遍历，超过 5 个依赖仍可能对同模板执行超过 5 次，可按资源及版本批量读取。未测业务量级耗时。实际包上传、内容核验、工具调用、其他工具类型和 Java HTTP 对照仍待迁移或验收。

### Python 资源包分发与撤权

- 迁移资源包列表及增改删、个人与组织授权、组织批量分配、授权查询和撤权。新增模型详情的授权投影，只有 USE 时隐藏配置。有多个独立授权来源时，撤销单条不影响其余来源。同步 [迁移清单](../server-python/MIGRATION.md)。未改数据库结构、Vue 或现用服务。
- 隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过。覆盖已发布 MODEL 的固定依赖、个人与组织继承分发、菜单与权限的即时变化、资源包版本冲突、删除、批量原子性和审计失败回滚。同样本 Java/Python HTTP、实际 Vue、非 MODEL 和大规模数据未验收。
- 性能：列表页本轮先过滤后在应用内分页，页内超过 5 个包会执行超过 5 次同模板受众查询。批量授权超过 5 个组织时，组织校验、单项授权写入和链式审计均超过 5 次同模板 SQL。可迁移 Java SQL 分页及批量受众投影，批量校验主体与写入关系，同时维持审计顺序。尚未测正常业务规模端到端耗时。

### Python 模型资源草稿、发布与不可变版本

- 迁移 `MODEL` 的创建、编辑、发布和版本历史四个接口。依赖保存确切的已发布版本和版本行 ID，草稿编辑独立于历史快照。共享发布重新校验受众范围及依赖权限，发布成功和审计同事务。同步 [迁移清单](../server-python/MIGRATION.md)。既有 PostgreSQL 结构、Vue、默认后端和部署配置未改。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。验证了版本冲突、历史分页、旧依赖保持固定、协作者权限拒绝、审计故障的回滚以及既有身份回归。Java HTTP、历史数据兼容性、其他资源类型及资源包分发和撤权接口未验收。
- 性能待办：草稿保存和发布有逐依赖查询。绑定超过五个依赖时，目录加载同一 SQL 模板执行超过五次，图遍历也会按节点读取版本和依赖。可按候选资源 ID 批读目录，再逐层批读固定版本和依赖；本轮未测正常业务规模端到端耗时。

## 2026-12-03

### Python 投资身份批量预绑定与配置审计回滚

- 迁移 `POST /api/admin/auth/investment/identities/bind`，复用真人管理员、连接器锁和管理操作审计。批次一次匹配候选，一次写入可绑定账号，保留逐项冲突、跳过和幂等响应。预绑定记录沿用现有首次登录标记。同步 [迁移清单](../server-python/MIGRATION.md)，未修改数据库结构、Vue 和生产配置。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。使用隔离 PostgreSQL 验证预绑定 HTTP 与真实首次登录链路，比较 Java MyBatis/Python 在同批合成样本绑定前后的查询结果。触发入口配置审计写入失败后，新增项不落库，已有入口保留原状态和版本。
- 候选匹配和绑定各最多执行一次 SQL。审计仍沿用现有组织写入逻辑，操作者关联超过五个组织时会逐条执行超过五次同模板审计组织写入，可改为单语句批量插入。未测常态端到端耗时。Java/Python 同样本 HTTP、真实部署和资源发布切片尚未验收。

### Python 外部认证配置管理

- 迁移管理员认证元数据、同步顶级组织、连接器、登录入口、登录审计和配置审计查询。连接器和入口支持原 URL 写入，并在同一事务保存配置及审计。业务凭证与协议字段继续由适配器管理。同步 [迁移清单](../server-python/MIGRATION.md)。数据库结构及外部接口路径沿用 Java。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 PostgreSQL 和 Python HTTP 覆盖管理员限制、非法凭证字段、非法校验地址、未接入适配器拒绝、根组织创建、版本冲突、配置快照及入口停用立即生效。查询列表各执行两次 SQL，写入同一模板单次最多一次。测试未测常态端到端耗时。
- 本次未执行 Java/Python 同样本 HTTP 对照、审计写入故障注入和真实部署联调。投资批量预绑定、资源发布与分发仍待迁移。未改 Vue、默认代理或部署。

### Python 投资票据签名、Cookie 兑换及预绑定首次登录

- 移植投资专属同源签名和实时 Cookie 查人协议，出站去除 `NP_SESSION`，按业务响应恢复完整组织链。新增 `POST /auth/ticket/investment/exchange`，返回 204 并设置独立安全 Cookie。识别预绑定的首次登录标记，只在没有角色且不存在历史成员分配时补默认角色。新增显式启用的 Python 环境装配，缺配置拒绝认证。同步 [迁移清单](../server-python/MIGRATION.md) 和 [配置说明](../server-python/README.md)。
- Python `unittest` 19 项通过，覆盖两种出站协议签名、Cookie 清理及跨源拒绝。`python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0，合成签名、回环上游及隔离数据库中，验证 204、映射到预绑定人员、首次成员授予及撤权历史保留。Java `ExternalAuthProbe` 通过 191 项，使用内存持久化和合成/回环上游；这两套验证尚未对同一隔离数据库执行 Java/Python HTTP 逐项对照。未触碰业务环境、真实凭证或默认代理。认证配置管理、真实代理和 Vue 验收仍待完成。

### Python 一次性外部票据登录

- 接入 `GET/POST /auth/ticket/{entry}`、站内跳转白名单、按业务标识显式注入的校验适配器、外部组织与身份映射及独立平台会话。成功时票据摘要、映射、会话和登录审计同事务；已有会话的沿用和失败有独立审计。默认注册表为空，启动脚本关闭查询串访问日志。同步 [迁移清单](../server-python/MIGRATION.md) 与 [配置说明](../server-python/README.md)。未改原 Vue、数据库结构或现用服务。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 PostgreSQL 经 Python HTTP 验证 303、安全 Cookie、八小时会话、独立用户、会话沿用、过期和重放拒绝、源映射撤权、失败后摘要回滚及三类审计。只注入合成适配器；未调用真实上游和凭证。未验收 Java HTTP、实际投资签名及 Cookie 兑换、配置管理和预绑定首次登录。
- 性能：首次登录补齐超过 5 个新外部组织时，会超过 5 次执行同模板组织或映射写入，未测端到端耗时。可批读已知映射并按父子顺序分批写入，保留根绑定校验与同一事务。

### Python 人员刷新与外部票据边界

- 接入 `POST /api/identity/users/{id}/refresh`，复用目录同步和现有用户投影。处理本地管理员、目录人员及现有外部来源的可用状态，并记录独立操作审计。新增外部认证标准结果解析和事务内票据摘要消费，分别拒绝过期与重放。同步 [迁移清单](../server-python/MIGRATION.md)，未改前端、表结构或默认服务。
- `python -m unittest discover -s server-python/tests -q`（`PYTHONPATH=server-python`）18 项通过。`python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0，独立 PostgreSQL 验证人员刷新及审计、票据过期拒绝、重放拒绝和事务回滚后可重试。未完成外部票据入口、业务适配器、HTTP 签发、配置装配或 Java/Vue 端到端对照。未读现用凭证、访问业务库或重启现用服务。

### Python 远端人员搜索和全量同步

- 接通 `GET /api/identity/users?source=userhub` 和 `POST /api/identity/users/sync`。搜索使用服务端组织范围，验证每页后同步。全量按 100 条分页，核对总数、条数及重复 ID，以页为事务单位提交，保留前页和未出现用户。沿用独立操作审计。同步 [迁移清单](../server-python/MIGRATION.md)，默认配置和 Vue 不变。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。回环合成目录和临时 PostgreSQL 验证远端搜索的范围与重复拒绝、全量权限拒绝、跨页重复、先前页保留、跳过缺标识及缺部门记录、缺席人员保持启用和审计。未执行 Java HTTP 对照、真实目录或外部票据签发。
- 性能：搜索写回或全量同步遇到超过 5 名有效人员时，按人员逐条执行的主体验证和 UPSERT 等同模板会超过 5 次，每页最多 100 人。可按页批量读取状态和主体、批量写入有效人员及关系，再保留同一页事务。未实测大目录端到端耗时。

### Python 人员列表与组织全量同步

- 迁移本地人员查询的数组和分页响应、组织范围、关键字、角色及状态筛选；迁移管理员组织全量同步，整批验证后按目录锁提交，只标记本批次缺席的用户中心组织，并在业务结束后写审计。同步 [迁移清单](../server-python/MIGRATION.md) 和 [配置示例](../server-python/README.md)。未启用真实目录，没有修改 Vue、业务库或默认服务。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 HTTP 验收覆盖人员分页与角色筛选、组织越权拒绝、非管理员同步拒绝、空或缺父快照保留数据、成功快照标记缺席、外部来源组织不受影响及成功/失败审计。未执行 Java HTTP 全量对照；人员全量同步、远端人员搜索、外部票据签发及生产配置装配仍待迁移。
- 组织全量同步超过 5 个部门时，同一 UPSERT 模板执行超过 5 次。未实测大目录耗时。可在整批验证后批量 UPSERT 部门，并在同一事务按批次执行一次缺席标记。

### Python 本地组织目录和人员回显

- 增加 `GET /api/identity/organizations`、`GET /api/identity/organizations/lookup` 和 `GET /api/identity/users/lookup`。组织查询按当前用户可见子树分页或回显，并补充真实祖先路径；人员回显按 ID 批量读取本地投影。同步 [迁移清单](../server-python/MIGRATION.md)，不修改 Vue、表结构和默认服务。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 PostgreSQL 的 HTTP 验收覆盖分页、祖先路径、拒绝越权回显、非法分页、人员回显的顺序、去重、缺失过滤和角色投影。未执行 Java HTTP 逐字段对照。人员全量列表、人员及组织全量同步、外部票据签发未实现。

### Python 用户中心 HTTP 适配与本地应急登录

- 增加用户中心查询协议适配：请求字段、JSON 包装、可注入 Bearer 凭证、超时和上游状态映射；和 Java 查询一样不自动重试。补查陌生部门及上级时先完成外部查询，再按目录锁在同一事务保存部门和用户。增加应急登录口令摘要校验、传输限制及一小时会话。默认装配仍未配置外部地址或账号。同步 [迁移清单](../server-python/MIGRATION.md)。
- 本地测试共 14 项通过。隔离 PostgreSQL 脚本退出 0，使用回环 HTTP 替身覆盖目录登录、部门链补查、缺失与停用部门、分配及撤权；合成应急账号验证非 HTTPS 拒绝、坏口令、Secure/HttpOnly Cookie、注销和撤权后拒绝。没有访问生产目录或写业务库。
- 限制：未迁移目录管理入口、全量同步、Java 配置与凭证装配、应急日志对照和外部票据签发。应急 HTTPS 用测试客户端模拟，未做真实 TLS 或代理部署验收。部门缺失且连续补查超过 5 层时，同模板组织查询可超过 5 次，每层最多还触发一次上游查找；未测隔离外时延。可先批读本地祖先，只有缺失节点才向目录查询，或在上游支持时批量取得祖先链。

### Python 合成目录登录及目录人员角色分配

- 增加可注入的目录查询适配器，支持精确账号或 ID 解析、已有部门归属、本地资料同步和默认成员角色。目录人员分配先刷新主体，再执行原事务内分配和审计。默认应用没有启用外部查询，不改生产配置、数据库结构或前端。同步 [迁移清单](../server-python/MIGRATION.md)。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 PostgreSQL 用合成目录经 Python HTTP 验证错误密码和账号不存在、登录、拒绝非管理员分配、管理员分配、会话实时撤权、注销及授权审计。针对单个人员同步的 SQL 模板各执行一次，未实测端到端耗时。真实 UserHub HTTP、未知部门补查、目录管理入口、Java HTTP 写基线、应急登录和外部票据待迁移或对照。

### Python 角色写入的资源依赖转授

- 参照 `AccessService.requireBundleTransfer`，管理员角色保存与分配检查纯菜单规则、当前资源状态和冻结发布依赖。停用、删除、未发布、环路、深度或冲突版本沿用 Java 错误。在同一角色写入内缓存资源与已校验的根依赖图。同步 [迁移清单](../server-python/MIGRATION.md) 和 [Python 说明](../server-python/README.md)。没有调整前端、默认后端或业务库。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 PostgreSQL 上经 HTTP 验证有效资源转授、停用依赖拒绝、失败后版本与链头不变，并检查成功审计中的新增资源和受众。回归角色写入、分配和撤销通过。Java HTTP 与其审计校验器未执行，异常依赖形态尚未逐一实测。
- 性能：宽依赖图中访问 6 个以上不同资源或发布版本时，同模板资源、版本或依赖查询可分别超过 5 次，端到端耗时未测量。可按层批量读取并继续保持版本冲突及循环校验。此实现只服务管理员角色写接口，普通主体资源授权并集及企业目录人员分配待迁移。

### Python 角色资源包与分配写入

- 加入角色资源包绑定、审计快照及分配受众。实现本地用户分配、组织批量分配和撤销，角色写入与审计链提交保持同一事务。新增真实资源依赖转授和目录用户新增分配继续拒绝。同步 [迁移清单](../server-python/MIGRATION.md) 与 [Python 后端说明](../server-python/README.md)，前端、默认后端和生产配置未改。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。隔离 PostgreSQL 上实际请求 Python HTTP 路由，已分配角色纯菜单更新及受众快照、单个分配、重复分配冲突、批量部分失败全量回滚、正常批量分配和撤销审计均通过。未跑 Java 写接口与审计链校验器对照，也未复跑 Vue 工作台。
- 性能边界：批量分配超过 5 个有效组织时，同模板的组织查询、分配插入和审计写入分别超过 5 次，当前上限 100，未实测端到端耗时。可按组织 ID 一次批量读取，分配使用多行插入，同一事务按输入顺序计算摘要并分批落审计，只更新一次链头。

### Python 无资源包角色创建与更新

- 增加 `POST /api/roles` 和 `PUT /api/roles/{id}` 的无资源包、无既有分配范围。沿用管理员校验、编码不可变、版本冲突及系统管理员角色保护。写入和成功审计链追加处于同一事务；超出范围的写入拒绝提交。同步 [迁移清单](../server-python/MIGRATION.md)，没有修改 Vue、数据库结构或部署入口。
- `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。独立临时 PostgreSQL 合成数据通过创建、更新、重复编码、旧版本、审计链连续追加及审计失败回滚。尚未与 Java HTTP 及 Java 链校验器对照角色写入；资源包转授、受众快照、角色分配和撤销未迁移。未写入业务库，也未切换默认后端。

### 身份迁移的隔离 PostgreSQL 验收

- 新增 `scripts/verification/verify_identity_sql.py`。脚本独立初始化临时 PostgreSQL 数据目录，校对连接实例，使用合成样本执行，结束后停止临时进程。同步 [迁移验收清单](../server-python/MIGRATION.md)。原应用、前端、默认数据库和部署不变。
- Windows 下用 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 退出 0。Python HTTP 首次管理员登录、会话与注销、撤权后登录及角色访问拒绝通过；Java MyBatis 与 Python 外部来源 SQL 4 项一致。未运行 Java 首次登录 HTTP 对照，也未实现角色写入和审计、企业目录、应急及外部票据入口。

### Python 通用会话身份读取与来源撤权检查

- 会话按记录所属用户读取实时身份。依据 Java MyBatis 查询加入连接器、入口、外部身份及外部用户可用性条件，保留过期和服务身份拒绝。同步 [迁移清单](../server-python/MIGRATION.md)，未修改 Vue、数据库结构或部署配置。
- `python -m unittest discover -s server-python/tests -v`（`PYTHONPATH=server-python`）退出 0，11 项通过，含 4 个合成会话场景。未连接现有库执行写入或调用外部服务；新增 SQL 未在隔离 PostgreSQL 上做 Java 对照。签票、目录登录、应急入口和角色写入仍待迁移。

### Python 员工导航菜单

- 后续验证：在 Linux 上用一次性 PostgreSQL 16.2 及合成样本对照 Java MyBatis 与 Python SQL，6 个场景通过，覆盖个人授权、组织继承、直接组织、无组织、所有权与撤权/停用。复跑脚本为 `scripts/verification/verify_navigation_sql.py --pg-bin <PostgreSQL bin>`（前置 Python、SQLAlchemy、psycopg）。未启动原 Java 与 Vue 做完整端到端验收，也未接触现有业务数据库。
- 迁移 `GET /api/navigation` 的普通员工菜单计算，与 Java 源码中的资源包授权、组织范围、资产所有权、创建资格和目录顺序对照；管理员菜单不变。普通员工菜单输入使用一条只读 SQL，不修改表结构、前端或启动默认值。
- 在 `server-python` 下运行 `python -B -m unittest discover -s tests -v`，7 项测试通过，其中 HTTP 测试使用替身代替会话与数据库连接。Windows 临时 PostgreSQL 未能初始化，因此真实数据库里的授权和撤权，以及原 Vue 的端到端验收均未执行。未读写现有数据库。

### Python 角色分配读取

- 迁移 `GET /api/role-assignments` 的本地管理员读取路径，保留角色及主体筛选、时间字段和顺序。同步 [Python 后端说明](../server-python/README.md)。前端与表结构未变。
- `python server-python/verify_local_session.py` 退出 0，无筛选及按角色和主体组合筛选的响应与 Java 一致，登录和注销回归通过。未验证带组织分配的样本或非管理员拒绝分支，分配写入及其他身份入口仍待迁移。

### Python 本地管理员首次引导

- 增加本地管理员资料和基础角色初始化，依赖现有数据库种子。沿用 Java 事务锁键，检测管理员角色分配历史，已撤销的管理员分配不重新创建。同步 [Python 后端说明](../server-python/README.md)，前端和表结构未变。
- 本机运行 `python server-python/verify_local_session.py` 退出 0，已有管理员登录、菜单、角色列表和注销通过。没有重置现有账号，空库首次创建和历史撤权分支未实测；目录身份、应急登录及外部票据仍待迁移。

### Python 管理员角色列表

- 迁移 `GET /api/roles` 的本地管理员读取路径。按现有权限检查管理员身份，角色仓库通过一条目录 SQL 读取角色、能力、资源包及动作，保留 Java 排序。前端与数据库结构未变。同步 [Python 后端说明](../server-python/README.md)。
- 本机 PostgreSQL 上执行 `python server-python/verify_local_session.py`，Java 与 Python 的角色列表完整 JSON 对照通过，登录、菜单和注销回归通过。未验证非管理员权限响应及耗时，角色写入、分配和撤销接口尚未迁移。

### Python 本地管理员菜单

- 增加 `GET /api/navigation` 的本地管理员分支。使用当前会话重新读取有效角色，再返回与 Java 匹配的完整管理员菜单目录和有序菜单标识。同步 [Python 后端说明](../server-python/README.md)。前端与表结构未变。
- `python server-python/verify_local_session.py` 对照 Java 与 Python 的本地登录、完整管理员导航 JSON 和注销，退出 0。未复跑浏览器验收；普通成员菜单、角色管理及其他登录入口仍待迁移。

### Python 本地身份读取组织及继承角色

- 参照 Java 用户查询的有效组织与角色条件，在 Python 本地会话路径读取有效直属组织，合并个人角色、直属组织角色和上级组织的子树角色。未修改前端、接口结构或数据库表。同步 [Python 后端说明](../server-python/README.md) 和[迁移清单](../server-python/MIGRATION.md)。
- 本机 PostgreSQL 执行 `python server-python/verify_local_session.py`，退出 0，返回 `LOCAL_SESSION_PARITY_PASS`。现有 `star` 用例通过，尚未使用带组织分配的数据验证继承分支或做接口耗时基准。角色管理、菜单及外部登录待迁移。

### Python 本地登录的 Vue 联调

- 使用原 Vue 源码启动临时 Vite `15175`，代理到 Python `18082`。浏览器验证本地账号登录、刷新后保持身份、退出后回到登录页。Python 日志确认登录、当前身份和注销均返回 HTTP 200。
- 菜单、会话列表、运行列表和可用模型查询仍返回 404，对应模块待迁移。关闭了两套临时验证进程，原工作台健康状态为 `UP`。未修改应用代码、前端配置或数据库结构。参见 [迁移清单](../server-python/MIGRATION.md)。

### Python 本地账号登录、会话查询和注销

- 增加 Python 的本地登录、当前身份和注销路由。复用现有账号和表，按 Java 约定保存会话令牌摘要、设置或清除 Cookie，并检查用户和会话状态。同步[启动与验证说明](../server-python/README.md)和[迁移清单](../server-python/MIGRATION.md)。前端及数据库结构未变。
- 在本机开发库用 `python server-python/verify_local_session.py` 对照 Java HTTP 服务和 Python FastAPI 测试客户端。未登录、缺少密码、错误密码、成功登录、Cookie、查询当前身份、注销和注销后拒绝均通过。验证会话已注销。
- 范围限于预先初始化且直接分配角色的 `star`。未迁移首次管理员引导、组织继承、目录用户、外部票据及 API Key。本轮未切换 Vue 代理或验证完整浏览器工作台。

### 按完整业务链组织迁移顺序

- [迁移清单](../server-python/MIGRATION.md) 将 29 个实现单元组织为 7 批业务链，补充每批可操作的验收条件，并区分已验证和待迁移的范围。
- Python 后端加入请求标识中间件，正常的公开接口响应增加与 Java 一致的 `X-Trace-Id`、`X-Request-Id`。用同一个公开契约脚本分别验证 Java 18081 和 Python 18082，各 2 项通过，包括 UUID 格式和 JSON。未迁移统一错误响应或登录业务，前端与表结构未变。

### 按业务单元拆分 Python 迁移

- 增加[分模块迁移与验收清单](../server-python/MIGRATION.md)，核对现有 25 个 Controller、运行组件与专项验证目录，拆成 29 个可独立对照的单元。Python 目录入口已同步。未修改接口、前端、数据库或运行配置；清单中的待迁移项没有实施。

### Python 身份数据访问的本机集成验证

- 候选服务和身份验证脚本共用本地数据库配置。新增 `server-python/verify_identity.py`，同步 [Python 后端说明](../server-python/README.md)。在本机 PostgreSQL 只读事务中执行，退出 0，现有本地用户、缺失用户、有效记录、已注销记录及缺失会话查询均通过。没有调整前端、接口或表结构。登录及权限校验尚未接入候选服务。

### Python 用户与会话读取映射

- 新增 `server-python/repository/identity.py`，映射 PostgreSQL 现有用户表和登录会话表，提供资料及有效状态会话记录的读取方法，更新 [Python 后端说明](../server-python/README.md)。未改变数据库结构或 HTTP 行为。
- Python 3.12 下成功导入映射、核对表名并用 SQLAlchemy PostgreSQL 方言编译会话查询。未在真实数据库执行这两个新查询，亦未接入登录或鉴权流程。

### Python 后端基础分层

- 将候选 Python 后端拆成 controller、service 和 repository，使用 SQLAlchemy 连接现有 PostgreSQL，新增 PowerShell 启动入口，更新[目录结构与启动说明](../server-python/README.md)。前端与数据库结构没有变化。
- Windows 下在 `18082` 临时启动应用，执行公开启动契约验证，2 项通过。以同样的 Uvicorn 参数启动验证，未单独执行虚拟环境启动脚本。未完成 ORM 实体、业务接口、AgentScope、LangChain 或 SSE 对照验证。

### 建立 Python 后端迁移的公开启动基线

- 新增独立的 [Python 后端目录及启动说明](../server-python/README.md)，使用 FastAPI、Uvicorn 和 psycopg。实现健康检查和登录模式读取，沿用本地 PostgreSQL 配置，未修改数据库结构。Windows Python 3.12.7 下在回环端口 18082 临时启动候选服务，`python scripts/verification/verify_backend_public_contract.py --base-url http://127.0.0.1:18082` 退出 0，2 项通过，健康检查读取了实际 PostgreSQL schema。其余业务模块尚未迁移。

- 为后端迁移增加 `scripts/verification/verify_backend_public_contract.py`，同步[开发指南](DEVELOPMENT.md#5-开发与评审步骤)。脚本可向现有或候选后端核对健康和登录模式响应；应用行为、配置和数据库结构没有变化。
- Windows、Python 3.12.7 下以当前 Java 本地实例执行该脚本，2 项通过。`npm --prefix web run verify:sse` 退出 0，前端解析器 243 项通过。Python 后端替换及完整业务对照尚未完成，前端解析结果不代表后端流式运行通过。当前目录无 Git 元数据，无法执行 Git 差异检查。

## 2026-12-02

### 启用仅本机可访问的开发登录

- 本地服务就绪后，浏览器仍显示“请从业务系统进入”；核实 `/api/auth/mode` 为 `disabled`，页面按现有配置正常隐藏普通登录表单。本轮仅在本机进程启动参数中启用现有 `simulated` 身份模式，并将前后端监听限定为 `127.0.0.1`，没有修改登录组件、认证代码、数据库结构或私有配置，也不改变生产配置。
- 根据本地状态文件核验 PID、实际启动时间和进程命令后，重启本项目后端及前端。通过前端代理实测登录模式为 `simulated`、健康状态为 `UP`；使用现有 `star` 开发管理员验证登录、管理员权限、当前会话及注销均通过，验证会话已注销。只有新建开发库内的本地账号及角色按现有首次登录流程初始化，没有请求真实用户中心、模型或外部业务接口。
- 使用 computer-use 在浏览器实际打开本机页面，确认“登录工作空间”、登录标识、登录密码及继续按钮可见。没有修改 UI 代码；本轮检查的是现有登录表单在开发配置下的显示，未执行完整业务流程或响应式 UI 验收。
- 同步[开发指南](DEVELOPMENT.md#windows-powershell-分别启动)、[根 README](../README.md)和[部署指南](DEPLOYMENT.md)的本机启动命令，显式说明启用 profile 与开启开发登录的区别。操作验证退出 0，脱敏结果及当前 PID 保存在 `.cache/environment-setup/login-verification.json` 与 `running-services.json`；凭证及会话 Cookie 未写入证据。
- 服务仍为本机后台开发进程，非开机自启服务。未重新构建、未运行模型或生产验收；当前目录无 Git 元数据，`git diff --check` 无法有效执行，文档链接、代码围栏和启动路径另行检查。

### Windows 本地数据库初始化与启动核验

- 为解决 Windows PowerShell 启动时未启用 profile 导致数据源 URL 缺失、启用 `local` 后目标数据库不存在的问题，补充[开发指南](DEVELOPMENT.md#windows-powershell-分别启动)，同步[根 README](../README.md) 和[部署指南](DEPLOYMENT.md)中的本地 profile、18081 后端端口及前端包脚本端口说明。应用代码、接口、原始迁移 SQL 和私有配置未修改。
- 用户明确授权后，仅在本机 PostgreSQL 新建 `agent_platform` 数据库及 `newplatform` schema，准备 `misdb_gims` NOLOGIN 权限角色，依次执行 `db/newplatform_ddl.sql`、`db/newplatform_runtime_dml.sql`、017、018。四份 SQL 均提交成功，核验 114 张表、5 个平台角色；没有对既有其他业务数据库执行写入。
- 本次目录为源码副本，`git status --short --branch`、`git remote -v` 返回非 Git 仓库，无法提供提交基线或执行有效的 `git diff --check`。使用现有后端 JAR 与前端依赖，环境为 Windows、Temurin JDK 21.0.13.1、Maven 3.10.2、Node.js 22.23.1、npm 12.0.2；本轮没有重新构建或运行业务测试。
- 初始化诊断程序及日志位于本地 `.cache/environment-setup/`，初始化命令退出 0；以 `local` profile 启动后端，日志确认 `Started NewPlatformApplication`。后端 `18081/api/health`、前端 `15173/`、前端代理 `15173/api/health` 均返回 HTTP 200，健康状态为 `UP`。本轮核验的登录模式为 `disabled`，未修改认证模式，未执行登录、模型调用、外部业务接口或生产部署验收。
- 服务以本机后台进程运行，不是 Windows 服务，不会自动开机启动；本轮 PID 与日志路径记录在 `.cache/environment-setup/running-services.json`。日志位于 `runtime/logs/`；前台复启及停止方式见开发指南，后台进程停止前须根据该状态文件核对 PID 和本项目命令，不能按名称批量终止。

## 2026-12-01

### HTML 预览和下载附加姓名时间水印

- 按原投资智能体 HTML 水印样式，在文件预览和下载响应中附加 64 个浅色、-28° 斜向平铺的文字单元，内容为已认证主体姓名和本次访问的北京时间。水印不阻挡点击，下载后离线、禁用脚本时仍可显示。姓名由服务端身份提供并转义，不增加 IAM 请求。
- 修改文件控制器和「文件与成果」下载文案；保留原 HTML 样式、脚本、权限校验及源隔离。水印按 BOM、MIME 或 meta 编码注入，不覆盖存储原件；HTML 响应长度重新计算，Range 返回完整的 200 响应，媒体 Range 保留 206。下载字节不再等于 HTML 存储原件，元数据大小与哈希仍描述原件。
- 同步 [接口契约](API.md#18-文件与成果的-html-预览)、[系统架构](ARCHITECTURE.md)、[平台现有能力](平台现有能力.md) 和 [测试规范](standards/testing.md)。无数据库迁移或新配置；部署新后端后，已有 HTML 无需重新生成，工具与 Skill 无需重新配置，前端包同步下载文案。
- 在 `final1201`、基线 `f9b9dbc` 的未提交工作区，以 Windows、JDK 21 执行仓库缓存 Maven 的 `clean package`，参数为 `-Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true`，退出 0，Maven 测试按参数跳过。实际用 `javac --release 21` 和 `java` 编译运行 `FilePreviewProbe`，136 项通过；Shell 验证入口未整段执行。
- `npm --prefix web run build` 的 Vue 类型检查和 Vite 构建通过，随后归档因 Windows 缺少 `zip` 命令退出 1；使用 PowerShell `Compress-Archive` 生成 `web/dist.zip`。`node scripts/verification/knowledge/verify-file-preview-browser.mjs` 退出 0，25 项通过，覆盖 1440 px 桌面、390 px 窄屏、水印不拦截交互、滚动覆盖、新窗口、下载后离线禁用脚本及错误状态。实际检查桌面、窄屏和离线截图。
- 本轮预览/下载水印处理不增加 SQL 或外部请求。合成回环夹具中 HTML 成功请求最大耗时 435.9 ms，其余 HTML 请求不超过 12.5 ms；不代表生产大文件或真实存储耗时。证据保存在 `evidence/html-watermark-20261201/`。
- `git diff --check`、浏览器脚本 `node --check` 和验证入口 `bash -n` 均通过；516 个文档本地链接目标存在。前端 ZIP 的 94 个文件与构建目录逐字节一致，后端 JAR 确认包含水印实现。
- 验证使用真实控制器、文件归属逻辑和实际 Vue 组件，认证由合成身份注入，未连接真实认证、审计数据库、生产存储或投资业务接口。未部署、重启或调用真实模型；生产效果待替换构建产物后确认。

### 在资源与应用目录隐藏附件模型和投资项目策略

- 「资源与应用」和「模型供应商」的目录请求启用服务端过滤，按固定 ID 隐藏附件自动化嵌入模型和视觉模型，按工具子类型与策略代码隐藏投资项目知识策略。
  列表搜索、收藏、分页总数、能力计数和筛选候选共用过滤条件，目录旧链接返回 404。资源包、知识库策略候选和附件自动化使用原资源
  ID 及各自授权入口。
  数据库沿用现有表和字段。 [接口说明](API.md#资源与应用目录)
- 成功读取列表和筛选候选时，分别以 DEBUG 记录 `resource_catalog_loaded` 和 `resource_catalog_facets_loaded`，按 `traceId`
  检索
  总数或候选计数。服务异常由统一错误处理记录 `traceId` 和异常类型。
- 过滤条件并入现有 SQL。代码检查发现已登录用户在 `GET /api/resources` 请求全部五个动作且结果页非空时，动作范围查询和结果动作装配
  合计调用同一 `IdentityMapper.findUser` 查询至少 6 次。后续可在单次请求内共享同一份实时读取的主体，在权限范围与动作装配时复用。
- 在基线 `63c7921` 的本地未提交工作区，从仓库根目录加载 `source scripts/java21-env.sh` 后执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" clean package`，退出 0。
  `npm --prefix web run build` 及 `node scripts/verification/web-search/verify_catalog_filters.mjs` 退出 0，前端请求回归通过
  16 项。
  `bash scripts/verification/resource_creation/verify-local.sh` 退出 0，创建和默认聊天共通过 106 项。
- 补齐附件模型探针缺少的批量权限替身后，JDK 21 下
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" test-compile`
  和 `bash scripts/verification/knowledge/verify-attachment-migration.sh` 退出 0。附件模型和附件自动化资源解析探针分别通过
  60 项和 41 项。
- `bash evidence/internal-resource-catalog-20261201/verify.sh browser` 退出 0。临时 PostgreSQL 9.2.23 与 WebFlux
  回环夹具使用合成身份和资源，
  通过 29 项 HTTP 和 SQL 断言并触发成功和失败日志。Chrome 桌面与 390 px 窄屏通过 5 项检查，覆盖搜索空态、模型计数、旧链接和普通工具编辑入口。
  生产部署及真实附件服务调用待验证。

### 生产投资工具通过 Authorization 核验用户

- 生产投资工具请求沿用现有网关地址。平台从已授权执行主体生成 60 秒、绑定工具的 `Authorization: Bearer …`。网关使用现有平台
  HTTPS 入口核验，从核验结果设置用户名，再附加内部 Token 转发。出站预览和响应凭证回显脱敏。两端配置写入原生产
  YAML，复用平台凭证主密钥和网关内部凭证。 [配置与排障](DEPLOYMENT.md#生产投资工具-authorization) · [核验契约](API.md#17-独立-http-请求能力)
- 网关每次凭证核验增加一次 HTTPS 请求，连接超时 1.5 秒，核验总超时 3 秒。平台核验只解密、检查期限并读取凭证主体，数据库查询次数未增加。日志通过
  `traceId` 和 `requestId` 关联。
- 平台 `e155777` 和网关 `13fa474` 的未提交工作区均已打包。平台仓库根目录使用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，网关仓库根目录使用
  JDK 17 执行
  `mvn -B -o -pl agent-gateway -am -Dmaven.test.skip=true package`，两次退出码均为 0。
- 平台仓库根目录执行 `bash evidence/investment-bearer-20261201/verify-loopback.sh`，使用合成账号、回环 HTTPS 核验服务和模拟下游，
  退出 0。平台 8 项和网关 11 项检查通过，覆盖正确请求头、预览与回显脱敏、用户名覆盖、业务头和内部凭证转发、凭证过期、篡改和跨工具拒绝。
  隔离测试为 Java 网络客户端预热后测量正常请求。生产部署、真实网关网络和投资业务试跑待验证。

### 人员全量同步继续处理缺失部门后的分页

- 生产第 71 页返回 `USERHUB_DEPARTMENT_UNAVAILABLE`，此前 70 页已提交 6998 人。全量同步沿已知部门继续补查祖先，补查返回无精确匹配时
  跳过依赖该分支的人员并保留已有资料和组织关系。同页其他人员和后续页继续提交。
  [接口契约](API.md) · [同步方案](组织与人员对接/组织与人员同步方案.md#34-人员全量同步)
- 响应和分页日志用 `skippedUnavailableDepartmentUserCount` 记录查无部门或祖先的影响人数，每页复用同一组织的读取结果。
  本轮复用现有数据库结构。 [部署说明](DEPLOYMENT.md#32-人员目录与临时登录)
- 在 `e7986e6` 的独立源码目录加入当前 UserHub 同步修复，JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.test.skip=true package`，使用仓库已有本地 Maven 缓存，退出 0。
  `bash scripts/verification/identity/verify-userhub.sh` 通过 274 项客户端及 450 项同步检查。
  `bash scripts/verification/identity/external-auth/verify.sh` 通过 191 项。
- `bash evidence/userhub-unavailable-20261201/verify-postgres.sh` 使用自建 PostgreSQL 9.2.23 和合成 UserHub 响应，13
  项检查通过并退出 0。
  按生产进度复现第 71 页缺失部门及祖先，最终跑完 72 页，7097 条提交、5 条跳过。目标库和真实 UserHub 结果留待部署后重跑确认。

### 默认开启生成式模型深度思考并恢复投资助手开关

- AgentScope 和平台的聊天、视觉生成请求在顶层发送 `chat_template_kwargs.thinking`，默认值为 `true`。普通 Run 启动接口接受
  `thinkingEnabled: false`，并将选择写入现有 Run 的 JSON。工具往返、子智能体和工作流恢复读取本轮选项。关闭时省略
  `reasoning_effort`。旧请求和缺少开关的历史 Run
  按开启处理。投产使用当前数据结构。 [接口契约](API.md#3-会话运行与人工响应) ·
  [执行架构](ARCHITECTURE.md#5-会话与执行)
- 投资助手恢复输入区左下角的「深度思考」，平台普通聊天每次发送所选布尔值。新建对话默认开启，切换会话恢复当前面板中该会话的选择。
  重试复用原请求，原请求键改值返回 `409 ACTION_CONFLICT`。投资前端同步更新使用说明和低码接口属性。
  [投资助手接入](认证与单点登录/06-投资助手接入与会话迁移计划.md#二切换投资助手数据接口)
- 运行受理以 `run_accepted` 记录 `runId`、`requestId`、`resourceId`、`thinkingEnabled`，可关联执行失败日志和模型调用用量。
  开关沿用已有的 Run 读写。现有 Run SSE 观察初次查询后每 250 ms 读取快照，持续 5 次轮询时同一
  `RuntimeMapper.findRun` SQL 已执行 6 次。可用只含归属、状态和游标的投影缩小单次读取，并对空闲观察适当延长间隔。
  [SSE 观察代码](../server/src/main/java/com/shenzhenenergy/newplatform/runtime/RunService.java)
- 两个未提交工作区的基线分别为新平台 `e7986e6` 和投资前端 `72917f8`。在平台根目录加载 JDK 21 后执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，退出 0。
  `bash scripts/verification/resource_creation/verify-local.sh` 退出 0，创建生命周期 54 项、默认聊天及 Run 52 项通过。
  `MODEL_SSE_PROBE_DIR="$PWD/evidence/deep-thinking-20261201/model-green" bash scripts/verification/capabilities/model-sse/verify.sh`
  退出 0，
  52 项通过。真实 Java 调用链向回环 HTTP 夹具发送开关，验证直聊、子智能体、工具后续生成和人工等待的工作流恢复。持久层使用内存
  Mapper。
- 在投资前端根目录执行
  `node --test scripts/investment-platform-chat.test.cjs scripts/investment-feature-receipt.test.cjs`，
  11 项通过，退出 0。使用 `npx --no-install vite build --config vite.remote.config.js --outDir`
  指定独立证据输出目录，构建退出 0。在平台根目录执行 `node evidence/deep-thinking-20261201/investment-browser.cjs`，
  Chrome 在桌面和折叠历史侧栏后的 390 px 宽屏幕验证了 16 项，退出 0。涵盖默认值、键盘切换、实际 POST、发送中切换和登录失败。
  两个工作区均通过 `git diff --check`。真实提供商的协议兼容性、推理效果和生产部署留待目标环境核验。

### 人员全量同步跳过本地删除记录

- 生产批次耗时 89.6 秒，在第 70 页返回 `DELETED_RECORD`，前 69 页已提交 6899 人。全量同步现在按页批量筛除本地已删除人员，以及
  所属部门或祖先已在本地删除的人员。其余人员照常按页提交，已删除状态继续保留。 [接口说明](API.md) ·
  [同步方案](组织与人员对接/组织与人员同步方案.md#34-人员全量同步)
- 批次响应和日志增加 `skippedDeletedUserCount` 和 `skippedDeletedDepartmentUserCount`。每页最多各一次新批量查询，保留每位有效人员的
  版本校验和写入。现有表结构可直接使用。 [部署说明](DEPLOYMENT.md#32-人员目录与临时登录)
- 仓库根目录用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  退出 0。`bash scripts/verification/identity/verify-userhub.sh` 通过 274 项客户端检查和 435 项同步检查。
  `bash scripts/verification/identity/external-auth/verify.sh` 通过 191 项。
- `bash evidence/userhub-deleted-20261201/verify-postgres.sh` 在自建 PostgreSQL 9.2.23 上使用真实 Mapper 和事务，12
  项检查通过，
  退出 0。合成 7001 条记录跑完 71 页，第 70 页跨过本地删除记录，第 71 页正常提交，最终 6996 条提交、5 条跳过。
  生产耗时和结果留待部署后重跑确认。

### 登记生产投资网关的 HTTP 请求来源

- `prod` 配置登记投资工具导入草稿使用的 HTTPS 网关源，处理项目阶段进度试跑的 `HTTP_ORIGIN_DENIED`
  。生产后端启动时加载该配置，校验草稿保存的请求地址。 [生产配置](../config/application-prod.yml) · [部署说明](DEPLOYMENT.md#35-独立-http-请求能力) · [投资工具导入](HTTP请求能力设计.md#7-导入投资工具配置)
- 在 `final1201` 的 `e7986e6` 工作区从仓库根目录用 JDK 21 检查。改动前以 `before` 参数复现原配置拒绝投资网关，改动后以
  `after` 参数确认 Spring Boot 加载生产列表，投资网关通过来源校验，其他协议和端口仍返回 `HTTP_ORIGIN_DENIED`。两轮各通过 3
  项，
  退出码均为 0。生产发布及实际试跑待验证。

  ```sh
  http_probe_java="$(/usr/libexec/java_home -v 21)/bin/java"
  http_probe_cp="$(cat evidence/production-login-20261201/external-auth/classpath)"
  "$http_probe_java" --class-path "server/target/classes:$http_probe_cp" evidence/http-request-prod-origin-20261201/CheckProdHttpOrigin.java after
  ```

### 人员全量同步跳过缺主键记录

- 生产返回 `selectPageQuery.id 缺少目录 ID`。全量同步现跳过 `userId` 和 `id` 均缺失、null 或空白的记录，按上游原始条数分页，
  页内可识别人员正常提交。返回的 `count`、`skippedCount`、`total` 分别表示已提交、缺主键跳过和上游总数。全批有记录但均缺主键时返回
  502。
  [接口说明](API.md) · [迁移步骤](认证与单点登录/06-投资助手接入与会话迁移计划.md#导入前同步人员并预绑定投资账号)
- `userhub_full_sync` 在含跳过项的成功批次记录 `SUCCESS_WITH_SKIPS`，分页和失败日志均包含累计跳过数。继续用 `traceId`
  查询终态。
  [同步方案](组织与人员对接/组织与人员同步方案.md#34-人员全量同步) · [部署说明](DEPLOYMENT.md#32-人员目录与临时登录)
- 仓库根目录使用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，退出 0。
  `bash scripts/verification/identity/verify-userhub.sh` 通过 274 项客户端检查和 419 项同步检查。
  `bash scripts/verification/identity/external-auth/verify.sh` 通过 191 项。已复现原 502 并覆盖整页缺主键仍可继续、准确计数、全批缺主键和单人刷新。
  真实 UserHub 和生产部署留待重试核验。

### 兼容 UserHub 部门 Long 标识

- 人员全量同步补查所属部门和祖先时，旧校验会拒绝接口文档允许的 Long 父级 ID。部门全量和按 ID 补查现统一将 `id`、`parentId`
  和 `companyId` 的 64 位整数转为十进制文本。混合表示按同一 ID
  判重并检查父链。复用现有数据库结构。 [接口字段说明](组织与人员对接/用户中心用户与部门接口.md#45-部门对象字段data)
- `userhub_full_sync` 的校验失败日志按 `traceId` 记录 `failedPage`、`committedCount` 和 `detail`。ID 格式错误的响应及日志保留字段
  和校验原因。 [同步方案](组织与人员对接/组织与人员同步方案.md#34-人员全量同步) · [部署说明](DEPLOYMENT.md#32-人员目录与临时登录)
- 仓库根目录执行 `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，JDK
  21，退出 0。
  `bash scripts/verification/identity/verify-userhub.sh` 通过客户端 274 项和同步 407 项。
  `bash scripts/verification/identity/external-auth/verify.sh`
  通过 191 项。旧代码在合成 Long 父级用例复现 502，修复版通过大整数、部门父链、混合重复和日志脱敏回归。实际生产失败字段留待新版复测确认。

### 全量同步人员与批量预绑定投资历史账号

- 新增真人平台管理员接口 `POST /api/identity/users/sync` 和
  `POST /api/admin/auth/investment/identities/bind`。历史聊天导入可先补齐 UserHub 人员，再由管理员为已核对的投资登录名预置映射。
  绑定使用精确登录名，已有归属继续沿用。两项操作复用现有表，部署新版后端即可调用。 [接口契约](API.md) ·
  [迁移步骤](认证与单点登录/06-投资助手接入与会话迁移计划.md#导入前同步人员并预绑定投资账号)
- 人员按页提交，失败保留已提交页并可重跑。全量写入使用资料窄查询，省略每人权限聚合与写后回读。满页仍有 100 次相同的资料查询，
  生产耗时需根据实际目录量和数据库往返实测。同步及绑定日志字段见 [部署指南](DEPLOYMENT.md#32-人员目录与临时登录)。
- 从仓库根目录使用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  退出 0。`bash scripts/verification/identity/verify-userhub.sh` 通过客户端 274 项、身份同步 393 项，
  `bash scripts/verification/identity/external-auth/verify.sh` 通过 191 项，覆盖两端授权、重跑及预绑定人员完成真实协议的合成兑换。
- 本机 `bash evidence/identity-full-sync-20261201/verify-postgres.sh` 使用当前 Mapper 与任务自建 PostgreSQL 9.2.23，退出
  0，
  通过 15 项，覆盖精确匹配、同名歧义、原归属、停用、冲突以及从预绑定更新到实际登录时间。验证环境使用合成 UserHub 和投资响应，生产
  UserHub、
  Vastbase 及真实投资登录留待部署联调。

### 在应急登录链接中选择 v_liyu

- 应急地址接受 `?userName=v_liyu`，页面显示选中的账号。已有会话时也可通过指定账号的链接验证口令并切换身份，省略参数默认
  `star`。
  `local` 和 `prod` 分别登记 `v_liyu` 的独立摘要及用户中心 ID。后端按绑定 ID 读取当前身份并签发会话，复用已登记的角色和组织权限。
  [部署与口令](DEPLOYMENT.md#生产登录与管理员应急入口) · [接口](API.md#管理员应急登录) · [架构](ARCHITECTURE.md#4-身份角色与权限)
- 基于 `e201abb` 工作区，从仓库根目录执行 JDK 21
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package` 和
  `npm --prefix web run build`，均退出 0。
  `bash scripts/verification/identity/external-auth/verify.sh` 通过 179 项检查，覆盖交叉口令拒绝、指定账号签发会话、普通成员权限和账号停用。
- `node scripts/verification/identity/verify-login-browser.mjs` 通过 8 项检查。
  `node evidence/maintenance-users-20261201/verify-nginx-browser.mjs`
  验证生产前缀、HTTPS、参数传递和登录刷新，4 项通过。`CheckMaintenanceUsers.java` 探针确认 Spring Boot 读取两套配置，4
  个账号口令独立，原始口令文件权限为 `0600`。
- 本地数据库只读确认 `v_liyu` 是有效的用户中心账号。运行后端需重新加载 JAR 和配置，生产库账号状态及实际登录待部署验证。
  成功日志可按 `maintenance_login`、`userName`、`userId` 和 `traceId` 检索。

### 支持本机通过 HTTP 验证管理员应急登录

- `local` 的 Vite 开发入口和后端仅对回环连接开放 HTTP 应急登录。开发代理覆盖 `X-Forwarded-Proto`，后端同时校验
  回环 Host 和激活的 profile。`prod` 要求 HTTPS，使用 `Secure` 会话 Cookie。`maintenance_login` 成功日志记录 `https`。
  [本机入口与部署](DEPLOYMENT.md#生产登录与管理员应急入口) · [接口契约](API.md#管理员应急登录) · [测试说明](standards/testing.md)
- 基于 `e201abb` 工作区，从仓库根目录使用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  执行 `npm --prefix web run build`，均退出 0。`bash scripts/verification/identity/external-auth/verify.sh`
  回环 HTTP、会话回传、非回环 Host 拒绝与 `prod` 传输限制等共 171 项通过。
  `node scripts/verification/identity/verify-login-browser.mjs`
  8 项通过，含本机 HTTP 登录、错误重试和刷新。临时 Vite 代理验证 4 项通过，覆盖请求转发、拒绝非回环来源及转发头覆盖。
- `node evidence/production-login-20261201/verify-nginx-browser.mjs` 验证生产前缀的 HTTP 提示和 HTTPS 登录流程，4 项通过。
  本机 `15174` 的实际开发页已显示应急表单，正在运行的 `18081` 后端仍返回 `HTTPS_REQUIRED`，重新启动 `local` 后端后可实际试登。
  自动化验证用内存身份和合成 API，未操作业务数据库。

### 为 local 和 prod 配置管理员应急登录

- 两个 profile 均登记独立随机口令的 SHA-256 摘要，原始口令保存在 Git 忽略的 `runtime/config/maintenance-login/`，文件权限为
  `0600`。
  配置随对应后端进程启动加载。 [本地配置](../config/application-local.yml) · [生产配置](../config/application-prod.yml)
  · [配置与取用说明](DEPLOYMENT.md#生产登录与管理员应急入口) · [接口契约](API.md#管理员应急登录)
- 基于 `e201abb` 工作区，从仓库根目录使用 JDK 21 运行
  `"$JAVA_HOME/bin/java" --class-path "server/target/classes:$profile_classpath" evidence/production-login-20261201/profile-config/CheckMaintenanceProfiles.java`。
  `profile_classpath` 取自 `evidence/production-login-20261201/external-auth/classpath`。Spring Boot 实际加载两套 profile
  并校验模式、口令摘要、
  隔离和文件权限，退出 0。本轮验证范围为配置加载，服务启停和实库登录留待部署验收。

### 关闭生产模拟登录并提供 star 应急入口

- `prod` 配置默认关闭模拟登录。公开页面提示从业务系统进入，旧登录接口返回 `503 LOGIN_DISABLED`。应急页面通过
  `/agentPlatform/maintenance/login` 直接访问，由后端校验独立口令后为 `star` 签发一小时会话。入口在摘要未配置时关闭。
  沿用账号停用、管理员撤权和首次引导规则，使用既有登录会话表。部署需同步生产配置、后端 JAR 和前端静态文件。
  [生产配置](../config/application-prod.yml) · [应急登录实现](../server/src/main/java/com/shenzhenenergy/newplatform/identity/MaintenanceLoginController.java)
- 同步 [README](../README.md)、[部署说明](DEPLOYMENT.md#生产登录与管理员应急入口)、[接口契约](API.md#管理员应急登录)、
  [架构](ARCHITECTURE.md#4-身份角色与权限)和[测试说明](standards/testing.md)。按 `maintenance_login`、`requestId`、
  `traceId`
  检索结果、耗时和拒绝原因。回环探针核对成功及失败日志、口令和摘要脱敏。
- 基于 `e201abb` 工作区，从仓库根目录用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  前端执行 `npm --prefix web run build`，均退出 0。`bash scripts/verification/identity/external-auth/verify.sh`
  回环 HTTP 和内存验证 166 项通过，`bash scripts/verification/identity/verify-userhub.sh` 的客户端 274 项及身份同步 382
  项通过。两条命令均退出 0。
- `node scripts/verification/identity/verify-login-browser.mjs` 合成登录页检查 7 项通过。
  `node evidence/production-login-20261201/verify-nginx-browser.mjs` 在临时 Nginx 和合成 API 上验证 4 项，包含
  `/agentPlatform` 前缀、公开提示、HTTPS、桌面及窄屏、拒绝提示、Cookie 路径及登录后刷新，两条命令均退出 0。
  独立源码审查无阻断发现，`git diff --check` 退出 0。
- 本地验证使用合成身份和回环服务。实际生产 HTTPS 拓扑、管理员数据及外部票据联调待上线环境验收。

## 2026-11-30

### 暂停对话朗读入口

-
注释默认聊天和专属智能体会话的回答朗读按钮及语音工作室的文字朗读区。语音工作室提供录音和音频转写。本次通过前端静态资源更新生效。 [对话说明](对话观测与轨迹/README.md) · [回答操作栏](../web/src/components/AssistantRunDetails.vue) · [语音工作室](../web/src/components/VoicePanel.vue)
- 基于 `e201abb` 的工作区，从仓库根目录运行 `npm --prefix web run build` 和 `node web/scripts/verify-voice.mjs`，均退出
  0，语音事件检查 6 项通过。基于工作台轨迹探针的临时 Chrome 验证退出 0，覆盖 1440px 默认聊天、390px
  专属会话、回答操作栏、轨迹和音频上传转写。转写使用模拟接口响应。

### 将投资 HTTP 能力切到 8088 双向 TLS

- 平台使用客户端证书连接投资网关的 HTTPS 8088 入口，仅对登记源上的 10 条固定 POST 工具路由选用该证书。平台按登录人生成
  `x-agentPlatform-user`，投资网关校验客户端证书后透传该头并添加发往 `agent-service` 的内部凭证。导入 DML 为 10 条 HTTP
  草稿设置 `authMode=NONE`
  并更新定义摘要。 [配置与发布](HTTP请求能力设计.md#7-导入投资工具配置) · [部署说明](DEPLOYMENT.md#投资工具网关双向-tls) · [导入 DML](../db/seed_investment_http_tools.sql)
- 本机 `5432/agent_platform` 的 `newplatform` schema 已通过资源接口更新 10 条 HTTP 草稿，按依赖顺序发布 7 条现有只读 HTTP
  能力、7 条引用工具和「深圳能源智能助手」第 5 版。3 条涉及写入或附件发布的工具保持草稿。旧发布修订保留在版本历史中。
- 平台基于 `e201abb`，投资仓库基于 `68d9e76`。用 JDK 21 运行
  `mvn -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true compile`，用 JDK 17 在投资仓库运行
  `mvn -o -pl agent-gateway -am -Dmaven.test.skip=true compile`，均退出 0。更新后的导入 DML 在 PostgreSQL 9.2.23 隔离事务中验证
  10 条请求、10 条引用、7 条只读及 10 项定义摘要，事务回滚。完成独立代码审查和修正复审。
- 本机 8088 实测 7 项通过，覆盖普通 HTTP 健康检查、客户端证书拒绝、缺用户头 `403`、认证后进入投资工具参数校验和未知路径
  `404`。18081 平台预览返回 `200`，实际试跑通过双向 TLS，到达 `agent-service`。同一 `traceId` 可关联 `http_request_failed`、
  `investment_tool_proxy` 和投资权限调用。证书不匹配时网关记录 `investment_tool_proxy_denied`。
- 本机模拟账号 `star` 已作为 `userName` 进入投资 `getPermissionLogic`。投资端返回 HTTP `200`、业务码 `400`
  和「用户查询异常」，因此项目列表和阶段进度查询暂未验收。办理指引模板试跑也收到投资服务 `503`。正式部署和 CRM 业务查询未验证。

### 补齐投资阶段进度试跑的本地凭证

- 使用平台独立凭证接口为本机阶段进度查询登记已有网关服务凭证。修复前请求预览返回 `424 HTTP_CREDENTIALS_MISSING`，登记后返回
  `200`
  ，预览中的凭证保持脱敏。草稿和发布版本的当前地址均查到加密凭证绑定。 [排障说明](HTTP请求能力设计.md#6-部署排障与验证边界)
- 通过本机 `8088` 发送受控校验请求，收到投资服务的 `400 VALIDATION_FAILED`，并在网关与投资服务日志中关联到同一请求。验证覆盖凭证和转发，未查询项目阶段数据。

### 登记本地投资网关的 HTTP 请求来源

- 在 `local` profile 的 `platform.http-requests.allowed-origins` 登记 `http://localhost:8088` 与 `http://127.0.0.1:8088`
  ，使投资接口试跑可匹配本机网关来源。 [本地配置](../config/application-local.yml) · [部署说明](DEPLOYMENT.md#35-独立-http-请求能力)
- 使用 JDK 21 加载本地及当前附加配置，实际来源校验 3 项通过，覆盖两个 `8088` 地址及未登记端口拒绝。通过 IDEA 重启
  `NewPlatformApplication` 后，`18081` 的健康检查返回 HTTP 200。本次验证覆盖配置和来源校验，业务请求试跑另计。

### 提供投资独立工具配置导入 DML

- 为投资助手的 10 个固定接口提供 HTTP 请求及引用工具草稿，使用投资网关 `8088` 的专用转发路径，并通过独立凭证发送服务间
  Bearer。草稿包含业务参数说明、请求正文映射、响应字段和附件元数据。7 个查询沿用平台的只读发布流程，3
  个有业务写入或附件发布的接口保留草稿。部署需已应用 017
  增量，导入继承已确认的智能体维护归属。 [导入 DML](../db/seed_investment_http_tools.sql) · [配置与发布](HTTP请求能力设计.md#7-导入投资工具配置)
- 基于 `e201abb` 的工作区，隔离 PostgreSQL 19 PGlite 按整合 DDL 和 017、018 运行导入，15 项检查通过，包括 20 条资源、10
  条依赖、缺少归属及主键冲突整批回滚。JDK 21 编译和平台契约探针退出码为 0，45 项检查覆盖实际配置、请求体、回参映射及定义摘要。完成一名子代理独立只读审查。
- 投资仓库使用 JDK 17 编译 `agent-gateway`、`agent-service`，退出码为 0。43 项网关定向检查及本机 8088 到模拟下游的 5 项真实
  HTTP 检查通过，覆盖固定路径、正文、头部、拒绝状态和限流。独立审查指出的网关地址文档已同步。
- 源码核对保持 PostgreSQL 9.2 语法口径。目标 Vastbase、实际投资服务、CRM 登录及发布尚待目标环境验证。

## 2026-12-01

### 修复 HTML 成果下载正常但在线预览缺少样式

- 原因：`KnowledgeController.fileResponse` 将 HTML 与 Office 等一起交给文档解析器，仅返回提取文字，原预览 CSP 同时禁止 CSS。因此生成文件可下载后正常打开，平台预览却丢失排版。现对 `text/html`（包括 charset 参数）直接流式返回原文，在隔离源中允许内嵌样式、脚本、data/blob 图片与 data 字体；默认禁止网络子资源及 fetch/XHR。「文件与成果」HTML iframe 使用 `allow-scripts`，不授予同源身份。成果卡片、新窗口和文件弹窗复用同一预览接口。
- 保留文件归属/知识原文权限、管理员私人文件隔离、审计与临时句柄释放；下载、PDF、媒体 Range、文本和 SVG 原行为不变，Skill 包源码预览不变。无新增配置或数据库迁移；需同时部署后端及前端，已有报表无需重建。外部 CDN、业务接口实时取数及单独的资金报表工具装配不在本次范围。
- 同步 [接口契约第18节](API.md#18-文件与成果的-html-预览)、[系统架构](ARCHITECTURE.md#6-数据文件与知识)、[平台现有能力](平台现有能力.md)、[后期规划](平台后期规划.md#1-在线预览附件)、[测试规范](standards/testing.md)。新增合成后端/浏览器验证入口，未新增业务 Skill、查询工具或运行时配置。
- 基于 `ca2122d` 的 `final` 分支未提交工作区，Windows、JDK 21.0.2、Maven 3.9.11：以 `.cache/tools/apache-maven-3.9.11/bin/mvn.cmd -B -ntp -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" "-Dmaven.test.skip=true" clean package` 构建成功，测试按参数跳过。另以 `javac --release 21 -encoding UTF-8` 编译并运行 [FilePreviewProbe](../scripts/verification/knowledge/FilePreviewProbe.java)，30 项通过，覆盖真实 WebFlux 路由、HTML/CSS/JS 原字节、响应头、下载、文本/SVG/PDF、媒体 Range、401/403/404（含管理员无法读取他人私人文件）及临时副本释放。身份使用夹具注入，知识元数据为空合成来源，审计存储未连接，日志中的审计写入告警为夹具预期，不代表真实认证、审计或数据库已验收。
- `npm --prefix web run build` 的 Vue 类型检查与 Vite 构建通过；最后归档因 Windows 缺少 `zip` 返回非零。随后用 PowerShell `Compress-Archive -LiteralPath web/dist -DestinationPath web/dist.zip -Force` 补齐前端归档，校验顶层为 `dist/`、包含 `dist/index.html`。Node 20.15.0 执行 `node scripts/verification/knowledge/verify-file-preview-browser.mjs`，Chrome 的18项检查通过，使用真实 FilesView/ArtifactFiles 和后端实测 HTML/CSP，覆盖1440px/390px、中文/样式/页内按钮、data图片、弹窗/新窗口、父页面及Cookie隔离、fetch阻断、错误响应与关闭。桌面和窄屏截图已人工核看；未修改保存/加载流程。
- 性能：本次不增加 SQL 或外部调用，HTML 路径移除 Tika 解析。合成回环测试的两个成功 HTML 预览耗时约410ms和8ms，14次请求总计约4.47秒；不代表生产数据库或S3耗时。`git diff --check`、Node语法、Bash脚本语法及文档链接检查结果见本轮证据 `evidence/html-preview-20261201/`。Bash入口仅做语法检查，Windows实际使用等价的直接Java编译/运行命令。未连接生产、执行数据库变更、调用真实模型/业务接口或部署重启。

## 2026-11-27

### GIMS 服务端签名支持更换同源业务接口路径

- 根据资金报表及后续业务接口接入需求，独立 HTTP 请求的 GIMS 模式取消 `/gims/rest/getPermissionLogic` 固定路径限制。目标与 `agent.external-api.base-url` 的协议、域名及有效端口一致即可复用服务端动态签名；平台管理员和部署允许源校验继续生效。编辑器同步提示接口路径可更换。本条替代下方历史记录中的固定路径约束，不改写历史验证结论。
- 同步 [HTTP 请求指南](HTTP请求能力设计.md#3-鉴权与独立凭证)、[接口契约](API.md#17-独立-http-请求能力)、[部署说明](DEPLOYMENT.md#35-独立-http-请求能力)、[系统架构](ARCHITECTURE.md#31-独立-http-请求与引用工具)、[平台现有能力](平台现有能力.md)、根 README 及[默认聊天 HTTP 创建指引](../server/src/main/resources/builtin-skills/resource-creation/references/http-request.md)。无需数据库迁移或新增配置，旧权限查询资源兼容；需部署更新后的后端，前端提示随前端更新。
- 基于 `a6d1ae0` 的未提交工作区，在 Windows、JDK 21.0.2、Maven 3.9.11 下执行 `.cache/tools/apache-maven-3.9.11/bin/mvn.cmd -B -ntp -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" "-Dmaven.test.skip=true" package`，退出 0。Maven 打包跳过测试；另用 `javac --release 21 -encoding UTF-8` 和打包产物依赖编译并运行 `GimsWireProbe`、`HttpRequestDefinitionProbe`，分别 120 项和 8 项通过。23 次合成回环请求覆盖权限、项目目录、资金、合同、自定义路径签名及既有客户端行为；不同域名、协议、端口和子域拒绝，默认端口与域名大小写归一通过。
- Node 22.23.2 执行 `npm --prefix web run build`：Vue 类型检查、Vite 构建通过，最后归档阶段因 Windows 缺少系统 `zip` 命令失败（`spawnSync zip ENOENT`，整条命令退出 1）；已生成 `web/dist/`，未生成 `web/dist.zip`。实际 `ResourceEditor` 配合合成 API 的 Chrome 验证退出 0，1440px / 390px 共 13 项检查通过，覆盖新提示、更换路径、保存配置及保存中禁用状态。UI 未新增错误或加载流程；真实业务错误回显未联调。
- `git diff --check` 通过，旧签名方法名及当前指南固定路径描述检索无残留。静态差异核对：本轮仅调整签名目标判断和文案，不增加 SQL、外呼次数或阻塞操作。证据位于 `evidence/http-request/gims-same-origin-20261127/`。未连接真实 GIMS、未操作数据库、未部署或重启生产服务；真实接口契约与生产响应耗时未验证。

### 提供投资历史压缩包到平台 SQL 的转换脚本

- 支持标准库 Python 直接读取六份 CSV，生成事务式 PostgreSQL 9.2 SQL。通过已登记的投资外部身份匹配账号，迁入会话、Run、消息、轨迹、续聊状态及共享
  MinIO
  引用。 [转换器](../scripts/migration/convert_investment_history.py) · [执行说明](认证与单点登录/06-投资助手接入与会话迁移计划.md#从压缩包生成导入-sql)
- 用用户导出的压缩包实跑转换和隔离 PostgreSQL 9.2.23 导入。复跑无重复数据，缺少映射及文件冲突回滚。当前 AgentScope 读取 257
  份状态。目标 Vastbase 和共享 MinIO 文件访问待部署环境验证。

### 在本机原库补齐投资历史与双端展示

- 将快照迁入原 `agent_platform.newplatform`。同一验收账号从投资助手和平台工作台读取同一会话。历史补入思考、工具名称与状态、用户上传及
  Agent
  生成的文件引用。两端跟随当前会话跳转。[迁移与本机验收](认证与单点登录/06-投资助手接入与会话迁移计划.md#本机原有数据库验收) · [消息接口](API.md#3-会话运行与人工响应)
- 平台工作区基于 `428d276`，JDK 21 Maven `compile` 和 `npm --prefix web run build` 退出 0。原库 23 个账号、278 个会话、1,338
  条导入消息和 16,297 个补导事件已对账，事件脚本重跑没有新增。工作区 Chrome 浏览器探针退出
  0，核对两端历史回显、跨账号拒绝、双向续聊及一份新上传文件原件。IDEA 使用本机查人和模型夹具，源 MinIO 连接超时，408 个历史原件待迁入。
- 根据原投资助手截图还原思考和工具折叠、用户上传胶囊及助手成果卡。平台工作台同步对应文件位置。实际 Chrome 和本机 AgentScope
  已验证新生成件、两端刷新、预览下载及 390px
  窄屏。历史原件待迁移时保留文件名称与状态。 [本机验收](认证与单点登录/06-投资助手接入与会话迁移计划.md#本机原有数据库验收)

### 核对投资助手 CSV 导出是否完整

- 现场 `vsql` 报独立的 `AND` 语法错误，并在提交时提示事务不存在。旧脚本随后仍打印结束提示。移除无条件的结束提示，在快照 CSV
  记录事务模式和四张聊天表的行数。CSV
  校验程序比对行数、归属及可选的源库附件盘点。 [导出脚本](../scripts/migration/export_investment_history.psql) · [CSV 校验](../scripts/migration/verify_investment_history_export.py)
- 在仓库根目录执行 `python3 evidence/investment-frontend-20261127/verify-history-export-v2.py`，退出 0。隔离 PostgreSQL 和
  `psql` 9.2.23 实跑完整导出，注入独立 `AND` 后中止并缺少快照，截断消息或附件清单时校验退出非零。源库 `vsql`
  重导待执行。 [源库操作](认证与单点登录/06-投资助手接入与会话迁移计划.md#源库只读导出)

### 提供投资助手源库聊天和附件清单导出

- 将源库已确认口径的会话、消息、上下文、Run 和附件清单导出为客户端 CSV，补充源库快照时间。保留消息内容块、旧项目和 Run
  标识、文件版本及源对象路径，供入库清洗和原件校验。 [导出脚本](../scripts/migration/export_investment_history.psql) · [对账口径](认证与单点登录/06-投资助手接入与会话迁移计划.md#源库只读导出)
- 在仓库根目录执行 `python3 evidence/investment-frontend-20261127/verify-history-export.py`，退出 0。隔离 PostgreSQL 和
  `psql` 9.2.23 验证生成六个 CSV、空旧编码、跨租户排除、多行中文正文及 JSON、关联文件和仅发布的成果。真实源库导出由源库操作者执行。

### 将投资助手源库盘点收敛至确认的会话范围

- 源库只读盘点按 `default` / `default-chat` 返回一行，空 Agent 编码沿用源库查询口径计入。汇总保留有效会话、问答、上下文、Run、上传及生成件，文件字节数按文件
  ID
  去重。 [只读盘点 SQL](../scripts/migration/investment_history_inventory.sql) · [迁移计划](认证与单点登录/06-投资助手接入与会话迁移计划.md)
- 在平台根目录执行 `python3 evidence/investment-frontend-20261127/verify-scoped-inventory.py`，退出 0。隔离 PostgreSQL
  9.2.23 的只读事务验证空结果、范围及附件去重，共核对 21 个返回字段。源库实际数量以操作者查询结果为准。

### 将投资助手普通聊天接入智能体平台

- 投资前端 `login1124` 基于 `4edaac69` 切换普通聊天。页面通过同源投资 Cookie 兑换 `NP_SESSION`，读取平台会话及消息，用标准
  Run SSE 发起对话、恢复观察和取消。发布目标支持部署环境覆盖。平台结算后的消息、上传附件、Agent
  成果和正文文件链接使用平台接口。 [投资助手接入与会话迁移计划](认证与单点登录/06-投资助手接入与会话迁移计划.md)
- 独立审查后修正未受理的发送重试、专项填报回执和正文成果链接。换号后清理前账号状态。智能填报回执回到原平台会话，现有
  CompanyChat 的专项验证通过 96 项。
- 在投资前端目录执行 Vite 远程构建、定向 `tsc`、Node 测试共 17 项和 CompanyChat 专项，各退出 0。旧 `chat-run.test.cjs`
  两项状态投影断言，在 `4edaac69` 基线和本工作区相同失败。三组最终 Chrome 探针共 16 项通过，使用实际平台后端 `428d276`、本机
  HTTPS、隔离 PostgreSQL 9.2.23 和合成登录及模型。真实投资
  Cookie、目标资源权限和旧库迁入待目标环境验证。 [本机验收命令](认证与单点登录/06-投资助手接入与会话迁移计划.md#投资前端本机验收)
- 提供源库只读盘点脚本。按旧租户和 Agent 编码核对会话范围，统计消息状态、上下文、用户上传、生成件和缺件。隔离 PostgreSQL
  9.2.23 合成数据比对 16
  个汇总值，通过后由源库操作者使用。 [盘点 SQL](../scripts/migration/investment_history_inventory.sql)

### 支持投资助手在当前页面兑换平台会话

- 基于 `a6d1ae0` 增加 `POST /auth/ticket/investment/exchange`。使用当前投资 Cookie 实时查人，复用用户组织映射、事务和审计，成功返回空
  `204` 并设置 `NP_SESSION`。原浏览器跳转认证继续支持 `303` 和会话复用。沿用现有外部认证表和同源代理配置。
-
同步 [接口契约](API.md#16-统一外部票据认证与管理员配置)、[部署说明](DEPLOYMENT.md)、[接入规范](认证与单点登录/05-业务适配器与接入规范.md)
和 [迁移计划](认证与单点登录/06-投资助手接入与会话迁移计划.md)。计划记录用户提供的已发布智能体、聊天接口切换、SQL
导入及首次续聊的待办。
- 根据迁移要求，将用户上传附件与 Agent 生成附件纳入必迁范围。计划补充旧文件版本和发布记录的定位、目标原件入库、按历史消息关联、项目权限复核及完整性对账。仓库根目录执行
  `git diff --check` 退出 0，本次涉及的两个文档中 10
  个相对链接核对有效。原件迁移和平台历史接口适配待实施。 [文件迁移方案](认证与单点登录/06-投资助手接入与会话迁移计划.md#上传附件和-agent-生成附件)
- 仓库根目录执行
  `source scripts/java21-env.sh && mvn -B -o -ntp -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出 0，打包跳过 Maven 测试。新增 HTTP 探针先在旧实现得到 `404`，实现后运行
  `EXTERNAL_AUTH_EVIDENCE_DIR="$PWD/evidence/external-auth-20261127-investment-exchange/green" bash scripts/verification/identity/external-auth/verify.sh`
  退出 0，共 155 项。验证了换号、失效 Cookie、配置错误时不外呼、旧跳转入口及真实真人 Cookie 过滤器。API Key 拒绝使用合成主体覆盖
  Controller。探针使用内存 Mapper 和合成回环上游。`git diff --check` 和变更文档的 12 个相对链接检查通过。
- 核对 `investment_session_exchange` 的成功和失败日志。按 `requestId` 关联上游查人，按 `traceId` 查认证审计，失败记录
  `errorCode`。真实投资服务、目标 HTTPS 代理和源库导入在后续阶段验证。
- 独立审查通过。既有登录逻辑在单链有根和 3 个已映射下级时，`IdentityMapper.findOrganization` 每次兑换至少执行 7 次。单链 6
  个节点时，`ExternalAuthMapper.organization` 执行 6 次。已有用户与 3 个下级时，`TransactionMapper.lock` 至少执行 6
  次。可批量预取组织映射和组织行，在现有事务中复用校验结果并保留版本检查，用深层和多路径组织核对 SQL 次数。尚无生产耗时证据。

### 修正 GIMS 签名时的请求方式选择

- HTTP 请求编辑器选择 GIMS 签名时保留当前方法，可继续选择 GET、POST、HEAD 或 OPTIONS。服务端为同源的权限查询请求生成签名，按所选方法和配置的参数映射发送。历史 POST 配置可直接使用。将已有 POST 改为 GET 时，把原 Body 入参映射改到 Query。 [HTTP 请求指南](HTTP请求能力设计.md#3-鉴权与独立凭证) · [接口契约](API.md#17-独立-http-请求能力) · [部署说明](DEPLOYMENT.md#35-独立-http-请求能力)
- 同步 [系统架构](ARCHITECTURE.md#31-独立-http-请求与引用工具) 和 [默认聊天 HTTP 创建指引](../server/src/main/resources/builtin-skills/resource-creation/references/http-request.md)。沿用现有资源字段和签名部署配置。
- 在 worktree 根目录执行 `source scripts/java21-env.sh && mvn -B -o -ntp -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`、`npm --prefix web run build` 和 `git diff --check`，均退出 0。请求定义探针在旧包复现 GIMS GET 校验失败，新包 8 项通过。
- 从同一目录执行 `python3 evidence/http-request/gims-method-20261127/check-backend.py isolation-verified`，退出 0。合成回环 GIMS 的签名与四种方法 16 项检查通过，Chrome 在 1440px 和 390px 验证切换、保存和回显 10 项通过，原有 HTTP 能力、工具、调度回归 31 项通过。真实 GIMS 的非 POST 接口兼容性尚未联调。
- 核对 `http_request_succeeded` 和 `http_request_failed`，可按 `method`、`resourceId`、`traceId`、`requestId` 和 `code` 检索。实际触发错源和错路径都记录 `HTTP_GIMS_TARGET_INVALID`，回环上游未收到这两次请求。专项 API 最长 218ms。独立审查确认本轮差异未增加 SQL 查询。

## 2026-11-26

### 为默认聊天新增 HTTP 请求创建工具和资源创建 Skill

- 基于 `8227b06`，默认聊天按创建意图读取内置 `resource-creation` 导航和对应指南。HTTP 请求走 `propose_http_request_creation`，使用前文已知信息并追问缺项。用户确认后，按当前创建资格和 HTTP 定义保存草稿。现有智能体、工具、知识库、Skill 和计划指南也按类型分文件。 [Skill 导航](../server/src/main/resources/builtin-skills/resource-creation/SKILL.md) · [HTTP 创建指南](HTTP请求能力设计.md#在默认聊天创建)
- 018 只扩展现有提案的类型检查，既有提案可以继续读取和确认。部署前在 017 后应用 018，应用启动不执行迁移。请求后续试跑和执行使用既有出站允许列表和鉴权。 [018 增量](../db/018_conversational_http_request.sql) · [部署说明](DEPLOYMENT.md#141-默认聊天创建-http-请求) · [接口契约](API.md#17-独立-http-请求能力)
- 在当前 worktree 根目录执行 `source scripts/java21-env.sh && mvn -B -o -ntp -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`，退出 0。Maven 打包跳过 Maven 测试。Skill 元数据验证、6 个导航链接检查及 `git diff --check` 退出 0。
- `python3 scripts/verification/capabilities/http-request/verify-isolated.py verify-creation --out evidence/http-request/default-chat-creation-final-20261126` 退出 0。隔离 PostgreSQL 9.2 已应用 017 和 018，10 项用例覆盖原生 Skill 加载、缺 URL 追问、确认仅保存一条草稿、重复确认、未声明参数和保留签名头拒绝。创建阶段外呼为 0，14 次平台 HTTP 请求最长 585ms。
- 同一隔离实例执行 `python3 scripts/verification/capabilities/http-request/verify-isolated.py verify --out evidence/http-request/default-chat-creation-final-20261126` 退出 0，原有试跑、发布调用、工具及调度 31 项通过。`bash scripts/verification/resource_creation/verify-local.sh` 退出 0，创建探针 54 项和默认聊天资源探针 41 项通过，包含创建资格及非管理员 GIMS 签名拒绝。
- 实测 `http_request_creation_proposed` 与 `http_request_creation_failed`，可按 `runId`、`requestId`、`proposalId`、`phase` 和 `errorCode` 检索。独立审查按确认接口调用链静态核算，`POST /api/creation-proposals/{id}/actions` 确认时既有 `IdentityMapper.findUser` 至少执行 6 次。可复用同一请求读取的当前身份，异步保存时重新校验。
- 追问验收使用受控 OpenAI 协议模型，真实模型的自然语言理解和既有云端部署尚未联调。创建证据和应用日志见 `evidence/http-request/default-chat-creation-final-20261126/`。

### 为 HTTP 请求附加当前执行账号

- 基于 `8227b06`，HTTP 请求能力统一生成 `x-agentPlatform-user`，取执行主体人员资料中的 `userName`。编辑器只读展示，试跑预览回显实际值。服务端替换各配置来源的同名头，API Key 省略真人账号头。沿用已有配置及发布快照。 [使用指南](HTTP请求能力设计.md) · [接口契约](API.md#17-独立-http-请求能力)
- 移除工具 SSE 入口重复的 `USE` 校验，仍由 `AccessService.scope` 在建立响应前校验。独立审查按最小真人工具调用路径核算，`IdentityMapper.findUser` 和 `ResourceMapper.find` 均为 5 次。
- 从当前 worktree 根目录执行 `source scripts/java21-env.sh && mvn -B -o -ntp -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`、`npm --prefix web run build` 和 `npm --prefix web run verify:sse`，均退出 0，其中 SSE 检查 243 项。
- `python3 scripts/verification/capabilities/http-request/verify-isolated.py verify --out evidence/http-request/caller-header.dJAnWI` 退出 0，通过 31 项，覆盖试跑、发布调用、Agent 工具和自动化。11 次合成出站均只带一个正确账号头，59 次平台 HTTP 请求最长 830ms。首次隔离库初始化连接到临时 PostgreSQL，启动探针改为等待正式进程后复验通过。
- 隔离身份探针验证 `userName` 与 `userId` 不同时采用 `userName`，缺少账号返回 424 并记录 `HTTP_CALLER_USER_NAME_UNAVAILABLE`；API Key 请求头合成探针通过。Chrome 实际页面在 1440px 和 390px 验证只读展示，预览回显账号并继续遮蔽凭证。证据位于 `evidence/http-request/caller-header.dJAnWI/`。

### 新增可复用的 HTTP 请求能力

- 能力目录可配置方法、地址、入参、Path/Query/Header/Body 映射、超时、鉴权、返回映射及业务成功条件，并预览和试跑草稿。查询工具按发布版本引用，自动化可直接选择能力并通过原触发账本记录执行结果。 [HTTP 请求能力设计](HTTP请求能力设计.md)
- 统一执行入口在外呼前匹配部署允许的源，凭证按资源和目标加密保存。GIMS 权限查询由平台管理员使用原服务端签名，每次重新生成时间戳。配置、API、权限和运维说明同步至当前指南。 [接口契约](API.md) · [部署与配置](DEPLOYMENT.md)
- 新资源、工具引用和用户 HTTP 计划由 017 增量启用。隔离 PostgreSQL 9.2 已应用该增量，旧 `RUN` 和内置系统 `HTTP` 分支覆盖回归。 [017 增量](../db/017_http_request_capability.sql)
- 基于 `901c57c` 当前 worktree，用本地 YAML 在回环端口启动 Java 和前端，隔离库保留示例。Maven JDK 21 打包、请求定义探针 4 项及系统调度探针 250 项均退出 0。隔离应用合成 HTTP 验收 29 项通过，58 个 HTTP 请求最大 1842ms。
- 最终前端构建及 SSE 243 项检查均退出 0，端口 57486 返回的首页 SHA-256 与构建一致。Chrome 在 1440px 和 390px 验证方法选择与布局，实际保存未编辑 JSON 的草稿，并核对预览脱敏、加载禁用、上游成功和业务失败。两次打开同一已保存 HTTP 计划并提交，`scheduledAt` 绑定保持。
- 使用已发布的 GIMS 权限查询能力和引用工具实跑，HTTP 与业务码均为 200，结果与样例相符。AgentScope 报告原生工具执行 `SUCCESS`、Run `COMPLETED`。模型使用本地 OpenAI 兼容验证服务，上游为真实 GIMS。详情见本机隔离证据目录 `evidence/http-request/isolated-20261126-01/`。
- `http_request_succeeded` / `http_request_failed` 可按 `source`、`resourceId`、`version`、`traceId`、`requestId`、`status` 和 `elapsedMs` 检索。调度终态可按 `scheduleId/triggerId` 关联。合成业务失败与真实成功均核对日志。
- 独立审查发现 HTTP 引用工具组合授权至少重复 8 次同模板资源查询。返修在一次授权校验内复用已读资源及当前发布图，最小工具路径静态核对为 2 次，完整工具调试接口另含入口建图与重复 USE 检查。可通过合并既有 SSE Controller 重复入口校验再减少一次查询。
- 从本 worktree 根目录执行 `source scripts/java21-env.sh && mvn -B -o -ntp -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`、`npm --prefix web run build`、`npm --prefix web run verify:sse`、`python3 scripts/verification/capabilities/http-request/verify-isolated.py verify --out evidence/http-request/isolated-20261126-01` 与 `git diff --check`，退出均为 0。隔离验收独立执行，Maven 打包跳过 Maven 测试。

## 2026-11-24

### 恢复工作台刷新后的工具与思考轨迹

- 本机 PostgreSQL 只读核对确认，19:07 的默认聊天运行已保存工具开始、参数、返回和 16 段思考。修复前 Chrome
  可手动回放同一轮，刷新清空页面轨迹缓存后没有主动读取这些事件。
- 工作台在地址中保留已打开的同会话轨迹。对话页恢复时补读所定位或最近的一轮，较早轮次按需回放，正在运行的轮次继续由观察器接收事件。复用现有事件回放接口和
  `runtime_event` 存储。同步[平台业务指南](平台业务指南.md#5-发起任务并查看结果)
  和[对话观测与轨迹](对话观测与轨迹/README.md)。
- 基于 `2bf8c76` 和本地工作区，在仓库根目录用合成 Chrome 探针复现修复前轨迹请求为空，退出 1。修复后执行
  `node scripts/verification/runtime/verify-workbench-trace-browser.mjs`，退出 0。覆盖桌面与
  390px、早期轮次和默认轮次刷新、切换会话中止旧请求、活跃轮观察、读取失败重试、跨会话排除、AG-UI 和标准 SSE。
- `node web/scripts/verify-run-trace.mjs` 通过 6 项，`npm --prefix web run verify:sse` 通过 243 项，均退出 0。从 `web/` 执行
  `node_modules/.bin/vue-tsc --noEmit` 及
  `node_modules/.bin/vite build --outDir /tmp/newplatform-history-trace.rV7uw3/dist`，均退出 0。工作台前端差异通过独立审查。
- 本机 `15174` 开发前端已提供修复后的模块。浏览器回归使用合成 API，真实会话仅核验数据库事件计数。数据库操作限于只读查询。

### 修正默认聊天的资源 ID 传递和调用结果提示

- 管理员测试时，聊天回复汇报了五项失败，对应运行的工具调用数为零。后续实际调用中，联网搜索成功，商城智能体因提交了不存在的 ID
  被拒绝，能源指标脚本因原发布版缺少数据库正文返回 `CONTENT_NOT_FOUND`。
- 默认聊天的目录和详情返回可原样传给调用工具的 `resourceId`，模型按本轮实际调用结果逐项汇报。错误或无权使用的 ID
  提示按名称重新查询，缺正文时提示由维护者恢复。知识权限策略从默认聊天的分页和计数中排除，直接访问返回
  `POLICY_RESOURCE_ONLY`。同步[平台业务指南](平台业务指南.md#5-发起任务并查看结果)、[接口契约](API.md)
  与[系统架构](ARCHITECTURE.md)。沿用现有存储，无 DDL 或迁移。
- `default_chat_resource` 按 `runId`、`requestId`、`callId` 记录成功、失败、耗时与错误码。目录新增的是原 SQL
  中的筛选条件。无依赖工具直调路径按源码核对会读取 `ResourceMapper.find` 9 次，默认模型入口检查、目标快照装配、能力入口检查各
  3 次。可在单次校验中复用已查资源行，并保留每次调用的当前授权校验。
- 基于 `2bf8c76` 和本地工作区，从仓库根目录执行
  `source scripts/java21-env.sh && mvn -B -o -ntp -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`
  ，退出 0。
  `bash scripts/verification/resource_creation/verify-local.sh` 修复前在目录 ID 断言退出 1，修复后默认聊天 41 项、创建 52
  项退出 0。探针使用内存 Mapper、真实 Java 身份查询和回环模型，覆盖目录 ID 委派、撤权、知识策略分页及其原绑定选项、失败日志和调用成功审计。源码通过独立审查。
- 本机 PostgreSQL 9.2 只读抽查验证，截图中的五个资源按新目录条件匹配四个，另一个仍可在知识权限策略选项中使用。脚本源文件
  SHA-256 与发布包一致，本地 Python 使用截图参数输出 220000 MWh。现有数据库正文尚待授权恢复，运行服务尚待更新复测。

### 从默认 Agent 资源范围移除模型和工作流

- 默认 Agent 的通用资源目录、直接详情和调用、创建候选工具排除模型与工作流。类型范围参与 MyBatis 的分页和计数。
  后续对话过滤历史候选工具返回的原始数据。创建预览由用户按发布态、`USE` 和模型能力选择完整候选，计划入口可在预览补选。
  同步[平台业务指南](平台业务指南.md#5-发起任务并查看结果)、[接口契约](API.md)和[系统架构](ARCHITECTURE.md)。沿用现有表结构。
- 默认 Agent 调用日志沿用 `default_chat_resource`，按 `runId`、`requestId`、`callId` 查拒绝原因与耗时。
- 基于 `2bf8c76` 及本地工作区，从仓库根目录在 JDK 21 下执行
  `mvn -B -o -ntp -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`，退出 0。
  `bash scripts/verification/resource_creation/verify-local.sh` 退出 0，默认聊天专项 29 项、创建回归 52 项。覆盖 MyBatis
  列表与计数、直接 ID 拒绝、旧候选裁剪和第 25 项表单候选。
  回环 Chrome 使用后端生成的 A2UI，1440px 与 375px 的对话模型选择通过。
  `node web/scripts/verify-resource-creation.mjs --suite renderer`、`--suite protocol` 和
  `npm --prefix web run verify:sse` 分别通过 15、76 和 243 项。
  以构建产物依赖运行 `DevReturnProbe all` 通过 274 项。独立复审通过。真实数据库和业务环境部署未执行。

### 默认聊天使用当前用户的已发布资源

- 默认聊天按用户 `USE` 权限查找已发布资源并按需调用。委派智能体使用目标自己的发布版本、模型和绑定能力。
  工作流在本人会话中独立受理。后续对话保留已显示的问答，历史资源工具参数和结果按当前授权重新获取。
  沿用发布快照和 Run 存储，无新增 DDL 或迁移。
  同步[平台业务指南](平台业务指南.md#5-发起任务并查看结果)、[系统架构](ARCHITECTURE.md)和[接口契约](API.md)。
- 调用和发现记录 `default_chat_resource` 日志，按 `runId`、`requestId` 或 `callId` 检索。记录状态、耗时和错误码。
  无依赖的直接工具调用按代码路径读取同一 `ResourceMapper.find` SQL 模板 8 次，来自默认模型校验、目标快照和能力权限校验。
  可在每次权限校验内复用当前资源查询结果，保留跨调用的撤权检查。业务库时延待实测。
- 基于 `2bf8c76` 工作区，从仓库根目录在 JDK 21 下执行
  `mvn -B -o -ntp -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`，退出 0。
  执行 `bash scripts/verification/resource_creation/verify-local.sh`，默认聊天专项 17 项、创建回归 51 项，退出 0。
  另以构建产物的 `BOOT-INF/lib` 运行 `DevReturnProbe all`，274 项退出 0。
  执行 `node web/scripts/verify-resource-creation.mjs --suite protocol` 和 `npm --prefix web run verify:sse`，分别 76 项和
  243 项通过。
  Java 专项使用内存 Mapper 和回环模型，覆盖委派、撤权、两轮对话、工具失败、纯文本模型及工作流受理。
  独立复审通过。真实数据库、外部模型及业务环境部署未执行。

### 新建智能体默认使用普通聊天框

- 手动新建智能体的「输入参数 Schema」默认填入 `{}`，发布后可直接在普通聊天框输入自然语言。
  已有智能体的对话读取其发布版本配置，无需数据库迁移。同步[平台业务指南](平台业务指南.md#3-配置并发布智能体或工作流)。
- 基于 `2bf8c76` 工作区，从仓库根目录执行 `node /tmp/newplatform-agent-input.87rT3O/verify.mjs`。
  修复前复现默认值断言失败，修复后退出 0。Chrome 配合合成 API 验证新建保存、发布、桌面与 375px 窄屏聊天框、发送按钮状态及自定义
  Schema 回显和表单。
  从 `web/` 执行 `node_modules/.bin/vue-tsc --noEmit` 和
  `node_modules/.bin/vite build --outDir /tmp/newplatform-agent-input.87rT3O/dist`，均退出 0。
  业务环境部署和真实模型调用未执行。

### 为投资 Cookie 查人请求附加 GIMS 签名

- 投资适配器向 `GET /rest/getTokenCode` 同时发送用户 Cookie 及既有 GIMS 的 `ak`、`timestamp`、`signature` 校验头。服务端使用既有
  GIMS 配置和同源校验。
  出站日志记录签名时间戳，`ak`、`signature`、Cookie 值继续脱敏。无新增 DDL。
  同步[投资接入说明](认证与单点登录/05-业务适配器与接入规范.md#投资同源-cookie-登录)、[接口契约](API.md#16-统一外部票据认证与管理员配置)、
  [系统架构](ARCHITECTURE.md)和[部署指南](DEPLOYMENT.md#13-外部票据认证增量与入口)。
- 在 `df64492` 及当前工作区改动上，从仓库根目录执行
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -B -o -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  退出 0。执行
  `PATH="/usr/bin:$PATH" NEWPLATFORM_JAVA_HOME=$(/usr/libexec/java_home -v 21) EXTERNAL_AUTH_EVIDENCE_DIR=/tmp/investment-sso-sign.KDYY9B/final bash scripts/verification/identity/external-auth/verify.sh`，
  136 项退出 0。修复前合成投资端对缺签名 GET 返回 401，修复后通过签名、平台会话、跨源拒绝、缺签名配置及日志脱敏检查。目标环境部署和真实投资接口待复测。

### 补齐投资 Cookie 查人出站日志

- 按 `requestId` 记录投资 Cookie 查人的请求头、上游 HTTP 状态、响应类型与返参摘要。Cookie 值脱敏，保留名称、各值长度和整条出站头的
  SHA-256。
  连接、超时或解码异常记录异常类型。同步[投资同源 Cookie 接入说明](认证与单点登录/05-业务适配器与接入规范.md#投资同源-cookie-登录)
  。沿用认证配置和表结构。
- 在 `df64492` 加当前工作区改动上，从仓库根目录执行
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -B -o -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  退出 0。执行
  `PATH="/usr/bin:$PATH" NEWPLATFORM_JAVA_HOME=$(/usr/libexec/java_home -v 21) EXTERNAL_AUTH_EVIDENCE_DIR=/tmp/investment-cookie-log.CQLta2/final bash scripts/verification/identity/external-auth/verify.sh`，
  132 项退出 0，覆盖回环正常登录、302 的返参、连接和解码异常、超时、超限正文及凭证脱敏。独立审查未发现阻塞问题。目标环境部署和真实投资接口复测待执行。

### 修复认证入口列表的部署前缀

- 认证入口列表使用页面域名、Vue Router 基路径和入口标识生成完整地址。部署在 `/agentPlatform/`
  下时，入口链接带上该前缀。沿用现有连接器配置和认证路由，无新增 DDL。
  同步[部署指南](DEPLOYMENT.md#61-agentplatform-静态入口)。
- 基线为 `df64492` 工作区。从 `web/` 运行 `node_modules/.bin/vue-tsc --noEmit` 和
  `node_modules/.bin/vite build --outDir /tmp/auth-entry-link.19f4vQ/after`，均退出 0。
  以仓库 Nginx 片段配合回环合成 API，用 Chrome 对比修复前后构建。修复前根路径通过，`/agentPlatform/`
  桌面用例复现缺前缀。修复后三个用例通过，覆盖根路径桌面以及前缀部署的桌面和窄屏，`nginx -t` 退出 0。
  真实投资接口和目标环境发布未执行。

### 投资助手同源 Cookie 单点登录

- 投资助手顶部的「打开智能体平台」在新标签页访问 `/agentPlatform/auth/ticket/investment`。平台沿用统一入口，从 `Cookie`
  请求头取得投资凭证，
  调用投资连接器配置的 `GET /rest/getTokenCode`，以唯一 `loginName` 映射账号，并按根到当前组织顺序保存组织链。投资会话支持平台退出后重新登录，
  标准票据继续单次核销。沿用现有认证配置、身份映射和会话表，无新增 DDL。
- 平台在 `org1028` 的 `df64492` 工作区改动，前端在独立 `investment-agent-ui` 仓库的 `login1124` 基线 `7543e4e` 上改动。
  同步 [接口契约](API.md#16-统一外部票据认证与管理员配置)、[部署指南](DEPLOYMENT.md#13-外部票据认证增量与入口)、
  [系统架构](ARCHITECTURE.md)、[接入规范](认证与单点登录/05-业务适配器与接入规范.md#投资同源-cookie-登录) 和投资前端
  README。
- 从平台仓库根目录执行
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -B -o -f server/pom.xml "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  退出 0。从同一目录执行
  `PATH="/usr/bin:$PATH" NEWPLATFORM_JAVA_HOME=$(/usr/libexec/java_home -v 21) EXTERNAL_AUTH_EVIDENCE_DIR=/tmp/investment-platform-sso.iwtv5D/final-platform bash scripts/verification/identity/external-auth/verify.sh`，
  回环 WebFlux、合成投资 HTTP、内存 Mapper 与事务替身覆盖首次登录、注销后重新登录、失效拒绝和标准票据兼容，119 项退出 0。
- 从投资前端仓库根目录执行
  `node_modules/.bin/vite build --config vite.remote.config.js --outDir /tmp/investment-platform-sso.iwtv5D/after` 和
  `node /tmp/investment-platform-sso.iwtv5D/browser.cjs "$PWD" /tmp/investment-platform-sso.iwtv5D/after after`，
  构建与 Chrome 同源浏览器验证退出 0，验证 9 项，包含配置前缀隔离、新标签页、HttpOnly Cookie 与窄屏。既有
  `node scripts/verify-company-chat.mjs` 96 项退出 0。
- 线上投资 Cookie 的路径、真实接口、目标网关和真实数据库待环境联调。单次登录耗时由上游查人及平台身份与组织写入组成。
  既有外部组织映射查询按所有路径逐节点执行，累计 6 个节点时同一 SQL 查询 6 次。已有 3 个下级组织映射时，根查验 1 次加下级查验和保存各
  3 次，
  使平台组织详情查询执行 7 次。可批量读取外部映射与平台组织行，在同一短事务中复用查询结果。

### 补充接口性能汇报规则

- 新增或改造接口时，汇报单次方法调用中同一 SQL 执行超过 5 次的情况，以及可能使普通接口在正常业务数据量下耗时超过 5
  秒的操作。汇报同时给出可执行的解决方案。 [协作规则](../AGENTS.md#接口性能汇报)
- 本次更新协作规则文档。`git diff --check -- AGENTS.md docs/CHANGELOG.md` 退出 0，阈值、汇报要求和文档链接的静态核对通过。

### 消除知识库统计的逐条查询

- 知识库统计用两条 SQL 读取文档与活动代际元数据，并按文档和代际聚合有效切片。覆盖重建期间使用历史活动代际、旧切片角色和父子分块规则。
  沿用现有接口权限、返回字段和 `kb_document`、`kb_index_generation`、`kb_chunk`
  的表和索引，无需迁移。 [接口契约](API.md#13-知识库分块策略)
- 基线为 `b70fcd1` 加本次工作区改动。本机 PostgreSQL 9.2.23 的只读 MyBatis 服务层探针验证 11 个样本的全部统计字段一致。
  517 份文档、3,058 条切片样本的统计 SQL 从 3,577 次降至 2 次，三轮服务层耗时从 783–807 ms 降至 16–25 ms。
  探针使用权限和资源配置替身。合成 SQL 样本验证活动代际、旧任务回退、角色为空和墓碑过滤。
- 从仓库根目录加载 `source scripts/java21-env.sh`，将 `server/pom.xml` 与 `server/src` 复制到 `$statistics_build/server`
  ，执行
  `mvn -B -o -f "$statistics_build/server/pom.xml" "-Dmaven.repo.local=$PWD/.cache/m2" -DskipTests package`，退出 0。
  执行 `bash scripts/verification/knowledge/chunking/verify-persistence.sh` 与
  `bash scripts/verification/knowledge/vector/verify-persistence.sh`，
  分别通过 61、136 项断言，均退出 0。独立代码审查未发现需要修复的问题。目标环境的 HTTP 耗时待验证。

## 2026-11-23

### 补充平台现有能力与后期规划

- 以 `org1028` 的 `29848e23` 为依据梳理工作台、资源、附件与知识、认证与治理能力。记录在线预览附件、插件沙箱、HTTP
  能力定义、从材料提取能力及认证与自动化复用的建设目标。同步文档索引。本次只涉及文档，无接口或迁移影响。 [平台现有能力](平台现有能力.md) · [平台后期规划](平台后期规划.md) · [文档索引](README.md)
- 从仓库根目录执行 `git diff --check`，退出 0。两份新增文档各用 `git diff --no-index --check /dev/null <文件>` 检查，因有新增内容退出
  1，均无空白诊断。用 `/usr/bin/python3 -` 核对 UTF-8、规划条目、相对链接和源码行号，退出 0。本轮为静态文档核对，运行环境和规划目标未验收。

### 补充系统架构导读与平台业务指南

- 面向技术评审、产品、运营和验收补齐登录授权、发布分配、工作台运行与
  SSE、知识处理和开放调用的说明。新增七项业务验收建议，注明源码、部署和设计材料的适用边界。 [系统架构导读](系统架构导读.md) · [平台业务指南](平台业务指南.md)
- 文档基线为 `org1028` 的 `29848e23`，覆盖链路无相关未提交实现。同步阅读导航，按源码勘误子公司接入说明的 API Key
  范围与菜单名称。本次交付仅改文档，无接口、配置或数据库迁移影响。 [文档索引](README.md) · [子公司 API 接入说明](工作台与开放平台/03-子公司API接入说明.md)
- 从仓库根目录运行 `git diff --check`，退出 0。两份新增 Markdown 分别用 `git diff --no-index --check /dev/null <文件>`
  检查，均因存在新增内容退出 1，空白问题诊断为 0。用 `/usr/bin/python3 -` 执行静态文档检查，退出 0，核对
  UTF-8、新增相对链接和标题锚点、源码行号与版本标记。浏览器、真实服务、数据库和业务验收场景未执行。

### 增加当前服务日志查询

- 后端可用自定义 `GET` 路径查询当前实例的服务日志，独立密钥通过 `X-Internal-Log-Key` 传入，默认关闭。日志源、路径和密钥由部署配置。
  支持头尾、行号区间、关键词和诊断字段、上下文、计数和增量追读。响应按已知凭据模式脱敏，读取和响应分别使用 8 MiB 和 1 MiB 限额。
  文件轮转和实例变化使旧游标过期。升级沿用现有数据库结构，无
  DDL。 [部署指南](DEPLOYMENT.md#62-当前服务日志查询) · [接口契约](API.md#当前服务日志查询)
- 基线为 `9eb4df5` 加本次工作区后端改动。从仓库根目录复制后端源码到 `$log_query_build_dir/server`，加载
  `source scripts/java21-env.sh`，执行
  `mvn -B -o -f "$log_query_build_dir/server/pom.xml" "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`，
  退出 0。执行
  `SERVICE_LOG_QUERY_JAR="$log_query_build_dir/server/target/newplatform-server-1.0.0.jar" bash scripts/verification/operations/verify-service-log-query.sh`，
  退出 0，回环 HTTP 与合成日志通过 274 项断言，覆盖鉴权、配置路由、过滤、分页、脱敏、日志轮转和限额。独立审查发现的跨扫描窗口上下文遗漏已修复并复审。
- 将部署示例放入临时 Nginx 配置，执行
  `nginx -t -p "$log_query_build_dir/nginx/" -c "$log_query_build_dir/nginx/nginx.conf"`，退出 0。
  本地构建及验证证据在 `evidence/operations-log-query-20261123.NKxcrT/`。生产设备的实际文件权限、代理路由和容量尚未验证。

### 修复投资附件计划的项目授权身份

- 手动触发按认证发起人登记和去重，执行时刷新该人员的权限。只采集其在 GIMS 获准的境外项目，新库归发起人，既有目标沿用原库和原所有者。
  凌晨计划由平台本地管理员维护资源，项目采集和后台索引分别以 `v_liyu` 读取当前 GIMS 授权。项目授权失败单列，继续处理全局资料。
- 触发身份和索引来源复用 `auto_trigger.owner_principal_id` 和 `kb_job.operation_options_json`，无新增
  DDL。补充触发入口、授权项目数、耗时和失败日志，
  可用 `triggerId` 查采集，用 `taskId`
  查入库。 [接口说明](API.md#15-项目知识库策略与资源门控) · [架构](ARCHITECTURE.md#61-项目知识库策略资源)
  · [部署](DEPLOYMENT.md#12-项目知识库策略-011012-增量) · [排查和全局库检查](业务知识权限/05-附件重建实施与试跑记录.md#查看同步运行日志)
- 在 `761070f` 加当前工作区改动上复制源码至临时目录，以 JDK 21 执行
  `mvn -B -o -f server/pom.xml "-Dmaven.repo.local=$attachment_repo/.cache/m2" -DskipTests clean package` 和
  `bash scripts/verification/knowledge/verify-attachment-migration.sh`，均退出 0，11 个专项共 1,200 项断言通过。
  回归覆盖真实发起人、分别去重、项目过滤、新旧库归属、定时 GIMS 请求及实际后台 Worker 的授权和撤权。核对手动、定时、授权失败和索引失败的日志输出。
- 独立审查发现的定时索引身份问题已按任务来源修复并通过复查。实际生产 GIMS 权限和全局库状态待验证。

### 补齐附件同步失败诊断

- 为附件自动化保留采集失败的环节、平台错误码、异常类型、数据库 SQLState 和上游 HTTP 状态。采集汇总按来源类型列出失败数，入库失败关联任务和阶段。
  日志使用固定诊断字段，通过既有后端日志出口发布，沿用现有配置和表结构。 [附件同步排查](业务知识权限/05-附件重建实施与试跑记录.md#查看同步运行日志)
- 在 `f1330b3` 加本次后端源码改动上，将源码及专项脚本复制到临时目录，以 JDK 21 执行
  `mvn -B -o -f server/pom.xml "-Dmaven.repo.local=$attachment_repo/.cache/m2" -DskipTests clean package` 和
  `bash scripts/verification/knowledge/verify-attachment-migration.sh`，均退出 0，11 个专项共 1,145 项断言。
  覆盖模拟 SQL 权限错误及下游 HTTP 401，并核对新增告警的输出字段。
- 在同一临时目录执行 `java -cp 'server/target/classes:BOOT-INF/lib/*' AttachmentSummaryLogProbe.java`，退出 0，5 项断言覆盖
  19 项合成采集失败的分类汇总和入库失败告警。真实生产触发待验证。

### 降低保留归档开始日志级别

- 保留归档每轮扫描的「开始」消息由 `INFO` 调整为 `DEBUG`，减少常规日志中的周期性输出。结束汇总使用 `INFO`，失败详情使用
  `WARN` 或 `ERROR`。部署沿用现有归档配置和表结构。 [部署指南](DEPLOYMENT.md#4-文件后端与保留策略)
- 从仓库根目录复制 `f1330b3` 的后端源码到临时目录，以 JDK 21 执行
  `mvn -B -o -f "$retention_verify_dir/server/pom.xml" "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`
  ，退出 0。
  从候选包提取依赖后执行
  `java -cp "$retention_verify_dir/server/target/classes:$retention_verify_dir/BOOT-INF/lib/*" "$retention_verify_dir/RetentionLogProbe.java"`，
  退出 0。直接触发周期扫描入口时，`INFO` 只记录结束汇总，`DEBUG` 同时记录开始和结束，调度注解的两个默认延时均为 60 秒。
  验证使用内存 Mapper，未验证部署环境日志。

### 统一应用 YAML 的直接值写法

- `application.yml`、`application-local.yml` 和 `application-prod.yml` 使用直接值，空字段保留键名和冒号。后端在对应 YAML
  配置源映射既有部署环境变量。依赖旧环境变量覆盖的部署需同时更新 JAR 和环境 YAML。
- 项目规则、部署说明和 Qdrant
  只读鉴权命令已同步。 [项目规则](../AGENTS.md#4-常用命令) · [部署配置](DEPLOYMENT.md#2-私有配置与读取顺序) · [Qdrant 鉴权检查](知识库向量连接.md#qdrant-鉴权检查)
- 在 `73aa8cc` 加当前配置改动上，从仓库根目录将后端源码复制到临时目录并用 JDK 21 执行
  `mvn -B -o -f "$config_verify_dir/server/pom.xml" "-Dmaven.repo.local=$PWD/.cache/m2" -Dmaven.test.skip=true package`
  ，退出 0。
- 在临时目录的 `candidate/` 中执行
  `java -cp "../server/target/classes:../libraries/BOOT-INF/lib/*" ../SpringConfigurationProbe.java ..`，退出 0。36 组
  Spring Boot 配置场景逐项比较 47 个属性，共 1692 次核对，另验证了显式命令行地址的优先级。YAML 样式和命令的 Bash、zsh 语法及模拟
  `curl` 检查通过。生产部署和真实 Qdrant 请求未执行。

### 修复审计列表长 ID 重复与越界

- 审计记录及 MCP 调用日志共用的表格允许长文本在单元格内换行。对象优先显示快照名称，缺名称时使用已记录的类型。列表显示简写
  ID，详情支持查看完整标识。「资源与范围」保留资源数量、独立关联资源及授权信息。变更范围为前端展示。 [审计页面说明](操作审计完善方案.md#5-页面权限与历史)
- 在 `73aa8cc` 加本轮前端变更上，从仓库根目录执行 `npm --prefix web run build` 和
  `node evidence/audit-record-layout-20261123/verify-browser.mjs`，均退出 0。Chrome 配合合成 API
  覆盖截图中的两种知识重试记录、长名称、授权信息、详情错误与重试、MCP 列表和 375px 深色表格滚动。`git diff --check`
  及文档链接核对通过。

### 开放知识库删除

- 知识库卡片的「更多操作」新增「删除知识库」，提交前显示目标名称和删除影响。确认框显示提交进度和失败原因，删除后刷新列表并回退到有效页。修正菜单展开后遮挡触发按钮的问题。
- 知识库页和能力目录按同一条件展示删除入口。服务端仅允许所有者和当前平台管理员删除知识库，带 `EDIT` 授权的其他普通用户收到
  `403 PERMISSION_DENIED`。复用现有资源逻辑删除、表结构和 `RESOURCE_DELETED`
  审计，保留历史版本、文档、原件和向量索引。 [接口契约](API.md#删除知识库) · [权限架构](ARCHITECTURE.md#4-身份角色与权限)
- 在 `73aa8cc` 加本轮工作区改动上，从仓库根目录用 JDK 21 和 Node 23.11 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -DskipTests clean package`、
  `bash scripts/verification/knowledge/verify-attachment-migration.sh`、`npm --prefix web run build`，均退出 0。Maven 打包跳过
  Surefire 测试，附件专项单独执行。
- 通过 `unzip -oq server/target/newplatform-server-1.0.0.jar 'BOOT-INF/lib/*.jar' -d "$probe_dir"` 提取依赖，其中
  `probe_dir` 为本地证据目录 `evidence/knowledge-deletion-20261123`。运行
  `java -cp "$PWD/server/target/classes:$probe_dir/BOOT-INF/lib/*" scripts/verification/knowledge/KnowledgeDeletionProbe.java`
  退出 0，10 项检查覆盖本人删除、管理员跨用户删除、撤权和 `EDIT` 越权拒绝、API Key
  拒绝、审计回调和其他资源回归。 [权限探针](../scripts/verification/knowledge/KnowledgeDeletionProbe.java)
- `node evidence/knowledge-deletion-20261123/verify-browser.mjs` 退出 0，Chrome 配合合成 API 覆盖桌面和 375px
  深色布局、两个目录的删除入口、取消、提交禁用、错误重试及分页回退。`git diff --check`
  和新增文档链接核对通过。验证使用隔离的身份和数据，业务库删除和审计落库未实测。

### 增加 Docling 轮询诊断日志

- 知识入库在 `DOCLING_POLL` 记录任务状态、队列位置、耗时与查询失败类型。状态变化时即时记录，稳定状态和反复查询失败各按 30
  秒限频。
  超时汇总显示最后状态、轮询与取结果的次数及最后失败原因。部署沿用现有参数、表结构与日志出口。 [日志查询](知识文档解析.md#查看轮询日志) · [部署指南](DEPLOYMENT.md#34-知识文档解析)
- 在基线 `126c5d9` 加当前工作区改动上，从仓库根目录用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -DskipTests clean package`、
  `bash scripts/verification/knowledge/docling/verify.sh offline` 和
  `bash scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh green`，均退出 0。
  Docling 离线探针通过 102 项断言，持久化通过 3 项，知识检索与重试回归通过 16 个场景和 195 项断言。
  本轮使用回环协议和内存替身验证长期排队、响应无法解码和取结果失败，生产超时原因待现场日志确认。

### 增加附件同步运行日志

- 投资项目及全局附件同步、金属监督附件同步按触发 ID 记录采集阶段和进度、读取附件、等待入库、失败和最终汇总。日志附带入库任务
  ID，
  可继续查解析与索引阶段。两项计划沿用现有后端日志、部署配置和表结构。 [日志查询](业务知识权限/05-附件重建实施与试跑记录.md#查看同步运行日志) · [部署指南](DEPLOYMENT.md#5-构建启停与就绪)
- 在基线 `126c5d9` 加本次工作区改动上，从仓库根目录用 JDK 21 执行
  `mvn -B -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -DskipTests clean package` 和
  `bash scripts/verification/knowledge/verify-attachment-migration.sh`，均退出 0，11 个专项共 1135 项断言通过。
  补充内存 Mapper 验证覆盖两项任务的入库等待及成功、失败汇总，重复查询期间每次等待只打印一条日志。远程发布和真实上游运行待验证。

### 规定新建表的应用账号赋权

- 生产附件台账出现表权限不足后，在项目规则和数据迁移规范中要求每条新增的 `CREATE TABLE` 后紧跟同表的 `GRANT`，向
  `misdb_gims`
  授予应用实际使用的权限。[项目规则](../AGENTS.md#6-安全与操作边界) · [数据迁移规范](standards/backend/data-migration.md#5-增量变更要求)
- 本次交付为文档规范，适用于后续新增 DDL。仓库根目录执行 `git diff --check` 和相对链接核对，均退出 0，两处规则一致，两处链接有效。

### 实现操作审计历史明细与覆盖

资源、资源包与平台角色按操作时的对象、变更、受众及授予内容生成审计明细。首期成功事件与业务在同一事务提交，
后续管理结果在业务完成后独立写入，拒绝和失败保存稳定错误码。审计页面、详情和明细导出复用服务端权限。
明细沿用现有 `ops_audit_event.details`，无需数据库迁移。旧事件及默认 CSV 列保持兼容。
[操作审计完善方案](操作审计完善方案.md) · [接口](API.md#操作审计列表明细和导出) · [运维](DEPLOYMENT.md#操作审计与摘要链) · [前端规范](standards/frontend/README.md#8-界面层级与视觉约定)

| 操作入口（HTTP 路径省略 `/api`）                                                                                                         | 审计动作及字段                                                                                                                                                                       | 可执行主体                   |
|--------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------|
| `POST /resources`、`PUT /resources/{id}`、`POST /resources/{id}/publish`、`POST /resources/{id}/disable`、`DELETE /resources/{id}` | `RESOURCE_CREATED/UPDATED/PUBLISHED/ENABLED/DISABLED/DELETED`。对象名、草稿或发布版本、状态、归属、允许的差异和冻结依赖。                                                                                   | 具备创建资格或相应资源动作的操作者。      |
| `POST /scripts/{id}/versions`、`POST /skills/import`、`POST /mcp-connections/{id}/discover`                                      | `SCRIPT_VERSION_UPLOADED`、`SKILL_PACKAGE_IMPORTED`、`MCP_TOOLS_DISCOVERED`。包版本 ID 或工具数及草稿版本。                                                                                   | 资源编辑者。                  |
| `POST /resource-bundles`、`PUT` 和 `DELETE /resource-bundles/{id}`                                                               | `RESOURCE_BUNDLE_CREATED/UPDATED/DELETED`。成员和菜单前后变化与既有授权关系。                                                                                                                   | 具备包管理资格且能转授成员的操作者。      |
| `POST /resource-bundle-grants`、`POST /resource-bundle-grants/batch`、`DELETE /resource-bundle-grants/{id}`                      | `RESOURCE_BUNDLE_GRANTED/GRANT_REVOKED`。直接授权来源、关系、受众、范围、动作和当时有效成员。                                                                                                            | 具备转授资格及主体范围的操作者。        |
| `POST /roles`、`PUT /roles/{id}`、`POST /role-assignments` 和 `/batch`、`DELETE /role-assignments/{id}`                            | `ROLE_SAVED/ASSIGNED/ASSIGNMENT_REVOKED`。资格、启停差异、逐包动作、受众与关系。                                                                                                                  | 平台管理员。                  |
| `POST /api-keys`、`PUT` 和 `DELETE /api-keys/{id}`、`POST /api-keys/{id}/rotate` 和 `/revoke`                                      | `API_KEY_CREATE/UPDATE/BINDINGS_UPDATE/DELETE/ROTATE/REVOKE`。Key ID、允许的名称及记录版本。                                                                                               | 平台管理员。                  |
| `GET /identity/users?source=userhub`、`POST /identity/users/{id}/refresh`、`POST /identity/organizations/sync`、夜间组织同步            | `USER_DIRECTORY_SYNC`、`USER_REFRESH`、`ORGANIZATION_SYNC`、`ORGANIZATION_SYNC_COMPLETED`。关联人员或同步批次。                                                                             | 具备现有目录范围的人员、平台管理员或本地调度。 |
| `POST /credentials`、`POST /knowledge-vector-credentials`、`POST /operations/quotas`                                             | `CREDENTIAL_SAVED`、`KNOWLEDGE_VECTOR_CREDENTIAL_CREATE`、`QUOTA_SAVED`。安全对象标识。                                                                                                 | 平台管理员或原向量凭证授权主体。        |
| `PUT /operations/retention`、`POST /operations/retention/archive`、归档任务                                                          | `RETENTION_POLICY_SAVE`、`RETENTION_ARCHIVE_REQUESTED`、`RETENTION_ARCHIVE_COMPLETED/DISABLED_OR_EMPTY/PARTIAL_FAILED/FAILED`。手工请求、实际归档或失败记录终态，使用真实任务 ID 关联。                    | 平台管理员或本地调度。             |
| `POST /schedules`、`PUT` 和 `DELETE /schedules/{id}`、`POST /schedules/{id}/trigger`、调度执行                                         | `SCHEDULE_CREATE/UPDATE/DELETE`、`SCHEDULE_TRIGGER_ACCEPTED`、`SCHEDULE_TRIGGER_COMPLETED/CANCELLED/SKIPPED_MISFIRE/SKIPPED_OVERLAP/SKIPPED_QUEUE_FULL`。记录计划或实际触发 ID，幂等重取沿用原事件。 | 计划所有者或现有系统任务主体。         |
| `POST /knowledge-attachment-migrations` 和计划内部附件重建                                                                              | `ATTACHMENT_MIGRATION_ACCEPTED`、`ATTACHMENT_MIGRATION_JOB_LINKED`、`ATTACHMENT_MIGRATION_COLLECTION_COMPLETED`。后台最终状态查触发账本，索引状态查知识任务。                                          | 平台管理员及现有定时任务。           |
| `/knowledge-spaces/{id}/documents` 维护、切片读取、重试、重建、检索和 `/jobs/{id}/retry`                                                        | `KNOWLEDGE_DOCUMENT_*`、`KNOWLEDGE_SEARCHED`、`KNOWLEDGE_REBUILD_REQUESTED`、`KNOWLEDGE_JOB_RETRY_REQUESTED`。保存知识库、文档或任务 ID。                                                     | 知识库和文档的原授权主体。           |
| `/graphs/{id}` 下实体、关系、合并、读取、抽取、重建                                                                                              | `GRAPH_ENTITY_*`、`GRAPH_RELATION_*`、`GRAPH_ENTITIES_MERGED`、图谱读取及抽取受理或执行动作。执行后关联抽取任务号。                                                                                        | 具备原图谱读取或编辑动作的操作者。       |
| `/files` 上传、下载、预览、修改和删除，`/file-folders` 创建、修改和删除                                                                               | `FILE_*` 和 `FILE_FOLDER_*`。保存 ID，下载及预览记录成功打开句柄。                                                                                                                               | 文件或目录的原授权主体。            |
| `/sessions` 创建、读消息、更新、删除，`/session-shares` 创建、读取、撤销                                                                            | `SESSION_*`、`SESSION_SHARE_*`。保留既有归属，分享读取只保存动作与结果。                                                                                                                            | 会话所有者或通过原分享校验的读取者。      |

以上事件的查询入口为 [审计列表、详情和明细 CSV](API.md#操作审计列表明细和导出)。平台管理员可查询治理元数据，
普通用户按本人操作查询。资源包与角色维护涉及的其他受众仅在管理员明细中返回。

- 本轮以 `org1028@c0e759b` 的未提交实现为基准。仓库根目录执行
  `source scripts/java21-env.sh && mvn -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -DskipTests clean package`，
  退出 0，候选 JAR SHA-256 为 `77641312cff5e0df6c35790cae49ce4bbc6feac8aeadf05003224d15d60f4f16`。
- 仓库根目录执行 `bash scripts/verification/operations/verify-audit-http-isolated.sh`，退出 0。PostgreSQL 9.2.23
  与回环 HTTP 通过 138 项断言，覆盖资源生命周期、旧发布和授权记录、批量授权、普通用户读取范围、配额拒绝和失败、状态筛选、明细
  CSV、
  并发写入与链校验。分别注入业务保存、审计插入、链头更新和批量第二条审计失败，核对业务记录、审计和链头回滚。
  HTTP 与 SQL 场景耗时 2.75 秒，日志位于本地 `evidence/operations-audit-http-20261122T165521Z/`。
  用量概览、运行追踪、用量账本和 MCP 日志通过空数据接口回归。
- 无业务服务探针通过。审计查询与 CSV 91 项，附件模型资源 58 项，已清理成员 88 项，批量授权 385 项，管理员权限 115 项，
  计划终态 239 项，目录同步 382 项，归档和 API Key 51 项，对话式创建 51 项。各探针的内存 Mapper、事务替身和本地协议证据
  与隔离数据库结果分别记录。前端 SSE 解析 `npm --prefix web run verify:sse` 通过 243 项。
- `npm --prefix web run build`、`git diff --check` 均退出 0。Playwright 使用模拟 API 检查桌面与 394px 窄屏，
  覆盖历史缺项、角色绑定清单、详情加载失败后重试、导出筛选和长名称，证据在本地 `evidence/operations-audit-ui/`。
- 生产部署、业务数据库容量和真实用户中心、MCP、图谱模型与附件上游联调未执行。

## 2026-11-22

### 更新附件自动化模型配置与历史验证边界

- **范围**：同步部署、API、架构、附件重建专题、隔离试跑说明和根 README。固定任务改为从运行 profile 的文件配置取得
  Embedding/vision 连接，服务端创建或复用不含密钥的真实模型资源与发布依赖；投资策略使用 `INVESTMENT_PROJECT_V1`，可在多匹配时由
  `policy-resource-id` 指定。向量连接沿用 `platform.knowledge.vector`。
- **兼容与迁移**：固定任务不再要求调用方提供模型 ID或按唯一匹配选择模型；手动迁移缺省读取文件配置，显式旧模型 ID 保持兼容。替换
  API Key 不会重作附件；有数据的旧库更换 Embedding 绑定或版本须管理员主动完整重建。
- **验证证据**：主代理在仓库根目录以 JDK 21 执行
  `mvn -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -DskipTests clean package`，候选 SHA-256
  `a4684b3a99edc52a7fcb4fc8a77eecbea6c0f818cb7a44a07417712b2d15d525`，构建成功；
  `bash scripts/verification/knowledge/verify-attachment-migration.sh` 的 11 项专项共 1,010
  个断言全绿，覆盖新旧库和完整显式重建时上游漏报历史件的原文件复用；
  `bash scripts/verification/capabilities/attachment-models/verify.sh` 的文件协议 649 项及原 SSE 回归 50
  项通过。以上为本轮候选构建与本地定向验证。
- **验证边界**：原 79 项 HTTP 与 732 项 Java 探针属于旧实现历史，不作为本轮证明。新候选隔离 HTTP
  试跑结果待补充；生产部署、真实模型与真实业务源未验证。未执行生产数据库操作、部署或重启。

### 补充资源与授权操作的审计完善方案

-
根据审计页无法回答具体对象、受众和资源清单的问题，核对资源、资源包、角色及审计写入和查询。方案覆盖操作时明细、摘要链写入、历史兼容、权限和导出，按资源及授权、其他管理操作、覆盖验收三步实施。[操作审计完善方案](操作审计完善方案.md) · [文档索引](README.md)
- 本轮交付待评审设计。依据为本地 `org1028@f8d4ed0` 及当前工作区。仓库根目录的 `git diff --check -- docs` 与
  `/usr/bin/python3` 定向核对均退出 0，验证方案中 27 处引用，以及资源、资源包、角色、摘要链、查询范围和审计白名单的现状说明。事务、接口、数据库和浏览器效果留待实施验收。

### 中文显示运行治理的审计模块与动作

- 审计记录和 MCP 调用日志按现有资源类型和动作码显示中文。动作、模块可通过中文名称或审计编码精确筛选，CSV
  和诊断详情继续使用原始审计字段。常规资源操作展示资源
  ID。实际能力调用缺少名称时显示「调用名未记录」。[前端规范](standards/frontend/README.md#8-界面层级与视觉约定)
- 在仓库根目录运行 `npm --prefix web run build`、`node /tmp/newplatform-audit-ui.9fDOEL/verify.mjs` 和 `git diff --check`
  ，均退出 0。
  合成浏览器回归通过 8 项，覆盖审计行展示、历史编码、中文筛选、CSV 导出、加载失败重试、桌面及 390 像素窄屏的浅色和深色主题。
  验证范围为本地前端，生产部署和真实审计数据未核验。

### 实施投资与金属监督附件重建并启动隔离试点

- 增加系统托管的 `system-investment-attachments` 与 `system-metal-attachments` 固定 HTTP 计划及 016
  增量；更新接口、架构、部署、数据迁移、项目入口和隔离试跑说明。计划每日 01:00（`Asia/Shanghai`
  ），自动处理新来源、可靠版本变化和明确撤回，并对稳定来源下载地址轮换复用已登记回执。
- JDK 21 后端 Maven package、前端构建、合成 UI 浏览器、附件专项 Java 探针和隔离 HTTP
  试点均已验证。试点结果、执行主体、权限边界、未覆盖的真实上游/生产环境及证据目录见[系统自动化试点结果](业务知识权限/05-附件重建实施与试跑记录.md#4-系统自动化试点)
  。未执行生产 DDL、部署或重启。

- 增加管理员采集接口、015 增量和五张关系表，接入 GIMS 五阶段、三类全局资料及 MIMS 分页下载和原版图纸提示词。按库去重原件，按来源和阶段保留引用，索引任务提交后启动。
- 修复 Run 授权快照丢失、显式工作流跨项目检索、图纸报告截断和失败重试，以及 GIMS 在新 WebClient 上未发送正确 JSON
  正文的问题。新库授权沿用已发布资源和平台资源包。
- 在独立 PostgreSQL 9.2.23、Qdrant 1.14.1 和启动的应用上完成 88 项受控 HTTP 检查。首轮固定样本产生 13 份文档和 23
  个实际向量点。普通用户资源包授权与撤权、跨项目拒绝、重跑计数稳定、阶段换件和真实向量丢点修复均通过。具体命令、回执、模型来源及验证范围见[实施与试跑记录](业务知识权限/05-附件重建实施与试跑记录.md)。[接口说明](API.md) · [部署与配置](DEPLOYMENT.md)

- 真实金属 PDF 两份沿用三份原提示词和 16,384 token 上限。一份索引 13 点，检索命中第 1 页，重跑新增视觉调用为
  0。另一份未通过完整结束校验，保留失败回执和 0 点。针对供应方流式坏帧增加一次完整响应恢复，保留已知失败用量；JDK 21 打包与
  50 项模型协议检查通过。
- 从 GIMS 取得的一份 23,376 字节全局 DOCX 经限量清单回放和正式迁移接口验证。原件经官方 Docling Serve 1.38.2 重建后，11
  个实际向量点与切片一致，正常搜索 3 条结果均指向同一文档。9 个临时回环端口已关闭，独立试点数据离线保留。国外项目目录及全局分类实时直连均遇上游
  502，实际国外项目附件待源端恢复后补验。

### 确定附件重建使用新库并补充上传去重和表名

- 按业务确认，三类目标知识库均在首轮新建，金属监督没有手工上传文件，以 MIMS
  现行清单为来源。项目、投资全局和金属监督分别绑定本次创建的目标库。[迁移方案](业务知识权限/04-投资项目与金属监督知识重建方案.md) · [文档索引](README.md)
- 对照本仓 `org1028@2c648610` 的文件上传、二进制存储、知识文档和 MyBatis 映射，说明普通上传每次成功调用都会生成新的文件
  ID。补充迁移按目标库复用相同原件、按来源维护阶段和版本、写入中断后续办的设计，并列出文件主表、原文表、知识文档、版本、两类任务表和普通上传的个人文件入口表。
- 在新仓根目录运行 `/usr/bin/python3 /tmp/newplatform-attachment-file-tables.ZeQM4F/verify.py` 和
  `git diff --check -- docs`，均退出 0。核对 7 张表的 DDL 和写入映射、当前文档版本与原件的关联、两项业务确认、75 个方案链接（含
  71 处源码行号），并复核 5 个阶段和 3 份原提示词摘要。
- 本次仅更新设计、索引与本记录。迁移来源映射和去重写入待实施，实际上传及数据迁移留待实施验证。

### 明确投资库命名和金属监督既有客户端的迁移方式

- 国外项目知识库改用“GIMS
  项目名称（项目编码）”作为完整展示名，项目绑定和已有库匹配继续使用原始编码。补入同名项目示例和验收条件。[迁移方案](业务知识权限/04-投资项目与金属监督知识重建方案.md) · [文档索引](README.md)
- 根据原仓 `final1113@b1f40573` 的 `mims` 目录写明列表、下载、分页去重、游标及旧公司库写入的实际调用点。以本仓
  `org1028@2c648610` 的文件、知识和模型服务为目标，补充独立的首轮进度、历史原件范围、普通库复用和试点待核事项。
- 在本仓根目录运行 `/usr/bin/python3 /tmp/newplatform-mims-migration-design.EfrdGN/verify.py` 和
  `git diff --check -- docs`，均退出 0。核对 61 个方案链接、57 处源码定位、2 个文档入口、5 个阶段和 3 份原提示词，并比对 MIMS
  上下游调用、模型设置、单文件上限及库名示例。
- 本次为设计修订，影响专题文档、索引和变更记录。实际附件、环境配置、数据库和向量实例留待业务迁移时验收。

### 按单项目阶段附件和原版金属图纸提示词修订入库方案

- 国外投资项目使用 GIMS
  项目原名建库，以项目编码绑定现有策略。改为逐项目、逐阶段收录附件，阶段和业务节点随文档版本、切片及命中引用保留。移除单独生成的项目档案和账号盘点步骤。投资全局三类资料继续共用按资源包分配的默认无策略库。[修订稿](业务知识权限/04-投资项目与金属监督知识重建方案.md) · [文档索引](README.md)
- 对照本仓 `org1028@2c648610`、原仓 `final1113@b1f40573`，核实投资采集可直接使用五个 `AgentExternalApiClient`
  方法。金属列表和下载复用原仓 `MimsAttachmentClient`，图纸识读直接引用三份 `mims-drawing-v1` 原始提示词及其渲染规则，DWG
  在清单阶段跳过。
- 在本仓根目录执行 `/usr/bin/python3 /tmp/newplatform-attachment-design.y7zWMy/verify.py` 和 `git diff --check -- docs`
  ，均退出 0。核对了 42 个方案链接（含 38 处源码定位）、2 个文档入口、5 个阶段编码、5 个 GIMS 方法、2 个 MIMS 方法及 3
  个全局类别。三份原提示词逐字节匹配原仓基线，顺序拼接的 SHA-256 与方案一致。
- 本次仅修订设计、索引和本记录。未执行数据迁移或调用业务接口、模型和向量库，实际资料数量、召回和模型效果留待实施验收。

### 设计国外投资项目、投资全局附件与金属监督知识库重建

以下为前两版设计及对应校验的历史记录。

-
方案覆盖三条采集链路。国外投资项目的基本档案及各阶段附件采用现有项目策略。投资全局附件包含监管与政策文件、项目分析资料、制度文件，三类共用一个默认无策略知识库，通过资源包分配。金属监督单独使用普通知识库及资源包。[重建设计](业务知识权限/04-投资项目与金属监督知识重建方案.md) · [文档索引](README.md)
- 本次补充回查了旧项目调度、GIMS 分类清单、原件下载、发布记录与检索可见性。补入分类盘点、同内容多来源的去重和换版、撤回、权限验收及独立切换。
- 对照旧仓 `final1113@b1f40573`、本仓 `org1028@2c648610` 的本地源码。本次变更仅涉及设计文档、索引和本记录。文中提到的数据迁移、采集任务和解析扩展属于后续实施范围。
- 首版在本仓根目录执行 `git diff --check -- docs` 和本次临时校验脚本 `node /tmp/newplatform-kb-design.2SnTWY/verify.cjs`
  ，均退出 0。当时核对了 31 个方案链接（含 28 处源码定位）、2 个文档入口、7 张 Markdown 表格和 1 个流程图代码块。旧整理的 26＋28
  个源码片段 SHA-256 均匹配当前文件。
- 本轮在本仓根目录执行 `node /tmp/newplatform-global-design.Ru5428/verify.cjs` 和 `git diff --check -- docs`，均退出
  0。核对了更新后的 45 个方案链接、42 处源码定位、2 个文档入口及 3 个 GIMS 分类编码，并检查了流程图、表格和原文格式。
- 线上 GIMS、MIMS、模型、业务库及向量实例均未调用，实际重建数量与耗时留待试点采集。

## 2026-11-13

### 将主子智能体配置调整为同级协作

- **需求/原因**：所有智能体同级，当前智能体可将任务分派给已配置的协作智能体。原编辑器提供主/子角色，协作候选限定 `SUB`
  ，与当前语义不符。
- **范围/改动**：`AgentEditor.vue` 移除角色选择，将页签、绑定与说明改为“协作智能体”；保存统一提交历史兼容值 `MAIN`。
  `ResourceBinding.vue` 移除角色筛选；`ResourcesView.vue` 删除主/子标签并将表头改为“类型”；`agentAssets.ts`
  移除角色展示函数。其他能力、未知依赖、USE权限、自身排除及原有委派执行链保留。新增专项浏览器回归脚本。
- **同步文档
  **：[系统架构](ARCHITECTURE.md)、[接口说明](API.md#智能体协作配置)、[专题入口](智能体配置与能力绑定改造/README.md)、[配置说明](智能体配置与能力绑定改造/04-配置变更说明.md#协作智能体2026-11-13)、[验证记录](智能体配置与能力绑定改造/06-验证记录.md#协作智能体2026-11-13)、[历史交付边界](智能体配置与能力绑定改造/07-最终交付说明.md)、[Web说明](../web/README.md)
  及[测试规范](standards/testing.md)。
- **兼容/迁移**：存量MAIN/SUB及后端旧字段、筛选参数保留兼容，不批量改数据；无数据库、后端协议、依赖、环境或部署变更。
- **版本/环境**：`org1028` 分支、基线 `f296d57` 上的未提交前端修改；Node.js
  23.11.0、现有Vite/Playwright及Chrome，仅使用自有回环服务和合成GET接口。
- **验证**：根目录 `node scripts/verification/assets/verify-agent-collaboration-browser.mjs` 退出0、9组检查通过；
  `AGENT_PROMPT_BROWSER_EVIDENCE_DIR=evidence/agent-collaboration-20261113/prompt-regression node scripts/verification/assets/verify-agent-prompt-browser.mjs`
  退出0；`npm --prefix web run build` 退出0，重新生成包含本轮改动的 `web/dist.zip`
  。压缩包CRC及96个文件逐字节核对通过；独立审查表头残留已修复，桌面/窄屏/深色截图已目视核对。证据在
  `evidence/agent-collaboration-20261113/`。
- **限制**：浏览器为实际组件配合合成接口，没有真实业务写入或模型分派调用；执行链仅静态核对，未部署或重启服务。使用
  `ui-ux-pro-max`、`requesting-code-review`、`receiving-code-review` 与 `verification-before-completion`。

### 修复默认聊天轨迹中的回答增量未合并

- **需求/原因**：默认聊天使用 AG-UI，`TEXT_MESSAGE_CONTENT` 经前端适配后只有 Agent、消息标识，没有 `blockId`
  ；轨迹投影要求完整块标识，导致100段回答显示为100项“回答增量”。
- **范围/改动**：调整 `web/src/lib/runTrace.ts`，回答没有块标识时按运行、Agent、消息合并为“模型回答”；显式内容块、思考和旧缺标识事件保留既有规则。新增
  `web/scripts/verify-run-trace.mjs`，直接覆盖实际 AG-UI 适配链。
- **同步文档
  **：[轨迹入口](对话观测与轨迹/README.md)、[本轮验证记录](对话观测与轨迹/06-验证记录.md#默认聊天回答增量合并修复2026-11-13)、[测试规范](standards/testing.md)、[Web 说明](../web/README.md)
  。无后端接口、权限或数据库迁移影响。
- **版本/环境**：`org1028` 分支、基线 `f296d57` 上的未提交前端改动；Node.js 23.11.0、现有 Vue/Vite、Playwright 与本机
  Chrome。使用合成事件和自有回环 Vite 服务。
- **验证**：仓库根目录执行 `node web/scripts/verify-run-trace.mjs`，修复前退出1，修复后退出0、6组断言通过；
  `node evidence/trace-answer-20261113/check-browser.mjs` 退出0、7组组件检查通过；`npm --prefix web run verify:sse`
  退出0、243项通过；`npm --prefix web run build` 退出0。桌面浅色、深色与375px截图已目视检查，证据在
  `evidence/trace-answer-20261113/`。
- **限制**：未读取用户会话、调用真实模型、部署或重启业务服务；浏览器使用实际组件与合成事件，不代表生产验收。交付使用
  `systematic-debugging`、`ui-ux-pro-max`、`verification-before-completion` 技能。

### 前端 build 自动生成包含 dist 顶层目录的 ZIP

- **需求/原因**：构建后需要可直接传输、解压为 `dist/` 及其内容的压缩包。
- **范围/改动**：`web/package.json` 在类型检查和 Vite 成功后调用新增的 `web/scripts/package-dist.mjs`，使用系统 `zip` 重建
  `web/dist.zip`；压缩失败使构建失败，`.gitignore` 忽略该产物。`scripts/build.sh` 原有 `npm run build` 调用自动覆盖总构建入口，无
  npm 依赖或锁文件变化。
- **同步文档**：[根 README](../README.md)、[开发指南](DEVELOPMENT.md)、[Web 说明](../web/README.md)。构建机需提供 `zip`
  命令，无业务接口或数据迁移影响。
- **版本/环境**：同上基线与工作区，本机 Node.js 23.11.0、`/usr/bin/zip`；产物包含本轮回答轨迹修复。
- **验证**：仓库根目录 `npm --prefix web run build` 退出0并输出 `FRONTEND_ARCHIVE_CREATED`；
  `/usr/bin/python3 evidence/trace-answer-20261113/check-archive.py` 退出0，核对96个文件逐字节一致、ZIP校验、实际解压顶层仅
  `dist/`，并向旧包注入废弃条目后重新打包确认不残留。结果在 `evidence/trace-answer-20261113/archive-result.json`。
- **限制**：未运行无关后端全量构建或部署；总构建入口依据现有调用链核对，未重新执行 Maven/npm ci。系统 `zip`
  缺失的构建机需先具备该命令，Windows 构建未验证。

### 修复生产 API Key 页面被改写后跳到默认聊天

- **需求/原因**：本地正常，生产点击“开放 API Key”进入默认聊天。原 Nginx JS 替换把所有以引号加 `/api`
  开头的字符串加上 `/agentPlatform`，同时误改前端路由和传给公共 API 封装的业务路径；菜单地址仍由后端返回原路径，触发路由兜底。
- **范围/改动**：修正 [Nginx 配置](../scripts/nginx/agent-platform.conf) 的三条替换，只匹配完整 API 地址的 `/api/`
  路径段，并单独改写公共封装的 `fetch(` 请求调用点；同时修复“开放调用审计”，保留懒加载资源、直接 Run 请求及文件链接前缀。
- **同步文档**：更新[部署与配置](DEPLOYMENT.md#61-agentplatform-静态入口)，补充旧规则替换、浏览器强制刷新和两个页面的请求路径检查。
- **兼容/迁移**：现有根路径构建产物无需重新打包；无数据库、权限或接口契约变更。部署时替换已有 assets location 中的旧规则，
  执行 `nginx -t` 后按部署流程重载，并强制刷新浏览器。
- **版本/环境**：`org1028` 分支、基线 `f296d57` 上的未提交配置及文档改动；本机 Nginx 1.27.5、Node.js 23.11.0，使用当前
  `web/dist`、自建回环 Nginx 和合成 HTTP 后端，不连接既有业务服务。
- **验证**：仓库根目录执行 `node evidence/nginx-api-routes-20261113-bvuyJA/verify.mjs`，退出码 0；新旧配置的 `nginx -t`
  均为 0。真实 HTTP 返回的旧 JS 复现两个页面跳到 `/workbench` 及错误的 `/api/agentPlatform/api-keys` 上游路径；
  修正后 Vue Router 菜单匹配、两个 history 页面返回、Key/审计请求路径、懒加载依赖及直接 Run/文件 URL 检查通过。
  证据位于本地忽略目录 `evidence/nginx-api-routes-20261113-bvuyJA/`。`git diff --check` 通过。
- **限制**：未部署、重载生产 Nginx 或修改运行中的业务服务；未进行真实登录、浏览器完整渲染、SSE 或线上业务验收。

### `/agentPlatform` 前端生产 Nginx 路由收口

- **需求/原因**：生产已有 `listen 28090` Nginx 和根 `/api` 等其他系统路由，新平台需要只通过 `/agentPlatform`
  暴露，避免与现有服务混用入口。
- **范围/改动**：将 [Nginx 配置](../scripts/nginx/agent-platform.conf) 改为可嵌入现有 `server {}` 的 location 片段；把
  `/minio/agent/agentPlatform/dist/`、`/agentPlatform/api/`、`/agentPlatform/auth/ticket/`、懒加载 JS/CSS 和 history
  页面统一收口到该前缀，
  转发到当前生产后端 `127.0.0.1:18081`。
- **同步文档**：更新[部署与配置](DEPLOYMENT.md#61-agentplatform-静态入口)和[开发指南](DEVELOPMENT.md)。
- **兼容/迁移**：不改动现有根 `/api`、`/gims` 等路由；当前根路径 dist 及 Vite 依赖表通过 `sub_filter` 兼容，配置假定 Nginx 含
  `http_sub_module`；若生产后端端口不是 `18081`，需同步调整三个上游地址。
- **版本/环境**：`org1028` 分支未提交工作区；保留其他成员已有配置与压缩包改动，未执行生产部署、重启或 Git 操作。
- **验证**：本地使用当前 `web/dist` 通过 Nginx 配置语法检查，并实际验证入口 JS 依赖表将 `assets/ResourcesView...` 改写为
  `agentPlatform/assets/ResourcesView...`，从而返回 `/agentPlatform/assets/...`；同时检查 `/agentPlatform/` HTML 和
  history 页面。未连接生产后端，
  未验证真实登录、SSE 或 HTTPS。
- **限制**：生产机的 Nginx 版本、`http_sub_module`、dist 文件权限、`NEWPLATFORM_PORT` 实际值（当前配置默认 `18081`）和 TLS
  配置仍需部署方核对；没有执行生产部署或重载。

### 修正生产 DDL 的 body 列引用与重复脚本问题

- **需求/原因**：用户在生产 `vsql` 中以遇错即停方式执行整合 DDL，首条错误明确位于 `tool_definition.body` 声明，SQLSTATE 为
  `42601`；补充日志又显示一份完整 DDL 已 `COMMIT`，紧接着重复脚本因已有 `platform_record` 报 `42P07`。
- **范围/改动**：[整合 DDL](../db/newplatform_ddl.sql) 将 `body TEXT` 改为
  `"body" TEXT`；[工具 Mapper](../server/src/main/resources/mapper/assets/ToolDefinitionMapper.xml) 的两项查询、插入和更新同步引用
  `"body"`。工作期间发现本地 DDL 出现两份连续完整内容，核对差异仅为空白后保存副本并去重，保留单个事务；不改 Java/JSON
  字段名、历史增量或已部署对象。
- **同步文档**：更新[数据与迁移规范](standards/backend/data-migration.md#32-生产客户端报错与-body-列兼容2026-11-13)
  ，说明引用标识符、首错定位、失败事务结束及重复文件的提交边界。
- **兼容/迁移**：小写 `"body"` 对应原 PostgreSQL 的同名列，已有原生 PostgreSQL 表无需改列；生产先结束失败事务、核对已提交结构，不能删除模式或反复重跑
  DDL。数据库显示 PostgreSQL 9.2.4 不等同于原生 PostgreSQL 的语法完全兼容。
- **版本/环境**：基线 `93d2cb9`、`org1028` 未提交工作区；用户提供生产 `vsql`/GAUSS 错误输出，本机使用缓存 PostgreSQL 9.2.23
  镜像的任务自有无网络、无端口、无业务挂载临时容器；不连接生产数据库，不启停既有本地业务容器。
- **验证**：在临时容器通过 `psql -X -v ON_ERROR_STOP=1` 依次执行修正后的完整 DDL 和运行 DML，均退出 0；核对 108 张表、1 个小写
  `body` 列、种子计数 `1/3/22/5/6/4/4/1`、空迁移账本。使用当前 `ToolDefinitionMapper.xml` 经 MyBatis 生成
  `find/findForRevisions/insert/update` 的 BoundSql，四项均含 `"body"` 并通过真实 PostgreSQL `EXPLAIN`。静态 XML/单事务完整性及
  `git diff --check` 通过；证据见本地忽略目录 `evidence/vastbase-body-20261113/verified-run/`，临时容器已清理。
- **失败与限制**：初次临时容器探针过早连到初始化用服务，在其关闭时回查失败；下一次暴露并发编辑产生的整份 DDL
  重复，已保留日志与去重前文件，最终在新临时容器重跑通过。用户后续日志可证明第一份生产 DDL 已提交，尚未直接核验生产表数、DML、Mapper
  或其他 Vastbase 语法；未运行应用构建、HTTP 或真实外部联调，未提交或推送。

### 本地 PostgreSQL 9.2 容器初始化与 Mapper 模式限定

- **需求/原因**：按用户要求在本机 Docker 安装并启动 `postgres:9.2`，使用仓库现有数据库配置执行两个整合 SQL；同时让 Mapper
  的固定业务表引用明确带 `newplatform` 模式名，避免依赖连接会话的 `search_path`。
- **范围/改动**：通过国内镜像 `docker.1ms.run/library/postgres:9.2`（按 `linux/amd64` 拉取）标记为本地 `postgres:9.2`；启动
  `agentcode-postgres92` 容器并使用 Docker volume `agentcode-postgres92-data`，数据库 `agent_platform`、本机端口 5432、账号沿用
  `application.yml` 的 `postgres` 配置。创建空 `newplatform` schema
  后依次执行 [newplatform_ddl.sql](../db/newplatform_ddl.sql)
  与 [newplatform_runtime_dml.sql](../db/newplatform_runtime_dml.sql)。修改 `server/src/main/resources/mapper/**/*.xml` 下
  39 个 XML，共 794 处固定业务表引用；迁移 Mapper 的动态 schema 和 `information_schema` 查询保留原有动态语义。
- **同步文档**：更新[数据与迁移规范](standards/backend/data-migration.md#2-查询与更新)，补充 Mapper 模式限定规则；本条记录本次容器、SQL
  执行和静态复查结果。
- **兼容/迁移**：数据库初始化只针对本次新建的本地 `agent_platform.newplatform` 空
  schema，不是既有业务库升级；未修改数据库账号、应用配置文件或历史迁移账本。Mapper 外部接口、权限语义和动态迁移入口不变。
- **版本/环境**：`org1028` 分支未提交工作区；macOS Docker Desktop 29.9.2，国内镜像摘要
  `sha256:c712120f62628c9afce0152bc9e60a257e4e8ca3ab5c7c166dad2315e882cd06`，容器实际版本 PostgreSQL
  9.2.23。密码未写入文档、日志或证据。
- **验证**：
  `docker exec agentcode-postgres92 psql -U postgres -d agent_platform -Atqc 'SELECT current_setting(\'server_version\')'`
  返回 9.2.23；两个 SQL 均在 `ON_ERROR_STOP=1` 下退出 0 并提交；回查得到 schema 存在、108 张表、`schema_migration` 0 行、种子计数
  `1/3/22/5/6/4/4`、业务目录 `investment`。XML 解析后的候选扫描未发现未限定固定业务表，`git diff --check` 通过。
- **限制**：仅验证数据库结构/种子和 Mapper 静态模式限定，未启动本平台应用、未进行
  HTTP/真实模型/用户中心联调；容器未设置自动重启策略，需由本机维护者决定生命周期。迁移 Mapper
  的动态源/目标表名仍依赖其既有入口校验，不能替代在线业务表的固定模式限定。

### 整合平台DDL与运行必备DML

- **需求/原因**：按用户要求，将分散的结构和运行种子整理为两个独立 SQL 文件，供新空库审阅与初始化。
- **范围/改动**：新增 [newplatform_ddl.sql](../db/newplatform_ddl.sql)
  和 [newplatform_runtime_dml.sql](../db/newplatform_runtime_dml.sql)。DDL 基于 001/002 及 005～014，覆盖 108
  张表、索引、约束和注释；去掉与 002 重复的 003 角色结构及 012 重复加列，数据语句单列到 DML。DML 与当前 `IdentityBootstrap`/
  `RoleData` 预置逻辑一致，含系统主体、菜单、角色/能力/包动作及 `investment` 业务目录，并保留 013/014 兼容 DML。原始
  SQL、业务源码及数据库均未修改。
- **同步文档**：更新[数据与迁移规范](standards/backend/data-migration.md#31-新空-schema-的两个整合文件2026-11-13)
  和[项目入口](../README.md)，说明执行顺序、种子范围及快照边界。
- **兼容/迁移**：目标为已创建且为空的 `newplatform` schema，先 DDL 后 DML，各自一个事务。保留 PostgreSQL 9.2
  语法，不创建数据库/账号/权限、不写迁移账本的历史执行行；不可在已有业务库重放或与旧初始化执行器混用。没有真实人员/组织、个人角色分配、资源、凭证或历史业务数据；外部接口和业务行为不变。
- **版本/环境**：源码基线 `e60ff17`、`org1028` 未提交交付；macOS、任务自有 PostgreSQL 9.2.4 临时容器。保留工作区同时出现的登录密码等其他改动；不将其作为本次
  SQL 交付。
- **验证**：仓库根执行
  `docker exec -i codex-newplatform-sql-20261113-final psql -X -q -v ON_ERROR_STOP=1 -U postgres -d postgres < db/newplatform_ddl.sql`
  及相同形式的 `newplatform_runtime_dml.sql`，均退出0；DML重复执行后逐行摘要不变，且自定义名称、停用角色、逻辑墓碑和已移除的关系均保留。回查
  108 张表、234 个有效外键、种子计数 `1/3/22/5/6/4/4/1`
  ；排除数据表为空，013既有star来源修正不赋予角色。最初原样合并在012重复列处失败，整合文件去重后重新从空库执行通过。证据见本地忽略目录
  `evidence/database-bootstrap-20261113/verification.json` 及日志；不以本次空库结果覆盖历史增量验证记录。
- **交付检查**：44 个来源 SQL 逐段覆盖核对、9 个新增文件/锚点链接、两个新增 SQL 的完整性/空白/语法边界及 `git diff --check`
  均通过；fresh-context 独立 reviewer 只读检查未发现必须修复的问题。临时数据库容器及其内存数据已清理，不保留后台服务；原业务容器未启停。
- **限制**：这是当前源码整合快照，未从实际业务数据库导出，也未连接或写入业务库；不涵盖已有库升级、应用启动、真实模型/向量/用户中心联调或生产部署。调用模型所需资源与环境配置仍须按部署指南提供。

### 模拟登录强制校验临时密码

- **需求/原因**：准备生产环境，模拟登录必须输入密码；按用户要求临时在代码中写死为“用户名 + agent”，并添加 TODO 待后续替换。
- **范围/改动**：`IdentityService.login` 在查询人员前拒绝缺失、空白或非字符串密码；查询后按真实资料中的用户名校验，用户 ID
  登录也使用真实用户名，密码区分大小写且不去除首尾空格。本地管理员 `star` 同样必须校验。密码错误返回
  `401 INVALID_CREDENTIALS`，在分配角色、引导管理员及签发会话前终止；密码不向用户中心转发或持久化。`LoginView.vue`
  新增必填密码框、密码管理器自动填充语义、字段旁错误、提交中禁用及成功后清空密码；页面不展示或自动推算临时密码。
- **同步文档**
  ：更新[项目入口](../README.md)、[系统架构](ARCHITECTURE.md)、[接口契约](API.md#9-真实组织人员资料与临时登录)、[部署指南](DEPLOYMENT.md#32-人员目录与临时登录)、[组织与人员同步方案](组织与人员对接/组织与人员同步方案.md#4-登录角色与接口)
  和[测试规范](standards/testing.md)。补充现有 `IdentitySyncProbe` 密码拒绝路径，更新组织人员浏览器登录载荷，新增
  `verify-login-browser.mjs` 定向入口。
- **兼容/迁移**：登录 POST 新增必填 `password`，前后端需一起更新；原无密码调用及历史验收脚本须按真实用户名补齐密码。无数据库、依赖或配置迁移；外部票据认证、现有会话及平台授权规则不变。
- **版本/环境**：`org1028` 分支、基线 `e60ff17` 的未提交工作区；macOS、JDK 21、Node.js 23.11、Chrome。所有本轮证据在本地忽略目录
  `evidence/simulated-login-password-20261113/`。
- **验证**：先运行新增探针复现原无密码登录，
  `IDENTITY_VERIFY_EVIDENCE_DIR="$PWD/evidence/simulated-login-password-20261113/red" bash scripts/verification/identity/verify-userhub.sh`
  退出1，明确失败“模拟登录拒绝缺失密码 应拒绝”。修改后同命令将目录替换为 `green`，退出0，`USERHUB_CLIENT_PASSED checks=274`、
  `USERHUB_SYNC_PASSED checks=382`；覆盖两种标识、合法与错误密码、空白/类型错误、缺用户名、本地管理员、拒绝时无角色/会话、撤权不恢复及现有目录同步回归。
  `source scripts/java21-env.sh` 后运行
  `mvn -q -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`、
  `npm --prefix web run build` 均退出0；Maven 跳过测试。`node scripts/verification/identity/verify-login-browser.mjs`
  退出0，7组检查、5张截图，覆盖必填/遮罩、密码原样提交、键盘提交、提交中禁用、错误后重试、用户ID登录及成功清空、停用和配置重试，以及1440px桌面、375px窄屏、横屏和深色布局；已检查实际截图。两个浏览器脚本
  `node --check`、新增文档链接6项、新脚本空白检查及 `git diff --check` 通过。独立 reviewer
  已只读审查当前差异及新增脚本，未发现阻塞或必须修复的问题；拒绝路径探针目前锁定HTTP状态，具体业务码已由当前源码复核，尚未独立断言。
- **限制**：后端探针使用内存上游及持久化替身；浏览器使用当前组件和合成
  API，未进行真实用户中心、业务数据库或生产环境联调，未运行完整组织人员浏览器验收。未部署、重启、提交或推送；临时密码规则仍待后续正式认证替换。

## 2026-11-12

### 模型供应商目录能力标签优化

- **需求/原因**：模型供应商页面需要按模型能力快速浏览，参考图改为带图标和数量的能力标签栏，减少下拉筛选的识别成本。
- **范围/改动**：`web/src/views/ResourcesView.vue` 在 `MODEL`
  目录增加“全部、对话、Embedding、ReRank、视觉、语音”标签栏；数量沿用现有资源列表接口，在同一权限和筛选范围内按分页总数统计，语音按
  `ASR,TTS` 并集处理。厂商、协议、状态、分类、标签、本人创建和收藏筛选继续保留。`web/src/components/Icon.vue` 增加标签栏所需的
  `Image`、`ListFilter` 图标映射。
- **同步文档**：更新[模型配置说明](智能体配置与能力绑定改造/04-配置变更说明.md#模型供应商目录能力标签2026-11-12)
  ；无接口、权限、数据库、配置或依赖变化。
- **兼容/迁移**：复用 `/resources` 既有分页和授权边界；不新增持久化或迁移，语音标签只改变前端的能力组合筛选。
- **版本/环境**：当前 `org1028` 分支未提交工作区；macOS、本地 Node.js 23.11。保留工作区中与本需求无关的已有改动，未提交、推送、部署或重启服务。
- **验证**：`npm --prefix web run build` 退出 0；`git diff --check` 退出 0。Playwright 合成浏览器检查通过
  `MODEL_SUPPLIER_UI_PASSED tabs=6 screenshots=3 requests=21`，覆盖桌面、390px 窄屏、深色主题、六个标签计数、Embedding
  筛选请求和无横向溢出，截图见 `evidence/model-supplier-ui-20261112/`。现有
  `node scripts/verification/web-search/verify_catalog_filters.mjs` 通过前 12 项目录筛选断言，但在既有深链接夹具中因未注入
  `skillPreview` 退出 1。
- **限制**：浏览器检查使用合成 API；标签数量依赖当前资源列表接口的权限投影和筛选结果，未验证真实后端、数据库、真实用户权限组合或外部模型供应商能力。

### 智能体新建与编辑提示词优化

- **需求/原因**：智能体配置需要根据当前名称、说明、已有提示词、模型与能力绑定快速生成更完整的系统提示词，并直接回填供维护者检查。
- **范围/改动**：`AgentEditor.vue` 在系统提示词旁增加带图标的“优化提示词”按钮、生成中禁用与字段旁失败提示；
  `AgentPromptController` / `AgentPromptService` 接收当前未保存表单，校验新建资格或既有智能体 `EDIT`、所选已发布模型 `USE`
  ，复用模型聊天及用量计量。依赖只取当前可见目录的名称、类型和说明。结果仅回填，不自动保存或发布。
- **同步文档**：更新[接口契约](API.md#智能体系统提示词优化)
  及[智能体配置说明](智能体配置与能力绑定改造/04-配置变更说明.md#智能体提示词优化2026-11-12)；原智能体执行和资源发布契约不变。
- **兼容/迁移**：新增独立优化接口，不改变现有保存请求或资源结构；没有 DDL、配置变量或依赖迁移。优化会消耗所选模型额度。
- **版本/环境**：当前 `org1028` 分支未提交工作区；macOS、JDK 21、Node.js 23.11、Chrome 本地夹具。保留已有认证页面与日志改动；未提交、推送、部署或重启既有服务。
- **验证**：仓库根执行 `npm --prefix web run build`、
  `JAVA_HOME=<本机JDK21> PATH=<本机JDK21>/bin:$PATH mvn -q -f server/pom.xml -Dmaven.repo.local=$PWD/.cache/m2 -Dmaven.test.skip=true package`、
  `node scripts/verification/assets/verify-agent-prompt-browser.mjs`，均退出
  0；浏览器夹具覆盖新建/编辑、未选模型禁用、请求载荷、生成中禁用、成功回填、失败保留、无效 JSON 门禁、只读隐藏、390px
  窄屏无横向溢出与深色主题，截图见本地忽略目录 `evidence/agent-prompt-browser/`。`git diff --check` 退出 0；独立只读审查发现并已修复无效
  JSON 后续覆盖优化结果的问题。
- **限制**：浏览器夹具使用合成 API，未连接真实后端、数据库或模型供应商；未验证真实模型输出质量及线上权限/计量行为。Maven
  跳过测试，构建不能替代业务集成验收。

## 2026-11-11

### 认证连接器列表状态切换与全宽布局

- **需求/原因**：连接器启用状态只在编辑弹窗内配置，新建默认停用；列表内容没有占满主内容区，管理员需要进入弹窗才能切换状态。
- **范围/改动**：`web/src/views/AuthIntegrationsView.vue` 将新建连接器默认状态改为启用，移除表单内重复的启用复选框；列表状态列改为可点击的启用/停用控件，沿用现有连接器
  PUT 接口和版本校验；列表容器取消固定最大宽度并调整状态/操作列，桌面占满可用内容区，窄屏保持纵向重排。
- **同步文档**：更新[认证与单点登录实施记录](认证与单点登录/04-实施与验证记录.md)第 12 节；无接口、认证协议、权限、数据库或迁移结构变化。
- **兼容/迁移**：现有连接器的持久化启用状态不自动改变；仅新建默认启用，已有状态由管理员在列表中切换。无数据库和配置迁移。
- **版本/环境**：当前 `org1028` 分支未提交工作区；macOS、本地 Node.js 23.11、Vite 开发页和合成管理员/连接器接口数据。未执行提交、推送、部署或真实认证保存。
- **验证**：`npm --prefix web run build` 退出 0；`git diff --check` 退出 0；临时 Chrome CDP 合成检查覆盖桌面浅色/深色、390px
  窄屏、列表状态切换、保存请求体、全宽列表和新建表单无启用复选框，桌面与窄屏 `document.scrollWidth` 分别等于视口宽度。
- **限制**：浏览器检查不连接真实后端，未验证真实连接器状态、版本冲突、数据库分页、认证接口或生产浏览器环境；未执行真实保存和部署。

### 认证接入管理顶级组织选择器视觉优化

- **需求/原因**：顶级组织选择器使用宽表单弹窗承载单列选择，桌面空间利用率低，搜索、组织层级和当前选择状态不够清晰；窄屏下操作区也缺少稳定的纵向层级。
- **范围/改动**：`web/src/views/AuthIntegrationsView.vue`
  将选择弹窗改为紧凑宽度，搜索区增加图标、加载文案和单一焦点环；组织条目按图标、名称、标识和当前选择状态分层展示；列表、结果计数、分页和窄屏按钮间距统一。查询、分页、选择回填、取消、键盘焦点和
  `aria-pressed` 语义保持不变。
- **同步文档**：更新[认证与单点登录实施记录](认证与单点登录/04-实施与验证记录.md)第 11 节；本次无接口、认证协议、权限、数据库或迁移文档变化。
- **兼容/迁移**：无数据库、配置、接口或迁移影响；仅调整管理员页面展示。
- **版本/环境**：当前 `org1028` 分支未提交工作区；macOS、本地 Node.js 23.11、Vite 开发页和合成管理员/组织接口数据。未执行提交、推送、部署或真实认证保存。
- **验证**：`npm --prefix web run build` 退出 0；`git diff --check` 退出 0；临时 Chrome CDP 合成检查覆盖桌面浅色/深色、390px
  窄屏、选择回填和主题切换，桌面与窄屏 `document.scrollWidth` 分别等于视口宽度。
- **限制**：浏览器检查不连接真实后端，未验证真实组织数据、数据库分页、认证接口或生产浏览器环境；未执行真实保存和部署。

### 外部认证改为业务代码适配与目录选择

- **需求/原因**：管理员不再配置服务鉴权、密钥引用、请求/响应映射或外部根ID；各业务按真实协议写专属适配器。业务目录由数据库登记，前台仅选择未配置业务且不可重复；默认新建系统顶级组织，已有组织只能查询/搜索/绑定顶级节点。
- **范围/改动**：`identity/externalauth`按`connector.code`调度同名代码，无通用回退；投资适配器复用`AgentExternalApiClient`
  已有签名及其AK/SK取用，不新增认证密钥存储，其他系统不预设服务鉴权。新增管理员顶级组织分页接口与后端根级校验，首次有效外部根自动固定。管理页面移除旧字段，业务改为受限选择。用户中心查无不阻断有效外部用户，原停用、独立会话、审计与短事务边界保留。
- **Skill与文档**：新增[当前接入规范及双流程图](认证与单点登录/05-业务适配器与接入规范.md)
  和[项目接入Skill](../.agents/skills/enterprise-agent-external-auth/SKILL.md)
  ，通过AGENTS和索引关联，并仅为此技能放开Git忽略规则；本机技能目录建立发现链接。同步根README、文档索引、架构、API、部署、后端/数据迁移/测试规范；02对外协议改为按业务决定鉴权，01/03/04标记历史边界，03两张图同步新链路，不改写旧验收结论。
- **兼容/迁移**：新增[014](../db/014_external_auth_business_adapters.sql)
  ，013之后执行，新目录/外键/ID约束、默认新根，删除旧鉴权/协议映射和外部根列；须备份并协调新旧Mapper切换。已有组织身份映射和审计保留；未形成映射的旧手填外部根约束不再保留。未在业务库执行DDL。真实投资票据接口仍待确认，不能以既有用户ID资料查询代替票据校验。
- **版本/环境**：起始基线`b40addf`，macOS/JDK21/本地Node；期间主体实现由外部提交`620f680`收录，当前继续文档收尾。保留外部
  `server/pom.xml`已暂存和未暂存缩进改动。本Agent未执行提交、推送、切分支、部署或既有服务重启。
- **验证通过**：显式JDK21的`mvn -q -f server/pom.xml -Dmaven.compiler.release=21 -Dmaven.test.skip=true clean package`、
  `npm --prefix web run build`均退出0；
  `NEWPLATFORM_JAVA_HOME=<JDK21> EXTERNAL_AUTH_EVIDENCE_DIR=<本轮目录> bash scripts/verification/identity/external-auth/verify.sh`
  103项通过；组织目录115项、用户中心同步352项通过。验证用真实领域服务、内存Mapper/事务及合成回环HTTP，未冒充真实数据库实跑；证据在
  `evidence/external-auth-adapters-20261111/`。适配验证脚本期间的语法和空JSON错误分类断言已修正，最终全部通过。
- **文档与技能检查**：Mermaid11解析7张图通过；Skill官方`quick_validate.py`
  通过（使用本地缓存的PyYAML纯Python模块，不改项目依赖）；Bash/Node语法、15段JSON和425个本地链接检查通过（其中1个原有UI技能链接缺失单独保留，不计为新增错误），
  `git diff --check`通过，见本轮证据。仓库原有`.agents/skills/ui-ux-pro-max/SKILL.md`
  链接目标缺失，UI沿用前轮缓存的同名官方资料；该原有缺口保留，本轮新增链接有效。
- **受阻/未执行**
  ：Work设置禁止本地浏览器访问，页面桌面/窄屏、交互、主题与异常状态实际渲染验收受阻；不以构建或旧截图代替。本轮未执行014真实PostgreSQL迁移、真实投资及目标HTTPS/网关联调、部署或既有服务重启。

### 认证接入管理页面视觉与窄屏布局优化

- **需求/原因**：认证配置与审计记录原先共用长行展示，字段、状态和操作缺少稳定列位；长表单连续铺开，窄屏分类与操作不够易扫读。
- **范围/改动**：`AuthIntegrationsView.vue`
  的四类列表改为对应的结构化列位；窄屏分类完整显示、记录纵向重排；连接器和入口弹窗按配置阶段分区，编辑与查看操作使用带可访问名称的图标按钮。加载或失败时不显示上一次查询的分页摘要；认证接口、权限、保存逻辑和数据契约不变。
- **同步文档**：[外部认证实施与验证记录](认证与单点登录/04-实施与验证记录.md)追加第 10 节；未改写第 9 节原始浏览器受阻记录。
- **兼容/迁移**：无数据库、配置、接口或迁移影响；本次仅调整前端展示。
- **版本/环境**：`7a9629a` 上的未提交工作区；本地 Vite 和 Chrome 无头浏览器，合成管理员与接口数据。
- **验证**：`npm --prefix web run build`、`node evidence/auth-ui-qa.mjs` 均退出 0；桌面 1440×900、窄屏
  390×844、浅色/深色、分类切换、连接器弹窗、分页及合成加载/失败状态共 13 张本地截图，均无页面水平溢出或捕获到的运行时异常。截图在
  Git 忽略的 `evidence/auth-ui-20261111/`。
- **限制**：浏览器验证使用合成读取接口，未执行真实认证、保存、数据库、部署或目标 HTTPS 环境验收。

### 统一外部票据认证、管理员配置与登录来源审计

- **需求/原因**：复用投资等业务系统已完成的登录认证；按业务标识选择连接器和业务适配器，平台服务端校验票据后统一建立独立会话，不增加外部IAM登录回调。用户中心查无用户不阻断有效外部认证。
- **影响模块**：`identity/externalauth`、对应类型化持久化/Mapper、身份/目录/资源授权查询、导航与Vue认证接入管理页、Vite认证入口代理；新增 `db/013_external_auth.sql` 及隔离验证脚本。
- **行为**：五种浏览器票据来源与可配置字段名；GET/POST上游请求及字段映射，STANDARD/MAPPED_JSON和业务代码适配器；完整组织链、已有顶级组织绑定或系统新根；独立外部用户/组织映射、来源字段、8小时Secure/HttpOnly平台Cookie、站内303、票据摘要防重放、登录与配置审计。已有有效Cookie沿用身份；真人管理员专属菜单/API，普通成员与API Key拒绝。停用、墓碑、资源动作和组织范围保持有效。
- **兼容/迁移**：013需在007身份结构后按目标库部署记录审阅应用，并核对008～012；002和应用启动不自动执行。新Mapper直接依赖新列/表，须先升级结构。外部用户不伪造用户中心同步时间，外部目录不参加其全量缺席标记；资源权限及转授受众查询同步纳入外部来源。`identity-mode=disabled`仅关闭模拟登录，外部入口由连接器和入口开关控制。
- **同步文档**：[实施与验证记录](认证与单点登录/04-实施与验证记录.md)、01/02/03设计与协议状态、根README、文档索引、架构、API、部署、数据迁移和测试规范；03代码图更新为实际源码链路。早期设计扩展项没有被标为已实现。
- **版本/环境**：`943f4d3`上的未提交工作区，macOS/JDK21。保留工作区既有及并行出现的Maven、锁文件、JDK环境脚本等其他改动，不执行Git提交或推送。
- **验证**：JDK21显式 `mvn -q -f server/pom.xml -Dmaven.compiler.release=21 -Dmaven.test.skip=true clean package` 退出0（本机全局Maven配置覆盖release17，首轮未显式覆盖失败，补充release21后通过）；`npm --prefix web run build`退出0。`NEWPLATFORM_JAVA_HOME=<JDK21> bash scripts/verification/identity/external-auth/verify.sh`81项通过；`NEWPLATFORM_JAVA_HOME=<JDK21> NEWPLATFORM_ORGANIZATION_EVIDENCE_DIR=<本轮证据目录> bash scripts/verification/identity/verify-organizations.sh`组织目录115项、用户中心同步352项通过。外部探针新增停用测试首败来自事务替身回滚后持有旧对象引用，改用真实Data保存停用状态后通过，未放宽业务拒绝条件。证据在 `evidence/external-auth-20261111/`，仅合成数据、内存Mapper/事务、loopback HTTP及MyBatis静态SQL，不冒充数据库实跑。
- **文档检查**：208个本地链接、15段JSON示例、围栏与新增文件空白检查通过；Mermaid 11实际解析5张图通过；Bash/Node语法与 `git diff --check`通过。原历史图示验证结论保留，不以本轮解析结果回填旧记录。
- **限制**：真实PostgreSQL迁移/SQL未执行（本机Docker daemon未运行，未启动）；未联调真实投资/用户中心、部署或重启。Work设置禁用本地浏览器访问，页面桌面/窄屏/主题及表单渲染验收受阻；不能以构建替代。没有真实投资专用签名、账户合并、跨系统退出或通用mTLS/HMAC配置，实际边界见实施记录。


### 统一项目脚本和 Maven 的 JDK 21 默认选择

- **原因/范围**：构建和启动脚本仍写死已失效的旧 GraalVM 路径，直接执行 Maven 时也可能继承 JDK 17，导致 `List.getFirst()` 等 Java 21 API 在 IDEA 或 Maven 编译中找不到。
- **调整**：新增 `scripts/java21-env.sh`，在 macOS 自动查找 JDK 21、校验版本并设置 `JAVA_HOME/PATH`；构建、启动和资源创建本地验证脚本统一加载它。移除构建/启动脚本中的旧绝对路径，并在 Maven 编译器中显式设置 `release=21`，覆盖父 POM 的旧默认值。
- **同步文档**：更新 [根 README](../README.md)、[开发指南](DEVELOPMENT.md) 和 [部署指南](DEPLOYMENT.md) 的 JDK/Maven 使用说明。
- **验证**：已执行相关脚本的 Bash 语法检查、JDK 21 自动选择、`mvn -version` 和 Maven `clean compile`；编译器日志确认 `release 21` 且 BUILD SUCCESS。未启动服务、连接数据库或执行业务验收。
- **兼容/限制**：Maven 本身仍由当前 shell 的 `JAVA_HOME` 决定；直接运行 `mvn` 前需先 `source scripts/java21-env.sh`，IDEA 的项目 SDK、Maven 导入器和运行配置仍应选择 JDK 21。

### API Key 身份目录边界

- **原因/范围**：取消 HTTP method/path 范围后，组织人员目录和内部 Java 能力目录仍不能被服务身份枚举；此前认证过滤器只校验
  Key 状态，目录控制器会继续执行查询。
- **影响模块**：`IdentityService`、`IdentityController`、`CapabilityController` 及开放平台契约检查。
- **行为**：组织/人员查询、回显、人员刷新、组织同步、用户权限查询和 `GET /api/java-tools` 统一要求真人会话；API Key 返回
  `403 PERMISSION_DENIED`。业务资源接口继续由各领域按资源存在、发布状态、绑定包和主体隔离实时校验。
- **验证**：`npm --prefix web run build` 退出0；
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" PATH="$JAVA_HOME/bin:$PATH" mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  构建成功；`npm --prefix web run verify:sse` 243项通过；`node scripts/verification/open-platform/admin_contract.mjs`
  通过3个视图契约及身份边界；Node/Python语法检查、`node scripts/verification/open-platform/browser_acceptance.mjs --ready`
  和 `git diff --check` 均退出0。真实 HTTP/浏览器业务验收、数据库、部署和重启仍未执行。

### API Key 删除能力

- **原因/范围**：管理页原有 `DELETE /api/api-keys/{id}` 实际只执行吊销，无法从 Key 管理列表删除凭证。现在新增明确的逻辑删除动作，并保留独立吊销入口。
- **影响模块**：`ApiKeyController`、`ApiKeyService`、`OpenApiData`、`ApiKeysView.vue` 及开放平台验证脚本。
- **行为**：`POST /api/api-keys/{id}/revoke` 吊销并保留可追踪墓碑；`DELETE /api/api-keys/{id}` 将 Key
  标记为已删除并从管理列表隐藏。两者都会立即使原 secret 失效，删除不清理历史审计、主体关系或资源包关系。
- **界面**：Key 卡片同时提供“吊销”和“删除”确认操作；删除完成后刷新列表，窄屏按钮沿用现有可换行布局。
- **同步文档**
  ：更新[接口契约](API.md)、[系统架构](ARCHITECTURE.md)、[API Key 设计约定](工作台与开放平台/01-设计与接口约定.md)、[子公司接入说明](工作台与开放平台/03-子公司API接入说明.md)
  和[交付说明](工作台与开放平台/07-最终交付说明.md)。
- **验证**：`npm --prefix web run build` 退出0；
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" PATH="$JAVA_HOME/bin:$PATH" mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  构建成功；`npm --prefix web run verify:sse` 243项通过；`node scripts/verification/open-platform/admin_contract.mjs`
  通过3个视图契约；Node/Python语法检查、`node scripts/verification/open-platform/browser_acceptance.mjs --ready` 和
  `git diff --check` 均退出0。真实 HTTP/浏览器业务验收、数据库、部署和重启仍不在本轮自动执行范围。

### API Key 全接口开放与编辑器优化

- **原因/范围**：开发 API Key 不再要求选择 HTTP 接口范围；认证层只确认 Key
  当前有效，资源入口由后台按资源存在性、发布/停用状态、绑定资源包和主体隔离实时校验。管理、配置、草稿调试和私人数据边界继续由各领域服务负责。
- **影响模块**：`AuthenticationFilter`、`IdentityService`、`ApiKeyService`、`ApiKeyScopes`、API Key Controller、
  `ApiKeysView.vue`、共享图标与开放平台文档。
- **兼容/安全**：`/api-keys/scopes` 保留旧路径但返回空目录；历史 `apiScopes` 字段和关系数据继续可读/迁移，不参与运行时授权。资源包绑定、Key
  状态、资源发布和会话/文件主体隔离保持有效。
- **界面**：API Key
  编辑器按基础信息、接口能力、资源包、生命周期分区，固定展示“全部业务接口开放”，并提示组织人员目录等平台治理入口仍要求真人会话；资源包卡片显示资源数量和失效成员提示，保存失败在表单内反馈，并适配窄屏与键盘焦点。
- **同步文档**
  ：更新[接口契约](API.md)、[系统架构](ARCHITECTURE.md)、[开放平台接入说明](工作台与开放平台/03-子公司API接入说明.md)
  、设计约定、交付说明、前端说明和后端规范。
- **验证**：`npm --prefix web run build` 退出0；
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" PATH="$JAVA_HOME/bin:$PATH" mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0；`node scripts/verification/open-platform/admin_contract.mjs` 通过3个视图契约，修改后的 Node/Python 验证脚本语法检查及
  `git diff --check` 退出0。真实 API Key HTTP/浏览器联调、数据库、部署和重启未在本轮自动执行。

### 认证连接器支持绑定已有顶级组织

- **原因/范围**：根据认证接入方案评审意见，外部系统不必一律新建平台顶级组织；像投资系统这类已经纳入用户中心组织体系的业务系统，可以由管理员选择绑定已有的本地顶级组织。
- **设计调整**：在认证连接器中增加 `organization_binding_mode`、`bound_org_id`、`bound_external_org_id` 和生效根 `root_org_id` 的语义，支持 `EXISTING_ORG` 与 `NEW_ROOT` 两种模式。绑定模式按外部根组织 ID 精确映射到已有本地顶级组织，子组织可在根下同步；已有根的名称、父级和来源不由外部响应覆盖。
- **管理与审计**：认证接入管理增加组织绑定配置和校验，限制为有效顶级组织并默认禁止重复绑定；根绑定变更需要管理员审计。新增外部根不匹配、重复绑定、绑定组织非顶级等验收场景。
- **同步文档**：[认证与单点登录设计方案](认证与单点登录/01-投资登录态代理与可配置外部认证接入方案.md)；本轮只修改设计文档和变更记录，未执行代码、DDL、服务启动或真实系统联调。
- **兼容/限制**：现有 `NEW_ROOT` 设计仍可使用；`EXISTING_ORG` 需要业务系统在鉴权响应中稳定返回外部根组织 ID，不能按组织名称自动合并。连接器共享同一本地根、多根迁移和既有组织关系迁移仍需另行设计。

### 新增外部认证与组织链对接协议稿

- **原因/范围**：将认证设计中的外部校验接口单独整理为可交给投资系统及其他业务系统评审的协议文档，明确票据校验请求、用户信息、当前组织及完整父级组织链、错误码、安全要求和联调验收场景。
- **协议边界**：业务系统只需提供服务端票据校验能力，不需要新增 IAM 客户端；平台从查询参数、请求头、Cookie 等配置位置提取票据后服务端调用业务系统，认证成功后由平台创建自己的 `NP_SESSION`。
- **组织要求**：所有有效响应必须返回稳定用户 ID、当前组织和完整父级链；支持 `EXISTING_ORG` 绑定已有本地顶级组织和 `NEW_ROOT` 新建根两种模式，外部根 ID 不匹配时拒绝且不部分落库。组织树根节点的 `parentId` 统一为字符串 `"0"`；用户中心查无用户不阻断有效外部认证。
- **同步文档**：[外部认证与组织链对接协议](认证与单点登录/02-外部认证与组织链对接协议.md)、[认证与单点登录设计方案](认证与单点登录/01-投资登录态代理与可配置外部认证接入方案.md)、[文档索引](README.md)。本轮仅新增和更新 Markdown 文档，未执行代码、DDL、服务启动或真实系统联调。

### 收敛为统一外部票据校验并新增实施方案

- **原因/范围**：按评审意见移除 01 方案中仍保留的外部 `REDIRECT_EXCHANGE`、业务系统登录跳转和回调兑换流程，统一按业务系统提供票据校验接口的方式实施。
- **方案调整**：01 方案现在只采用 `TICKET_VERIFY`；业务系统已有登录态后生成平台票据链接，平台直接服务端调用 `verify-ticket`，校验用户和完整组织链后签发 `NP_SESSION`。新增[统一外部认证接入实施方案](认证与单点登录/03-统一外部认证接入实施方案.md)，细化浏览器变化、连接器配置、数据落库、错误、安全、实施阶段和验收清单。
- **兼容/边界**：平台完成认证后的站内 `303` 仅用于清理票据并进入站内目标，不代表跳转到外部系统；不再配置 `startUrl`、`exchangeUrl`、外部回调地址或 `REDIRECT_EXCHANGE`。真实接口、代码、DDL、菜单和联调仍未实现。
- **验证**：已执行全文旧流程关键字核对、Markdown 链接和 JSON 示例检查、`git diff --check`；未执行代码构建、数据库迁移、服务启动或真实系统联调。

### 补充外部认证业务流和代码逻辑流程图

- **原因/范围**：为便于业务系统、产品和研发共同评审，在统一外部认证实施方案中补充业务流转图和代码逻辑流转图。
- **图示内容**：业务图展示投资系统生成票据、平台校验、组织根绑定、用户会话建立和站内进入；代码图展示入口解析、票据提取、外部 HTTP 调用、响应归一化、组织校验、本地短事务、审计和会话签发。
- **同步文档**：[统一外部认证接入实施方案](认证与单点登录/03-统一外部认证接入实施方案.md)；本轮只更新 Markdown，未修改代码、DDL 或运行配置。
- **验证**：已检查 Mermaid 代码围栏、相对链接、JSON 示例和 `git diff --check`；未执行代码构建、数据库迁移、服务启动或真实业务联调。

### 修复代码逻辑流程图的 Mermaid 解析

- **原因/范围**：代码逻辑图节点中的 `{entryCode}` 被 Mermaid 误识别为流程判断语法，导致图表无法渲染。
- **修复**：为包含路径、特殊字符和换行标签的节点统一增加引号，保留业务逻辑和流程分支不变。
- **验证**：已重新检查 Mermaid 围栏、JSON 示例、相对链接和 `git diff --check`；当前环境未安装 Mermaid 解析器，因此未执行独立渲染器验收。

### 补充业务标识、连接器配置和业务适配器分支

- **原因/范围**：根据评审意见，在业务流和代码逻辑图中明确展示请求携带业务标识、平台按标识查找连接器、读取调用配置、选择业务鉴权实现，以及非标准响应转换为平台统一 JSON 的过程。
- **方案调整**：实施方案新增 `adapter_type`、统一 `ExternalAuthResult` 和业务适配器处理说明；`entryCode` 作为固定业务标识绑定连接器，不允许请求临时指定外部系统。
- **验证**：已检查 Mermaid 围栏、特殊字符节点、JSON 示例、相对链接和 `git diff --check`；当前环境未安装独立 Mermaid 解析器，未执行独立渲染器验收。

### 开放普通知识库自助创建

- **原因/范围**：普通用户进入知识中心和创建自己的 `KNOWLEDGE` 草稿时被平台 `RESOURCE_CREATE`
  资格挡住。现在普通登录用户可直接创建普通知识库草稿，并在导航中始终看到知识中心入口；对话式创建的知识库预检同步放行。
- **影响模块**：`ResourceService`、`CreationResourceActions`、`NavigationService`、`KnowledgeView.vue`。
- **同步文档**：更新[接口契约](API.md)、[系统架构](ARCHITECTURE.md)、[组织与授权设计](组织与授权重构/01-设计方案.md)
  和[对话式资源创建计划](对话式资源创建/02-实施计划.md)。
- **兼容/安全**：仅 `KNOWLEDGE` 且为登录用户时免除 `RESOURCE_CREATE`；其他资源、API Key、自定义向量密钥保存、维护组织、依赖
  `USE`、策略资源和项目权限校验保持不变。创建人仍按资源所有者获得后续维护动作。
- **验证**：`npm --prefix web run build` 退出0；
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0；新增自助创建源码契约检查6项通过；`node scripts/verification/gaps/knowledge_frontend.mjs` 通过16项；
  `git diff --check` 退出0。现有 `scripts/verification/knowledge/project-policy/verify-policy.sh`
  仍有4项与本次无关的旧源码断言未通过，未将其记为通过。真实登录用户 HTTP 闭环、数据库、部署和重启未执行。

## 2026-11-10

### 补齐知识策略资源固定代码的持久化映射

- **原因/范围**：实际创建 `KNOWLEDGE_POLICY` 资源时发现 `TOOL.config.policyType` 已被业务校验接受，但资源类型表未映射该字段，保存边界因此返回
  `UNMAPPED_ASSET_FIELDS`。现在补齐工具类型行、Codec、MyBatis 和基础 DDL，并新增 `db/012_knowledge_policy_resource.sql`
  ，保证策略资源发布后可回读固定策略代码。
- **影响模块**：`server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetRows.java`、
  `AssetDefinitionCodec.java`、`AssetFieldCoverage.java`、
  `server/src/main/resources/mapper/assets/ToolDefinitionMapper.xml`、`db/002_relational/create/20-assets.sql`、
  `db/012_knowledge_policy_resource.sql`。
- **同步文档**：[部署与配置](DEPLOYMENT.md)第12节及本变更记录；策略资源和知识库权限契约保持不变。
- **兼容/迁移**：普通工具的 `policy_type` 保持 `NULL`；已存在的知识库策略列不变。目标数据库需在 `011` 已应用后再执行 `012`
  ，应用启动不会自动升级结构。
- **验证**：已在本机 `agentcode-postgres92 / agent_platform / newplatform`（PostgreSQL 9.2.23）执行 `012`，回查
  `tool_definition.policy_type` 及固定代码检查约束；
  `JAVA_HOME=/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0；`bash scripts/verification/knowledge/project-policy/verify-policy.sh` 16项通过；以合成管理员 `star` 通过真实 HTTP
  创建、发布并回查 `/api/knowledge-policies`，返回已发布 `INVESTMENT_PROJECT_V1`；健康检查返回200；`git diff --check`
  退出0。Maven测试和真实投资平台联调未执行。
- **限制**：策略资源已落在本机验证库且当前所有者为 `star`；其他用户仍需按平台既有资源授权分配 `USE`
  ，本次未擅自扩大授权范围。当前本地后端已重启加载新Mapper，未执行部署、提交或推送。

### 补充知识库策略选择的空状态提示

- **原因/范围**：知识库创建页原先在策略资源列表为空时隐藏整个“知识权限策略”字段，容易被误认为前端未更新。现在始终显示该字段；没有已授权策略资源时选择框保持不可用，并提示需要由平台管理员预置已发布策略资源并授予
  `USE`，不改变后端权限门禁或普通知识库行为。
- **影响模块**：`web/src/components/KnowledgeEditor.vue`。
- **同步文档**：本变更记录；策略资源创建、发布和授权约束仍以[接口契约](API.md)
  第15节及[项目知识库策略设计](业务知识权限/03-项目知识库策略权限设计.md)为准。
- **验证**：前端构建和 `git diff --check` 将在本次改动后执行；真实登录策略列表、数据库、投资平台联调和部署未执行。

### 修复知识策略服务导致的 Spring Bean 循环依赖

- **原因/范围**：启动时
  `ResourceService → WorkflowEngine → AgentExecution → KnowledgeService → KnowledgePolicyService → ResourceService`
  形成构造器依赖环，Spring Boot 默认拒绝创建上下文。只在 `KnowledgePolicyService` 获取 `ResourceService` 的构造参数上增加
  Spring `@Lazy`，让资源服务完成初始化后再解析策略服务对资源目录的调用；不启用全局 `spring.main.allow-circular-references`
  ，不改变权限或运行逻辑。
- **影响模块**：`server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgePolicyService.java`。
- **同步文档**：本变更记录；系统架构和接口契约没有新增行为或配置变化。
- **验证**：`bash scripts/verification/knowledge/project-policy/verify-policy.sh` 通过16项；
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0并生成JAR；`git diff --check` 退出0。Maven测试、实际服务启动、数据库连接、部署和重启未执行。

### GIMS 签名改为直接配置

- **原因/范围**：按验证联调要求，统一 `AgentExternalApiClient` 改为直接读取 `agent.external-api.ak/sk`，兼容
  `EXTERNAL_API_AK`、`EXTERNAL_API_SK` 环境变量；移除该客户端对 `SecretService`、`DB:` 投资平台凭证引用的依赖。GIMS 请求仍只发送
  `ak`、`timestamp`、`signature`，签名为 `MD5(ak+sk+timestamp)`。
- **路由调整**：GIMS 的 `getPermissionLogic` 和 `getProjectCodeAll` 沿用旧客户端固定路由，不再暴露 `endpoint`、
  `project-code-endpoint` 两个无业务需求的覆盖配置。
- **同步文档/配置**：更新[接口契约](API.md)、[部署指南](DEPLOYMENT.md)、[系统架构](ARCHITECTURE.md)
  和[项目知识库策略设计](业务知识权限/03-项目知识库策略权限设计.md)；本机验证凭证写入被 Git 忽略且权限为 `0600` 的
  `config/credentials.local.yml`，未进入版本差异。
- **验证**：专项静态检查、前端构建、后端 Maven 打包和 `git diff --check` 需在本次改动后重新执行；真实 GIMS
  联调、数据库迁移、部署和重启仍未执行。

### 项目知识库策略资源门控首期实现

- **原因/范围**：按评审补齐项目知识库策略的资源权限边界。固定策略使用 `TOOL.config.kind=KNOWLEDGE_POLICY`
  资源；知识库创建候选只返回当前主体有 `USE`
  的已发布策略资源，普通用户不能自行创建、编辑、发布、停用或删除策略资源。知识库创建和保存继续校验策略资源、项目权限及不可变项目归属，运行时沿既有发布依赖和
  Run 授权快照执行；额外显式绑定不能绕过策略字段，异步索引也在写入前校验项目权限。
- **同步文档/数据**
  ：更新[项目知识库策略设计](业务知识权限/03-项目知识库策略权限设计.md)、[统一知识权限方案](业务知识权限/02-统一知识检索与业务权限最终方案.md)、[接口契约](API.md)、[部署指南](DEPLOYMENT.md)、[系统架构](ARCHITECTURE.md)
  和[文档索引](README.md)；新增/维护 `db/011_knowledge_project_policy.sql`，未对业务数据库执行。投资权限客户端按既有
  `ak/timestamp/signature` 协议生成 `MD5(ak+sk+timestamp)`，不发送签名密钥。
- **验证**：仓库根执行 `bash scripts/verification/knowledge/project-policy/verify-policy.sh` 通过（13项静态契约），
  `npm --prefix web run build` 通过，
  `mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package` 通过，
  `git diff --check` 通过。Maven测试被跳过。
- **限制**：未联调真实投资平台、真实身份、数据库迁移、浏览器后端闭环、部署、重启、提交或推送；策略资源需要由获授权的平台管理员预置并分配
  `USE`，否则创建页不提供对应策略。

### 统一迁移旧 GIMS 客户端及项目名称候选

- **原因/范围**：按实施阶段要求，复用旧项目 `AgentExternalApiClient` 的完整已对接接口集合，不再在知识策略适配器中重复实现
  GIMS HTTP/签名。迁移旧客户端对应的投资、资金、合同、附件、文档、用户和部门 DTO，适配新平台 `WebClient`、`SecretService` 凭证引用和
  `ApiException` 错误体系；项目候选接口同时调用 `getProjectCodeAll` 返回名称，创建页展示名称和编号，保存仍只提交编号。
- **影响模块**：`server/src/main/java/com/shenzhenenergy/newplatform/integration/gims/`、
  `knowledge/InvestmentProjectAuthorizationClient.java`、`KnowledgePolicyService.java`、`KnowledgeController.java`、
  `web/src/components/KnowledgeEditor.vue`、`application.yml`。
- **同步文档**：更新[接口契约](API.md)、[部署指南](DEPLOYMENT.md)、[系统架构](ARCHITECTURE.md)
  和[项目知识库策略设计](业务知识权限/03-项目知识库策略权限设计.md)。
- **验证**：本变更完成后执行专项静态检查、前端构建、后端 Maven 打包和 `git diff --check`；真实 GIMS 联调仍单独记录。

### 项目知识库策略权限设计收敛

- **原因/范围**
  ：按评审结果新增项目知识库专项设计，收敛为一个知识库只能绑定一个投资项目；创建页面查询当前维护者的项目权限，保存时后台再次校验，创建完成后项目绑定只读；运行时按每个查询用户独立校验；上传、替换、删除、解析和发布同时要求平台维护权限与绑定项目业务权限。
- **同步文档**：新增[项目知识库策略权限设计](业务知识权限/03-项目知识库策略权限设计.md)，更新[文档索引](README.md)
  ；保留[统一知识检索与业务权限最终方案](业务知识权限/02-统一知识检索与业务权限最终方案.md)作为平台级总体设计，未修改应用代码、数据库或接口实现。
- **兼容/迁移**：仅新增设计文档和索引说明；没有新增字段、DDL、配置或迁移，不改变当前运行行为。当前投资权限响应中的字符串
  `result` 只在设计中规定由适配器边界解析一次。
- **版本/环境**：`org1028` / `2046cdc` 加当前未提交工作区；文档从仓库根目录维护。
- **验证**：`/usr/bin/python3` 静态检查新文档的相对链接、2 个 Mermaid 围栏、策略字段、不可变绑定、单次 Run
  授权边界和最小验收场景，退出0；新文件空白检查退出0；`git diff --check -- docs/README.md docs/CHANGELOG.md` 退出0；两个
  Mermaid 图分别使用
  `PUPPETEER_EXECUTABLE_PATH='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' /opt/homebrew/bin/mmdc`
  渲染，均退出0，产物位于临时目录 `/tmp/newplatform-project-knowledge-policy/`。未执行后端构建、数据库迁移、投资平台联调、部署、重启、Git
  提交或推送。
- **限制**：文档仍是实施前设计；投资权限接口的真实请求字段、可信身份传递和服务端凭证配置待实施阶段确认，不能把本稿当作已上线能力。

## 2026-11-09

### 业务知识权限完整端到端流程图

- **原因/范围**：按用户要求将最终方案中的流程补充为一张完整链路图，覆盖知识库建设与发布、请求认证、Run 初始化、普通智能体分流、单一
  `search_knowledge` 工具、当前权限复核、向量/关键词/图谱召回、模型输入、回答、历史与成果保存、后续读取、撤权和新授权。
- **同步文档**：更新[统一知识检索与业务权限最终方案](业务知识权限/02-统一知识检索与业务权限最终方案.md)
  第6节；保留原有局部时序图和业务示例，未改变 API、数据库或应用代码。
- **兼容/迁移**：仅补充设计图和章节编号；流程仍为拟议行为，未将 `RunKnowledgeScope`、策略适配器或单一工具写成已实现接口。
- **版本/环境**：`org1028` / 当前未提交工作区；仓库根执行验证。
- **验证**：`/usr/bin/python3` 静态检查确认最终稿4个 Mermaid 图、代码围栏、流程阶段、必要拒绝分支和撤权/新授权节点；
  `git diff --check -- docs/业务知识权限/02-统一知识检索与业务权限最终方案.md` 退出0。
  `PUPPETEER_EXECUTABLE_PATH='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' /opt/homebrew/bin/mmdc -i /tmp/newplatform-knowledge-flowchart.mmd -o /tmp/newplatform-knowledge-flowchart.svg -b transparent`
  退出0，并另行生成 PNG 进行查看。首次未设置浏览器路径的渲染因 Mermaid CLI 找不到默认 Chrome 退出1，未作为最终验证结果。
- **限制**：Mermaid 图内容已实际渲染，但未进行应用页面集成、后端构建、业务权限联调或真实数据验收；未执行数据库写入、部署、重启、Git
  提交或推送。

## 2026-11-10

### 投资登录态代理与可配置外部认证接入方案

- **背景/范围**：根据领导要求，在不新增 IAM 客户端的前提下复用投资系统已有登录结果，并为后续多个业务系统的跳转登录和 `ticket=xxx` 链接接入提供统一设计。新增[认证与单点登录方案](认证与单点登录/01-投资登录态代理与可配置外部认证接入方案.md)，覆盖投资系统一次性票据、服务端兑换、浏览器变化、认证连接器、认证入口、用户映射、会话和安全边界。
- **兼容/迁移**：本轮只有设计文档、索引和变更记录，未修改 Java、Vue、数据库、配置、依赖或现有认证行为。当前平台仍为临时模拟登录；方案明确不共享投资 Cookie/JWT/IAM Token，平台继续使用自己的 `NP_SESSION` 和权限模型。
- **验证**：工作区基线为 `org1028`，未提交工作区；执行 `git diff --check` 及新增文档相对链接和内容核对，结果见本轮交付。未执行构建、服务启动、数据库操作、真实投资系统/IAM 调用或浏览器端到端联调。
- **限制**：投资系统的 `start`、`exchange/verify` 接口、服务端认证方式、用户唯一标识、票据一次性语义和注销联动尚未确认；连接器持久化、管理接口和真实实现需后续评审后再立项。

## 2026-11-11

### 补充认证配置、身份映射、登录审计与管理员菜单设计

- **背景/范围**：按讨论结果补充多业务系统认证接入的持久化和治理设计。现有专题新增 `auth_connector`、`auth_entry`、`auth_connector_mapping`、`auth_external_identity`、`auth_login_event` 的逻辑边界，明确 `iam_login_session` 的来源关联、`iam_user` 的最近登录来源冗余字段、管理员菜单、管理接口、短事务写入顺序和验收场景。
- **关键决策**：不把单一 `source` 当作用户唯一来源；多系统身份通过 `(connector_id, external_subject_id)` 映射，`last_login_connector_code` 仅表示最近一次成功登录。登录“埋点”按安全审计事件记录，不保存票据、Cookie、Token、服务凭证或外部完整响应。
- **兼容/迁移**：本轮仍只有设计文档和变更记录，未执行 DDL、未修改 Java/Vue、未新增菜单或管理接口。当前 `iam_user.identity_source` 已由用户中心增量移除，专题按当前结构重新定义来源边界。
- **验证**：新增设计章节的相对源码/文档链接、Markdown 内容和 `git diff --check` 已核对；未执行构建、数据库迁移、服务启动、真实业务系统调用或浏览器联调。
- **限制**：表名、字段类型、迁移编号、菜单路由、管理员页面和真实外部接口仍需评审后实现；当前方案不表示认证配置、登录审计或多系统免登录已经可用。

### 外部认证有效用户不依赖用户中心

- **背景/范围**：补充业务边界：只要外部连接器明确校验用户有效，用户中心查无或暂时不可达不能阻断登录。设计文档新增外部认证用户的本地创建/更新、资料来源 `profile_source`、组织未知时的权限边界、当前 `profile_synced_at` 列表条件调整要求及对应验收场景。
- **关键决策**：外部连接器是认证可信来源，用户中心只做资料补充和组织目录来源；平台本地停用、身份映射禁用、连接器停用和资源授权仍然有效。未知外部组织不自动扩大组织权限，也不把无组织用户回退为全员范围。外部主体使用 `(connector_id, external_subject_id)` 幂等映射，不能把不同系统的同名 ID 直接当作全局平台用户 ID。
- **兼容/迁移**：本轮仍只有设计文档和变更记录，未执行 DDL、未修改 Java/Vue、未调用真实用户中心或外部鉴权接口。实现时需新增外部用户创建/更新路径，并区分用户中心目录查询与所有已认证平台用户查询。
- **验证/限制**：已核对当前 Mapper 对 `profile_synced_at IS NOT NULL` 的人员列表过滤，并将其限制写入方案；已执行 `git diff --check` 和文档链接检查。具体表结构、资料优先级、外部组织映射和实现验证仍待后续评审。

### 按认证系统建立组织命名空间与组织链对接协议

- **背景/范围**：按新增要求，设计每个认证连接器创建一个平台顶级组织，外部系统返回当前组织及完整父级链，平台按连接器命名空间串联本地组织树。专题新增 `auth_external_org` 逻辑映射、连接器 `root_org_id`、组织链校验规则、统一校验响应示例和多组织验收场景。
- **关键决策**：组织 ID 只在连接器内部唯一；平台顶级组织由平台创建，外部组织全部挂在其下；用户只直接关联路径末端当前组织，父级通过 `iam_org.parent_id` 表达。缺组织、断链、重复或成环时不部分落库；未知本地组织不跨系统合并。
- **协议要求**：外部鉴权成功响应必须返回稳定用户 ID、当前组织、完整父级组织链和有效状态；用户中心不参与组织链补查，也不是外部认证成功的前置。缺少组织链返回 `AUTH_ORGANIZATION_REQUIRED`，结构错误返回 `AUTH_ORGANIZATION_INVALID`。
- **兼容/迁移**：本轮仍只有设计文档和变更记录，未执行 DDL、未修改 Java/Vue、未创建组织或调用真实业务接口。实际实现需新增组织树 upsert、外部组织映射、用户当前组织关系和迁移验证。
- **验证/限制**：已执行 `git diff --check`、新增文档链接和协议内容检查；真实外部系统的组织 ID 稳定性、多组织语义、组织迁移/停用和顶级组织名称规则仍待确认。

## 2026-11-05

### 配置Qdrant数据库加密凭证与HTTP连接

- **原因/范围**：按用户授权，将已配置的Qdrant原始密钥通过现有平台凭证接口保存为
  `DB:qdrant.default.apiKey`，密文保存在当前后端使用的 `newplatform.platform_credential`；
  源码及本机编译目录的配置改用DB引用并清除直接密钥，个人记忆与知识默认连接统一使用已验证的HTTP端口6333。
  原HTTP访问6334被连接重置；同一主机6333无密钥返回401、携带已配置密钥返回200。
- **同步文档**：[向量连接说明](知识库向量连接.md#2-服务端默认配置)与配置注释，明确原始API Key、DB引用、数据库密文及HTTP/gRPC端口的区别。
- **兼容/迁移**：仅新增本次凭证并修改默认连接配置，不新增DDL、不修改知识资源、索引代次或向量数据。
  继续保留既有环境变量覆盖入口；启用数据库凭证时直接 `api-key` 必须为空。主密钥文件保持0600且未修改。
- **版本/验证**：适用于 `org1028` / `8bb24c9` 加既有未提交工作区。
  仓库根执行 `/usr/bin/python3 -u evidence/qdrant-credential-20261105/configure.py` 最终退出0，
  使用现有凭证API写入后，通过只读SQL确认v1密文并按现有AES-256-GCM格式解密比对，
  用数据库解密值请求Qdrant `/collections` 返回200；确认源码与编译目录均移除明文、引用可解析且使用6333。
  脱敏结果与日志位于本地 `evidence/qdrant-credential-20261105/`；证据目录被Git忽略。
  `/usr/bin/python3 evidence/qdrant-credential-20261105/verify.py` 退出0，YAML、引用、端口、主密钥文件权限及文档链接检查通过；
  `git diff --check -- server/src/main/resources/application.yml docs/知识库向量连接.md docs/CHANGELOG.md` 退出0。
- **限制**：未重启当前后端；其内存中的旧启动配置不会自动刷新。未执行Embedding、索引写入或历史任务重试，
  因而本次HTTP认证通过不等于文档向量入库全链路验收；未Git提交或推送。

### 优化添加模型向导与确认页布局

- **原因/范围**：针对用户截图中的默认字段缩进、步骤状态不清和适配器信息堆叠，局部调整
  `web/src/components/ModelWizard.vue`：采用编号/勾选步骤条、模型摘要及对齐的字段布局；中文能力标签、
  数字分组和按所选能力展示的适配器减少阅读负担。窄屏单列、长地址换行、底部操作常驻，并补充保存中提示。
- **兼容/边界**：既有四步配置、校验、组织及凭证选择、草稿关闭保护和保存载荷保持现有契约；
  仅创建草稿，不自动连接或发布。不改共享弹窗、全局样式、API、DDL或依赖。
  代码状态为 `org1028` / `8bb24c9` 加既有未提交工作区及本次局部改动。
- **同步文档**：[配置说明](智能体配置与能力绑定改造/04-配置变更说明.md#模型新增向导界面2026-11-05)、
  [本次验证记录](智能体配置与能力绑定改造/06-验证记录.md#2026-11-05-模型向导界面优化)及本条记录。
- **实际验证**：仓库根 `npm --prefix web run build` 退出0，Vue TypeScript及Vite通过；
  `node evidence/model-wizard-ui-20261105/verify-browser.mjs` 退出0，57项通过、15组截图。
  使用真实Vue组件及本地API/父页保存替身，覆盖深浅色、桌面、375/390px窄屏、横屏、长内容、键盘和保存状态；
  主代理查看截图并复核差异。完整命令、日志及边界见验证记录，证据保存在本地 `evidence/model-wizard-ui-20261105/`。
- **限制**：未执行真实业务保存、模型连通性、凭证写入或发布验收；未部署、重启、Git提交或推送。

### 本地数据库新增可用测试组织

- **原因/范围**：按用户“给数据库插入一条测试组织，可用的”要求，仅向本机 `agent_platform` 库的
  `newplatform.iam_org` 插入1条根组织：`test-org-20261105` / “测试组织（20261105）” / `TEST_ORG_20261105`。
  类型为 `DEPARTMENT`，状态 `VALID`，启用和目录存在均为真，补齐目录查询必需的同步时间；
  `LOCAL_TEST_20261105` 批次及说明明确标记人工测试，不冒充真实用户中心同步。
- **环境/兼容**：`org1028` / `8bb24c9` 加既有未提交工作区，本地 PostgreSQL 9.2.23。
  组织总数13→14；不改既有组织、人员关系、角色或资源包，不涉及DDL及应用契约变更。
  现有组织范围校验继续生效，后续完整非空部门同步可能将该人工组织标记为缺席。
- **同步文档**：[部署与配置](DEPLOYMENT.md#32-人员目录与临时登录)及本条记录。
- **实际验证**：仓库根执行
  `/usr/bin/python3 evidence/test-organization-20261105/organization.py --insert`，退出0，
  `COMMIT_ACKNOWLEDGED inserted_rows=1`；提交后使用全新只读连接回查，组织字段、根目录第一页（每页13条）及有效子树检查均通过。
  脚本及脱敏结果保存在本地 `evidence/test-organization-20261105/`，结果文件为 `insert-result.json`。
- **限制**：仅核验实际数据库及当前Mapper对应的目录筛选SQL，未执行HTTP/浏览器或真实用户中心验收；未部署、重启、Git提交或推送。

### 知识中心接入 Docling 标准异步解析

- **原因/范围**：按用户确认接入已有测试 Docling；TXT/MD/CSV/JSON/XML/YAML/LOG
  等纯文本直接解码，其他文档经标准提交、轮询和结果接口解析。网关转发路径仅属于可配置基地址，multipart 使用 Docling
  原字段；保留可确认的页码、标题和表格，再进入原四种分块、Embedding、向量和代次切换流程。聊天附件等原 Tika/PDFBox 调用不变，未修改
  UI。
- **任务/权限**：在既有 `kb_job.operation_options_json` 保存 taskId、endpoint、标准参数和阶段；不保存密钥或正文，无新增
  DDL/依赖。未完成任务显式重试续查原
  ID；提交结果不明时拒绝盲目重发，明确失败/结果消失/已读结果后的显式重试可新转换。外部任务已受理时先留存标识，每次提交/轮询/结果读取及重试前独立重查当前权限，状态未变化也生效；部分成功不冒充完整入库。响应超限直接报错，不循环下载。
- **兼容/配置**：新增 `platform.knowledge.docling` 及 `NEWPLATFORM_DOCLING_*`，开发默认使用用户指定测试入口，其他环境应覆盖；标准
  OCR 默认开启、不强制全量OCR，表格accurate。纯文本支持UTF-8、带BOM的UTF-16和GB18030。已有索引不自动重建；原提交/结果读取与本地持久化之间不能原子恢复的窗口已明确记录。
- **同步文档**：[解析专题](知识文档解析.md)、根README、文档索引、架构、部署、API、[分块说明](知识库分块策略.md)、测试规范及本条记录。
- **基线/环境**：`org1028` / `8bb24c9` 上未提交工作区；JDK21、已有后端依赖。命令均从仓库根执行，证据在
  `evidence/knowledge-docling-20261105/`
  ，不覆盖原分块/父子策略证据。真实测试服务当次为docling-serve1.38.2、jobkit3.9.1、Docling2.142.1、core2.104.0。
- **RED及修正**
  ：持久化探针初跑退出1，复现原映射丢掉parser；高层撤权探针退出1，复现已受理任务标识未留存；响应容量探针退出1，复现超限误作查询暂时失败直到超时。独立审查后新增特殊文本MIME、稳定状态/结果重试撤权探针，各先退出1复现缺口；修正后定向检查通过。首次live因合成DOCX缺失表格网格而退出1，核对原始响应无表格节点后修正夹具；初始日志保留，不算成功证据。
- **离线协议/持久化**：
  `DOCLING_EVIDENCE_DIR="$PWD/evidence/knowledge-docling-20261105/offline-review-fixed" bash scripts/verification/knowledge/docling/verify.sh offline`
  退出0，协议与文本79项、持久化3项通过，覆盖真实HTTP客户端、自有loopback、标准multipart、文本零调用（含特殊MIME）、taskId续查、稳定状态和结果重试前撤权、错误和容量边界；内存Mapper不代表真实SQL事务。此前67项结果另存
  `offline-final/`。
- **真实 Docling**：以用户指定测试地址设置 `NEWPLATFORM_DOCLING_BASE_URL`，执行
  `DOCLING_EVIDENCE_DIR="$PWD/evidence/knowledge-docling-20261105/live-final" bash scripts/verification/knowledge/docling/verify.sh live`
  退出0，5项通过：中文DOCX标题/表格、两页PDF正文/真实页码及PNG
  OCR；只提交脚本自动生成的合成文件，不上传业务文件。进度、segments、原始结果及源码摘要保留在该目录；审查修正前的成功样本另存
  `live-valid-fixture/`，不覆盖早期记录。
- **高层回归**：
  `KNOWLEDGE_PARENT_CHILD_RETRIEVAL_EVIDENCE_DIR="$PWD/evidence/knowledge-docling-20261105/retrieval-review-fixed" bash scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh green`
  退出0，16场景195检查通过。真实KnowledgeService/KnowledgeData配合内存及边界替身，涵盖四种策略、父子检索、未知提交拒绝、原Docling任务续查、终态重试和撤权留存；未调用真实模型或向量服务。
- **既有解析/数据回归**：
  `KNOWLEDGE_CHUNKING_EVIDENCE_DIR="$PWD/evidence/knowledge-docling-20261105/chunking-regression" bash scripts/verification/knowledge/chunking/verify-chunking.sh green`
  退出0，原分块34项、原解析12项通过；
  `CHUNKING_PERSISTENCE_EVIDENCE_DIR="$PWD/evidence/knowledge-docling-20261105/persistence-regression" bash scripts/verification/knowledge/chunking/verify-persistence.sh`
  退出0，57项通过。
- **后端构建**：
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn --offline --batch-mode --no-transfer-progress -s evidence/knowledge-parent-child-20261105/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  初次退出0，`BUILD SUCCESS`；日志 `backend-build.log`。审查修正后使用相同命令再构建退出0、`BUILD SUCCESS`，日志
  `backend-build-final.log`。明确跳过Maven测试，独立于上述专项探针结果。
- **独立审查**：fresh
  reviewer初审发现特殊文本MIME及稳定状态下权限重查两项P2，已按文本扩展名和每次HTTP前授权回调修正并新增回归；对两项修正及直接影响的只读复审确认均已解决、无新增阻断项。普通文件上传仍由Tika识别MIME，显式MIME的兼容案例来自createArtifact等入口。按仓库配置请求reviewer模型与推理参数，平台未提供实际runtime元数据，不把请求值当已核验运行型号。
- **静态/文档**：`git diff --check`、
  `bash -n scripts/verification/knowledge/docling/verify.sh scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh`
  均退出0；`/usr/bin/python3 evidence/knowledge-docling-20261105/verify-documentation.py`
  退出0，核对9份文档、288处本地链接、95个目标、11项Docling变量和20份改动文本。协议/真实样本证据对应的8份相关源码/脚本摘要与最终内容一致；最终清单、文档检查及JAR摘要保存在本轮证据目录。
- **限制**：未部署、重启、Git提交/推送、修改业务库或重建既有索引；未做业务库、真实Embedding/向量服务全链路、复杂合并表格、批量容量或生产环境验收。客户端live与本地替身回归不替代这些验收。

### 知识库父子分块与父块检索返回

- **原因/范围**：按用户要求新增 `PARENT_CHILD`
  。父块递归切分且无重叠，子块仅在所属父块及解析页内切分；本地保存两级正文，仅对子块生成Embedding和向量。原General、递归文本、章节结构及新建表单递归默认保留。
- **检索行为**
  ：子命中只关联同一资源、文档、来源版本和有效代次的父块，返回父ID、正文、页码、位置和引用。同父多子命中取最高召回分，先去重再以父正文重排；关键词回退遵循相同规则。缺失或不一致的父关系不输出子正文，最终topK按父块计数；有限子候选去重后可以少于topK。图谱拼接跳过子块避免重复正文。
- **参数/界面**：原 `chunkSize/chunkOverlap` 用作子块参数，新增 `parentChunkSize`
  默认4000且须大于子块长度；表单只在父子模式显示父长度及子参数，切片列表区分父、子和普通块，父结果标明角色。非父子模式保留父长度配置但不参与有效快照和漂移比较，旧资源浏览不自动补写。向量统计排除父块，覆盖率按可向量化的普通块和子块计算，完整父子索引仍为100%。
- **持久化/兼容**：新增[010增量](../db/010_knowledge_parent_child_chunking.sql)
  的五个可空类型列，previousIndex仅在原bit25之后追加bit26。旧普通切片不回填；已有文档须显式重建后生效，`chunkCount`
  为持久化父子行总数。010须在新Mapper部署前由授权操作者执行，本轮未对业务库执行DDL。
- **同步文档**：[分块策略](知识库分块策略.md)、API、架构、部署指南、文档索引、数据迁移规范、测试规范及本条记录。
- **基线/环境**：开始于 `org1028` / `34b35ca` 加既有未提交工作区，收尾验证对应 `2b9153f`
  加本轮后续修正；代理未执行提交。Java21及现有Node/Chrome/Playwright。以下命令均从仓库根执行，新增证据位于
  `evidence/knowledge-parent-child-20261105/`，不覆盖前三策略和向量连接历史记录。
- **算法RED/GREEN**：
  `KNOWLEDGE_PARENT_CHILD_EVIDENCE_DIR="$PWD/evidence/knowledge-parent-child-20261105/algorithm/red" bash scripts/verification/knowledge/chunking/verify-parent-child-chunking.sh`
  退出1，旧实现拒绝合法父子配置；以 `algorithm/green` 输出目录重跑退出0，76项通过，覆盖两级正文、归属、长度、UTF16、来源及原三策略一致性。
  `KNOWLEDGE_CHUNKING_EVIDENCE_DIR="$PWD/evidence/knowledge-parent-child-20261105/algorithm/parser-regression" bash scripts/verification/knowledge/chunking/verify-chunking.sh green`
  退出0，原分块34项、合成解析12项通过。
- **检索RED/GREEN**：`bash scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh legacy`
  退出1，角色投影前置成立后的有效基线为2通过、7失败、17次检查；初次缺角色投影的日志另存且不计有效RED。
  `bash scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh green`
  退出0，13场景、150次检查通过：样例4父+11子共15行，仅11次Embedding输入及11个向量点；覆盖父引用、去重、父重排、关键词、孤儿与跨范围关系排除及旧策略UUID。真实知识服务及Data配合内存Mapper和边界替身，未调用真实模型或向量服务。
- **持久化/统计**：
  `CHUNKING_PERSISTENCE_EVIDENCE_DIR="$PWD/evidence/knowledge-parent-child-20261105/persistence" bash scripts/verification/knowledge/chunking/verify-persistence.sh`
  退出0，最终57项通过；覆盖定义、代次、checkpoint及新旧切片投影，阶段更新保留父长、普通策略显式重配清空有效父长，当前配置与活动代策略不同的两个方向均按行角色统计并提示重建。
- **隔离SQL**：
  `KNOWLEDGE_CHUNK_SQL_EVIDENCE_DIR="$PWD/evidence/knowledge-parent-child-20261105/sql" bash scripts/verification/knowledge/chunking/verify-sql.sh`
  退出0，PG9.2.4上30项通过；在任务自建无网络、无端口、无挂载容器实跑008/009/010及当前MyBatis BoundSql，并清理自身容器，未接触业务库。
- **表单/视觉**：
  `KNOWLEDGE_CHUNKING_EDITOR_EVIDENCE_DIR=evidence/knowledge-parent-child-20261105/frontend/green node scripts/verification/knowledge/chunking/verify-editor.mjs`
  退出0，69项通过；同脚本以 `frontend/visual` 输出运行同样通过69项。此前以 `frontend/red`
  输出运行退出1，复现显式null父长度被误拒，修正后保留null形状。使用真实UiSelect、宽版Modal、editorGuard及项目样式，覆盖键盘、焦点、关闭保护、参数/JSON/只读/保存状态、桌面浅色和390px深色父子参数区域；候选/API为替身，未发API请求。主代理已查看最终两张截图，未独立挂载完整KnowledgeView路由。
- **向量表单回归**：
  `KNOWLEDGE_VECTOR_EDITOR_EVIDENCE_DIR=evidence/knowledge-parent-child-20261105/frontend/vector-preservation node scripts/verification/knowledge/vector/verify-editor.mjs`
  退出0，原五类连接及凭证122项通过；使用合成API，不是厂商联调。
- **整合构建/检索**：
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn --offline --batch-mode --no-transfer-progress -s evidence/knowledge-parent-child-20261105/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0；`npm --prefix web run build` 退出0，包含vue-tsc和Vite。后端明确跳过Maven测试。最终当前Data及新增旧索引兼容断言下重跑
  `bash scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh green` 退出0，13场景160次检查通过；先前150项日志另存
  `retrieval/green/probe-before-final-data.log`。
- **当前源码复核**：执行期间源码格式发生变化，旧摘要不冒充当前证据。以
  `KNOWLEDGE_PARENT_CHILD_EVIDENCE_DIR="$PWD/evidence/knowledge-parent-child-20261105/algorithm/final"`
  重跑同一父子算法脚本退出0、76项通过；以
  `KNOWLEDGE_CHUNKING_EVIDENCE_DIR="$PWD/evidence/knowledge-parent-child-20261105/algorithm/parser-final"` 重跑同一
  `verify-chunking.sh green` 退出0、34+12项通过。最终检索160项对应更新后的源码；当前摘要单独记录，不覆盖早期记录。
- **独立审查**：核心算法/索引/父返回/Graph与持久化/统计/UI分别由fresh
  reviewer只读审查，均未确认可触发的实质缺陷。源码格式变化后对当前三份核心文件再次定向复核，无契约回归；审查者未重复运行构建、探针或业务服务，运行证据由主代理核对。
- **静态/文档**：`git diff --check 34b35ca` 退出0；五份分块shell的 `bash -n` 及
  `node --check scripts/verification/knowledge/chunking/verify-editor.mjs` 退出0。
  `/usr/bin/python3 evidence/knowledge-parent-child-20261105/verify-documentation.py`
  退出0，8份相关文档的249处本地链接、65个目标、围栏及36份文本的空白/末尾换行检查通过；摘要与最终源码哈希分别在
  `documentation-check.json`、`final-sources.sha256`。
- **未执行边界**：代理未部署、重启、自动重建既有索引或执行Git提交推送；业务库、真实Embedding/向量服务、图谱抽取端到端及生产容量未联调。本地替身探针不代表真实提供商或业务环境验收。

### 统一知识检索与业务权限最终评审稿

- **原因/范围**：按用户“出最终文档”的要求，收敛已确认的本平台建库、单一知识检索工具、后台按 Run
  确定授权范围及通用可选策略。明确初始化上限、每次取数与模型输入前的当前权限、普通智能体兼容、三类知识归属、可信最终主体、原文/历史/成果及撤权边界。
- **设计状态**：工具 Schema、范围对象、策略契约和30项验收均为待实现设计；公共/部门受众、管理员业务正文、身份接口、撤权 SLA
  等单列为待评审业务细则。区分发布依赖冻结与知识内容快照，保留首期显式依赖约束，不把方案写成现有 API 或部署能力。
- **同步文档**：新增[最终方案](业务知识权限/02-统一知识检索与业务权限最终方案.md)
  ，为[原讨论稿](业务知识权限/01-分层知识库与业务数据权限方案.md)增加评审入口提示，更新[文档索引](README.md)
  及本条记录；原讨论和历史验证正文保留。
- **兼容/迁移**：仅文档变更，不改变应用、共享接口、数据库和运行环境；后续实施及迁移需按已确认业务契约另行开展。
- **基线/环境**：`org1028` / `34b35ca` 加既有未提交工作区；本轮限定上述4份文档，不处理其他并行变更。
- **验证**：仓库根执行 `/usr/bin/python3` 内联检查，退出0，`FINAL_KNOWLEDGE_DOC_CHECK_PASSED`
  ：新稿及本轮新增导航的18处本地链接、13个不同目标存在；14个主章节、5个代码围栏、1份JSON工具示例、3张Mermaid图的分支/括号静态检查、30项验收编号及新稿空白检查通过。
  `git diff --check -- docs/README.md docs/CHANGELOG.md docs/业务知识权限/01-分层知识库与业务数据权限方案.md docs/业务知识权限/02-统一知识检索与业务权限最终方案.md`
  退出0。
- **保留性核对**：原讨论稿正文和索引其他内容保持不变；首次日志比较因并行任务更新退出1，定向核对仅其原有条目的链接统计从284改为288，保留该更新后比较通过。原讨论稿中的历史验证没有改写。
- **限制**：Mermaid仅做源码静态检查，未执行图形渲染；纯文档交付未运行前后端构建或业务测试，未联调真实身份、投资平台、向量服务或模型；未执行数据库写入、DDL、部署、重启、Git
  提交或推送。

### 知识库向量连接界面调整与 PostgreSQL、Elasticsearch 接入

- **原因/范围**
  ：按用户反馈美化知识库编辑器的向量连接，并在原Qdrant、Milvus、Weaviate基础上增加PostgreSQL（pgvector）及Elasticsearch。连接组件占满表单宽度，桌面类型/地址同行、密钥占整行，已保存引用折叠展示，窄屏纵向排列；复用真实UiSelect及既有主题变量。
- **接入行为**：PG通过已有JDBC驱动执行自有向量表的创建、批量写入、精确cosine检索和删除，动态识别扩展schema；ES按8.x
  REST协议实现dense_vector、API Key、逐项批量结果检查及带文档/版本过滤的检索。两类均参与默认/自定义配置、冻结索引连接和旧代清理。
- **配置/秘密**：新增 `NEWPLATFORM_KNOWLEDGE_VECTOR_USERNAME`、`NEWPLATFORM_KNOWLEDGE_VECTOR_PASSWORD`
  。默认PG账户仅在服务端读取，自定义账户通过原知识专用接口整体加密，资源只保留引用；PG地址支持两种写法及唯一可选sslmode参数，禁止内嵌凭证及其他驱动参数；ES使用已编码API
  Key。
- **兼容/迁移**
  ：沿用既有009类型列，无新增业务库DDL，不修改旧索引位置；新增类型不自动迁移或重建旧向量。PG目标需预装vector扩展，表固定public，扩展可位于其他schema；没有真实厂商兼容性验收。原分块策略、三种类型及历史记录保留。
- **同步文档**：[向量连接](知识库向量连接.md)、根README、文档索引、开发/架构/API/部署指南及本条记录；专题第6节标明旧原始证据不完整，第7节记录本轮重新验证。
- **基线/环境**：`org1028` / `34b35ca` 加既有未提交工作区，JDK21.0.7及现有Node/Chrome/Playwright。以下命令均在仓库根执行，证据位于
  `evidence/knowledge-pg-es-20261105/`。
- **构建**：
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn --offline --batch-mode --no-transfer-progress -s evidence/knowledge-pg-es-20261105/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0，日志 `backend-build-final.log`；此前默认settings离线解析缓存插件失败，使用与既有缓存仓库ID一致的临时settings后通过，未改根构建配置。
  `npm --prefix web run build` 在PG地址修复后重跑退出0，日志 `web-build-final.log`。后端跳过Maven测试。
- **网关**：
  `VECTOR_GATEWAY_EVIDENCE_DIR="$PWD/evidence/knowledge-pg-es-20261105/gateway/final-verified" bash scripts/verification/knowledge/vector/verify-gateway.sh green`
  退出0，80+52项通过；PG使用fake JDBC，ES使用loopback HTTP协议夹具。
- **配置/凭证**：
  `KNOWLEDGE_VECTOR_PERSISTENCE_EVIDENCE_DIR="$PWD/evidence/knowledge-pg-es-20261105/persistence/final-verified" bash scripts/verification/knowledge/vector/verify-persistence.sh`
  退出0，136项通过，含AES-GCM、目标绑定及旧HTTP凭证摘要兼容；Mapper及事务为替身。
- **元数据SQL**：
  `KNOWLEDGE_VECTOR_SQL_EVIDENCE_DIR="$PWD/evidence/knowledge-pg-es-20261105/sql/final-verified" bash scripts/verification/knowledge/vector/verify-sql.sh`
  退出0，在无网络/端口/挂载的自有PG9.2.4容器执行23项并清理；只验证元数据列及Mapper，不是pgvector联调。
- **表单回归/审查修复**：
  `KNOWLEDGE_VECTOR_EDITOR_EVIDENCE_DIR="$PWD/evidence/knowledge-pg-es-20261105/frontend/url-fix-final" node scripts/verification/knowledge/vector/verify-editor.mjs`
  退出0，122项通过，UiSelect/API/候选使用替身。对应 `url-fix-red/`
  先以退出1复现合法sslmode被前端拒绝；改为原始query全串校验并补凭证保存按钮/请求断言后通过。独立后端审查未确认P1/P2，前端定向复审关闭原地址问题，未确认新的实质问题。
- **实际渲染**：`node evidence/knowledge-pg-es-20261105/visual/verify-visual.mjs`
  退出0，32项通过。真实UiSelect、宽版Modal、editorGuard及项目样式，覆盖1440浅色与390/360深色下的向量区域、键盘ArrowDown/Escape和焦点恢复、凭证保存/失败/请求中/只读及表单保存状态、底边对齐和横向溢出；API和候选组件为替身。首轮夹具在保存后检查已移除账户行而失败，调整为保存前测量后通过，未修改应用源码。截图、摘要和源码哈希在
  `visual/`，主代理已查看桌面与390深色PG账户截图。
- **静态检查**：`git diff --check`、三份向量shell脚本的 `bash -n` 及表单脚本的 `node --check` 均退出0；`/usr/bin/python3`
  文档检查退出0，9份相关文档的288处本地链接、代码围栏、空白及配置名称检查通过；14个相关新增文本文件无行尾空白且保留末尾换行。摘要为
  `documentation-check.json` 和 `delivery-verification-summary.json`。
- **限制**：未联调真实pgvector、Elasticsearch、Embedding或业务服务，未对业务库执行增量，未部署、重启、重建既有知识索引或执行Git提交推送。

### UI 变更前强制使用设计技能

- **原因/范围**：根据用户对界面质量的反馈，在根 [AGENTS.md](../AGENTS.md#7-ui-变更必须先使用设计技能) 增加协作规则：每次 UI
  变更前必须读取并使用 `ui-ux-pro-max`，局部或小改动也不得跳过。
- **执行要求**：结合现有设计规范确定布局、信息层级、间距和交互，优先复用组件；交付前按改动范围检查实际渲染、桌面与窄屏布局及相关交互状态，明确未验证项。
- **兼容/迁移**：仅更新协作规则及本条记录，不改变应用行为、接口或数据库，不涉及迁移。
- **验证**：仓库根执行 `/usr/bin/python3` 内联文档检查，退出0，`UI_RULE_DOC_CHECK_PASSED`：强制时序、小改动范围、渲染核验要求及2处本地链接通过；
  `git diff --check -- AGENTS.md docs/CHANGELOG.md` 退出0。纯文档变更，未运行前后端构建或业务测试。

### 分层知识库与业务数据权限设计

- **原因/范围**
  ：按用户“每项目有知识库，同时有公共、部门知识库且均需鉴权”的需求，补充共享业务智能体、分层知识库受众、平台与业务权限交集、可信最终用户及本地/外部检索责任的设计；明确会话、原生状态、引用、下载和派生成果的来源继承及撤权边界。
- **确认更新**：用户已明确三类知识库在本 AI 平台建设和检索，方案据此明确本地取数的权限执行责任；外部/混合托管只保留为后续扩展参考，不将此确认扩大为对其他业务规则或代码实施的授权。
- **通用性补充**
  ：根据用户指出的普通智能体兼容问题，明确在服务层提供统一策略执行点、按目标资源和动作选择注册式业务策略；未启用附加保护的资源沿用原平台授权，已启用但配置损坏的资源拒绝相应访问。补充无知识库工具、混合来源、跨智能体保护及策略故障隔离，新增5类未来验收场景，不把投资权限查询放进全局认证或所有Run前置流程。
- **同步文档**：新增[业务数据权限方案](业务知识权限/01-分层知识库与业务数据权限方案.md)，更新文档索引及本条记录；方案明确为建议和未实现，不将设计写入当前
  API 或架构能力。
- **兼容/迁移**：仅文档变更，不改变应用、共享契约或数据库。管理员业务正文边界、公共/部门受众、真实身份协议及后续持久化等方案选择须在实现前确认；首期建议继续使用显式绑定和冻结依赖。
- **基线/环境**：`org1028` / `34b35ca` 加既有知识库分块和向量连接等未提交工作区；本次只增补方案、索引和记录，不覆盖已有工作。
- **验证**：仓库根执行 `/usr/bin/python3` 内联文档检查，退出0，`DOC_DESIGN_CHECK_PASSED`
  ：12处本地链接、11个不同目标存在，16个设计章节及围栏完整，新增文档无行尾空白；任务开始副本对比确认索引和日志既有正文均保留。
  `git diff --check -- docs/README.md docs/CHANGELOG.md` 退出0。源码定向检索范围和搜索式记录在方案第16节，未匹配的 `rg`
  退出1不代表业务验收失败。
- **通用性文档验证**：仓库根执行 `/usr/bin/python3` 内联检查，退出0，`DOC_POLICY_EXTENSION_CHECK_PASSED`
  ：12处本地链接、11个不同目标、16个主章节、6个扩展子节和25类未来验收场景检查通过；任务开始副本对比确认日志既有正文和索引其他内容保留。差异空白检查退出0，未执行普通智能体或业务策略的应用级测试。
- **限制**：未实现业务权限，未运行构建或业务测试，未进行真实 IAM、投资平台、向量服务或模型联调；未执行数据库写入、DDL、服务操作或
  Git 提交推送。

### 知识库默认配置与自定义向量连接

- **原因/范围**
  ：按用户要求将逐库“向量服务凭证引用”升级为平台默认/自定义连接。新建默认由配置文件提供类型、地址和密钥；自定义提供Qdrant、Milvus、Weaviate，新增对应入库、检索、清理适配，保留既有分块策略实现。
- **秘密边界**
  ：默认配置文件密钥只在发送时解析，不进入资源或索引快照；显式自定义的空密钥不回退到默认。新建/维护者通过知识专用接口保存绑定类型/地址、使用专用AAD的随机命名加密凭证，只返回专用DB引用，原管理员全局凭证权限不变。索引与后台清理冻结实际库类型和连接，类型/地址变化要求显式重建。
- **兼容/部署**
  ：旧资源模式缺失/null/空白走默认，旧无类型索引仍Qdrant；旧逐库Qdrant凭证不覆盖默认，共用凭证须配置在默认连接，独立凭证改为显式自定义。新增[009](../db/009_knowledge_vector_connection.sql)
  七个可空列，checkpoint仅末尾追加bit25，需核对008并在新Mapper前应用；业务库未执行增量，不自动迁移或重建。
- **同步文档**：[向量连接](知识库向量连接.md)、根README、文档索引、开发/架构/API/部署指南及迁移/测试规范；既有分块记录保留原验证边界。
- **基线/环境**：`org1028` / `34b35ca` 加本轮及此前分块未提交工作区；JDK21.0.7、Node23.11.0、Chrome/Playwright。下列命令均在仓库根执行，最终证据
  `evidence/knowledge-vector-20261105/`。
- **构建**：
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn --offline --batch-mode --no-transfer-progress -s evidence/knowledge-vector-20261105/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0，234个源文件按release21编译，跳过Maven测试；日志 `backend-build.log`。`npm --prefix web run build`
  退出0，Vue类型检查及Vite构建通过，日志 `web-build-final.log`；首轮的TS2769事件调用失败保留在 `web-build.log`，已修复。
- **专项验证**（均退出0；向量专项256项，原分块表单回归34项）：
    -
    `VECTOR_GATEWAY_EVIDENCE_DIR="$PWD/evidence/knowledge-vector-20261105/gateway/final-verified" bash scripts/verification/knowledge/vector/verify-gateway.sh green`
    ：80项，生产网关发往自有loopback HTTP夹具，三库请求、鉴权、过滤、维度、部分失败和幂等删除；含新代裸全局引用HTTP零请求拒绝、历史无类型DB引用兼容。最终源码清单在该目录。
    -
    `KNOWLEDGE_VECTOR_PERSISTENCE_EVIDENCE_DIR="$PWD/evidence/knowledge-vector-20261105/persistence/final-green" bash scripts/verification/knowledge/vector/verify-persistence.sh`
    ：77项，真实codec/代次/checkpoint、默认与自定义、实际AES-GCM/目标绑定/跨用途拒绝及真实权限逻辑；Mapper/事务使用内存替身，非业务数据库事务。
    -
    `KNOWLEDGE_VECTOR_SQL_EVIDENCE_DIR="$PWD/evidence/knowledge-vector-20261105/sql/final-green" bash scripts/verification/knowledge/vector/verify-sql.sh`
    ：真实PostgreSQL9.2.4中20项，当前BoundSql和009，覆盖四表字段、迁移NULL、INSERT/UPDATE/CAS、bit25和按类型地址筛选；自有无网络/端口/挂载容器已清理，首次夹具缺列失败保留于
    `attempt-1/`。
    - `node scripts/verification/knowledge/vector/verify-editor.mjs`
      ：79项，真实编辑器/JSON/专用密钥组件、合成API与资源/组织候选，向量选择为原生select；覆盖默认及三类型、自定义密钥/只读引用、保存失败、JSON敏感字段、请求中锁定、切回默认清密钥、旧字段形态和readonly/saving。既有分块UiSelect为替身，不能据此证明其弹层/键盘行为。
    -
    `KNOWLEDGE_CHUNKING_EDITOR_EVIDENCE_DIR="$PWD/evidence/knowledge-vector-20261105/chunk-editor-regression" node scripts/verification/knowledge/chunking/verify-editor.mjs`
    ：原34项断言通过。旧入口仅新增可选证据目录，不改原断言，不覆盖历史输出。
- **审查/失败修复**
  ：独立review提出任意全局DB凭证可外发的P1及JSON敏感字段/迟到密钥响应两个P2，均实际复现、修复并复审关闭；历史P1资源/运行态RED、UI两项RED、Milvus真实响应形状和Weaviate大批量响应RED分别保留。最终定向复审未发现新实质问题。打包JAR内两份Mapper及application.yml与当前源码一致。
- **静态/交付边界**：`git diff --check`、三个shell的 `bash -n`、两个浏览器入口的 `node --check`
  均退出0；10份文档275处本地链接、2份XML与36份本轮源码/脚本/文档文本检查通过，记录 `docs-static.log`；最终源码摘要在
  `final-source-manifest.json`。文档和索引已同步。未执行真实厂商/Embedding联调、业务库写入、部署、服务重启、提交或推送；构建和夹具不等于业务环境已启用。

### 知识库新增递归文本与章节结构分块

- **原因/范围**：原 General 是固定长度/重叠算法的展示项，用户确认扩展为固定长度、递归文本、章节结构，明确排除自定义分隔符。本次在
  `org1028` / `34b35ca` 加未提交工作区实现解析、分块、资源配置、索引代次/旧索引 checkpoint、漂移统计及知识库表单；不改原权限或向量成功后切换代次的规则。
- **行为/兼容**：新建表单默认 `RECURSIVE`；历史缺省/null/空白策略继续
  General，仅改描述不补写字段。严格校验整数字符长度与重叠；章节不使用字符重叠，保留标题层级，长章节继续细分，无法识别标题时回退递归。普通解析路径及
  General 窗口保持原行为，PDF 不按视觉排版猜测标题。切换策略/有效参数会提示已有文档重建，不自动发起入库或模型调用。
- **持久化/部署**：新增 [008](../db/008_knowledge_chunk_strategy.sql)，仅为定义、代次及旧索引 checkpoint
  各增加一个可空策略列，位图仅在末尾追加新位；不修改已应用 002，不回填历史数据。新库亦需初始化后应用 008，新 Mapper
  部署前须由获授权操作者执行；本轮业务库未执行增量，也未重启服务或重建已有文档。
- **同步文档
  **：[分块策略](知识库分块策略.md)、[索引](README.md)、[接口](API.md#13-知识库分块策略)、[架构](ARCHITECTURE.md#6-数据文件与知识)、[部署](DEPLOYMENT.md#9-知识库分块策略-008-增量)、[迁移规范](standards/backend/data-migration.md)、[测试入口](standards/testing.md#4-专项脚本入口与副作用)
  ；原[界面改版记录](DrQ功能补齐/09-知识库界面改版与验收.md)新增历史边界说明，不改写旧验收。
- **实际验证**：以下均从仓库根执行，JDK21.0.7、Node23.11.0，日志在 `evidence/knowledge-chunking-20261105/`：
    -
    `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn --offline --batch-mode --no-transfer-progress -s evidence/knowledge-chunking-20261105/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
    退出0，230个源文件按release21编译，跳过Maven测试；最终日志 `backend-build-final.log`。
    - `npm --prefix web run build` 退出0，Vue类型检查及Vite构建通过，日志 `web-build.log`。
    -
    `KNOWLEDGE_CHUNKING_EVIDENCE_DIR="$PWD/evidence/knowledge-chunking-20261105/algorithms/review-fix-green" bash scripts/verification/knowledge/chunking/verify-chunking.sh`
    退出0，分块34项、真实DOCX/HTML/PDF等解析12项；覆盖120组General旧算法逐片对照及80组递归组合。格式化HTML/软换行标题修复前4项真实RED，修复后GREEN；六份普通解析输出快照对照无差异。
    -
    `CHUNKING_PERSISTENCE_EVIDENCE_DIR="$PWD/evidence/knowledge-chunking-20261105/persistence-green" bash scripts/verification/knowledge/chunking/verify-persistence.sh`
    退出0，25项；真实codec、代次和checkpoint转换，内存Mapper与统计漂移。实现前复现配置丢策略、策略切换不提示重建、旧索引丢策略三类行为失败，退出1。
    - `bash scripts/verification/knowledge/chunking/verify-sql.sh` 退出0，真实MyBatis
      BoundSql及008在无网络、无端口、无挂载的任务自有PostgreSQL9.2.4容器通过20项，覆盖旧NULL、三策略、查询/更新/CAS和checkpoint；已清理自有容器。首轮实际SQL发现配置UPDATE重复绑定，修复后重跑通过。
    - `node scripts/verification/knowledge/chunking/verify-editor.mjs`
      退出0，Playwright真实编辑器/JsonEditor夹具34项；三策略保存、旧缺省/null不补写、参数与JSON错误、隐藏重叠/切回校验、依赖/版本保留及只读/保存禁用。前端旧缺省长度问题先真实RED后修复。API、资源/组织选择器及UiSelect为替身，生产下拉弹层/键盘行为只做静态核对。
    - `git diff --check`、三个新增shell入口的 `bash -n` 均退出0；文档/静态内联检查退出0，9份文档227处本地链接、2份Mapper
      XML及新增脚本空白通过，记录为 `docs-static.log`。
- **质量门禁/限制**
  ：独立review发现格式化标题换行导致章节识别失效的P2，已复现、修复并复审关闭；最终未发现新实质问题。前后端构建及专项证据不等于业务库迁移、完整平台端到端或真实Embedding/Qdrant效果验收，相关外部操作未执行。没有提交或推送本次变更。

### 资源包已删除成员显示清理状态并恢复有效内容分配

- **原因/范围**：资源包仍引用已删除 Skill 时，页面将其混为不可见成员，后端转授遍历历史 ID 后返回不存在，导致管理员和合法分配员均无法分配。基于
  `org1028` / `41036e2` 的未提交工作区，调整资源包、授权、角色、API Key 服务及相关 Mapper
  和资源包页面；补充隔离回归，兼容既有组织批量探针的新查询，并为其脚本增加独立证据目录参数。
- **行为**：保留历史 `resourceIds`，新增仅含 ID、名称、类型的 `cleanedResources`
  ，页面灰显“已清理”，有效数量与权限交集只计算未删除成员。已删除草稿名称优先于旧发布名回显。单条、批量、角色分配/已有受众扩权及
  Key 新增绑定/扩大受众共用有效成员转授规则；无权查看、未加载、停用的有效资源仍按原规则校验。仅剩菜单只接受 `USE`
  ；完全无有效内容拒绝新增转授并返回 `409 RESOURCE_BUNDLE_EMPTY`；有效资源真实依赖已删除时返回
  `409 DEPENDENCY_UNAVAILABLE`。
- **兼容/文档**：不批量改写业务数据或发布快照，无新增
  DDL、依赖或配置；真正空包仍仅管理员或创建者可维护。同步[接口契约](API.md#12-资源包已清理成员与有效转授)、[架构](ARCHITECTURE.md)、[资源包说明](资源包菜单权限/README.md#当前规则2026-11-05)
  和[测试入口](standards/testing.md#4-专项脚本入口与副作用)。下列命令均在仓库根执行，证据根目录为
  `evidence/resource-bundles-20261105/`。
- **构建**：`npm --prefix web run build` 退出0；
  `JAVA_HOME="$(/usr/libexec/java_home -v 21)" mvn --offline --batch-mode --no-transfer-progress -s evidence/operations-ui-20261104/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0，固定 JDK21，跳过 Maven 测试。日志为 `web-build-final.log`、`backend-build-final.log`；打包 JAR 中两份资源包相关
  Mapper 与当前源码一致。
- **服务回归**：
  `BUNDLE_VERIFY_EVIDENCE_DIR="$PWD/evidence/resource-bundles-20261105/backend/final" bash scripts/verification/resource_bundles/verify-deleted-member-transfer.sh`
  退出0，真实服务与内存 Mapper 的14场景、61断言通过，覆盖单条/批量分配、角色分配及已有角色扩权、Key
  创建、空包/纯菜单、菜单非法动作、权限/范围/停用/真实依赖拒绝和成功审计。
  `ORGANIZATION_BATCH_EVIDENCE_DIR="$PWD/evidence/resource-bundles-20261105/organization-batch" bash scripts/verification/identity/verify-organization-batch.sh`
  退出0，既有组织批量授权337项通过。日志为 `backend-final.log`、`organization-batch.log`。
- **SQL/页面**：
  `BUNDLE_SQL_EVIDENCE_DIR="$PWD/evidence/resource-bundles-20261105/sql/final" bash scripts/verification/resource_bundles/verify-sql.sh`
  退出0，真实 MyBatis BoundSql 在任务自有 PostgreSQL9.2.4 中26项通过，覆盖混合包、菜单/空包、管理资格、分页/count
  及删除草稿名称；容器无网络、端口和挂载，已清理。
  `BUNDLE_BROWSER_EVIDENCE_DIR=evidence/resource-bundles-20261105/browser/final-verified PLAYWRIGHT_MODULE=/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright node scripts/verification/resource_bundles/verify-browser.mjs`
  退出0，合成 API
  浏览器20项通过，涵盖管理员/分配员、清理名称/计数、编辑保留历史、分配提交、不可见/无权限拒绝及菜单/空包。无未匹配接口、外部请求、浏览器异常或页面错误提示；报告记录的11份源码摘要与当前一致，桌面及390px浅深色截图已核对。
- **红绿/审查**：修前服务探针复现混合包/菜单包404，SQL红测复现管理资格排除及迁移墓碑名称回退错误，页面红测复现清理展示/分配及菜单弹窗计数问题；证据分别保留于
  `backend/probe.log`、`sql/red-behavior/`、`sql/red-review/`、`browser/report.json`、`browser/red-review.log`
  。截图复核另发现夹具误将无分页接口返回分页对象，新增错误提示检测先在 `browser/red-fixture/` 红测复现，再修正夹具并完成最终20项绿测；早期
  `browser/final/` 的19项结果不作为最终页面验收。独立审查提出的名称回显、弹窗计数及两处动态覆盖遗漏均已修复复核。三个 shell
  入口的 `bash -n`、浏览器脚本 `node --check`、`git diff HEAD --check`、新增文档链接及源码路径检查退出0。
- **限制**：服务探针使用内存 Mapper/事务替身，SQL 仅合成最小关系表，页面使用合成 API；不等于真实数据库事务、用户中心或已部署服务联调。角色扩权拒绝路径及
  Key 更新扩大受众分支未单独动态验证，不能由成功分支推定。未执行业务数据写入、部署、重启、提交或推送，现有服务须更新代码后生效。

### 选人区域紧凑布局与列表视觉优化

- **原因/范围**：按用户截图反馈，收紧共用选人区域中过多的按钮、回显、说明、卡片边框及分页留白。基于 `org1028` / `1bb1747`
  及已有未提交组织权限修复工作区，本轮修改 `PersonPicker.vue`、`OrganizationPicker.vue` 的视觉展示，补充浏览器布局验证。
- **界面**：组织选择增加可选 `compact`
  样式，将图标、当前范围、箭头合为一行字段；桌面与人员来源分段切换同行，窄屏换行。搜索控件对齐，人员使用连续列表、首字标识、两级姓名/账号和轻量状态，选中时高亮并显示勾选。完整用户ID保留在条目提示中，无账号/工号时用ID兜底；分页保留总数、页大小及完整页码导航，压缩组件内间距。
- **行为/兼容**：原组织筛选、切换清空、外部范围复用、来源搜索、禁用、错误重试和嵌套弹窗交互继续沿用；`compact`
  默认关闭，其他组织选择入口保留原展示。此次没有后端接口、权限、数据结构、依赖或配置调整。同步[前端视觉规范](standards/frontend/README.md#8-界面层级与视觉约定)。
- **验证**：仓库根执行 `npm --prefix web run build`，退出0；执行
  `IDENTITY_BROWSER_EVIDENCE_DIR=evidence/person-picker-ui-20261105/browser node scripts/verification/identity/verify-browser.mjs`
  ，退出0、48项，含原42项交互和1440/390/360px浅深主题的6项选人布局检查；校验控件不溢出、分页条数可见且文字完整。无未匹配API、外部请求、浏览器异常或失败请求；报告及截图位于
  `evidence/person-picker-ui-20261105/browser/`，构建及浏览器日志位于其上级目录。最终浅深色截图已人工核对；生产组件由主代理定向复核，
  `git diff --check`、文档链接与源码摘要核对退出0。
- **限制**：浏览器使用合成API，仅验证当前前端及交互；后台沿用前轮实现，本轮未重跑后台回归或联调真实用户中心。未部署、重启、提交或推送。

## 2026-11-04

### 共用选人入口先筛组织并限制默认人员范围

- **原因/范围**：按用户要求，角色分配、资源包个人分配及个人配额的共用选人入口增加组织筛选；以最新 `1bb1747` / `org1028`
  为基线重新检查权限，修复人员接口省略 `orgId` 时仍可查询原全量范围的缺口。用户明确确认平台管理员沿用全组织范围，其他账号仅限本人有效组织及全部有效下级，多归属取并集。
- **界面**：`PersonPicker` 默认在人员来源、搜索框之前提供组织单选；切换或清除组织清空旧人选、重置分页并作废旧列表响应，保存中禁用筛选及清除。显式传入
  `orgId`（含空字符串）的页面复用外部条件，运行治理不重复显示组织控件。
- **后端**：Controller 从可信 `Actor` 传入许可根，本地 SQL 在分页与计数前递归限制有效子树，以 `EXISTS`
  避免重复。用户中心将有效部门排序去重后只发一次分页请求，保留上游顺序与 `total`
  ；空或失效归属直接空页、零远端请求。受限精确账号/ID查询同样受部门范围约束；异常返回页包含越界或缺少有效部门人员时，在同步前整页返回
  `502 USERHUB_INVALID_RESPONSE`。
- **兼容/文档**：HTTP 参数和返回形状保持兼容，内部筛选记录与方法保留旧签名；授权保存继续执行既有管理及转授校验，无新增
  DDL、依赖或配置。同步[接口契约](API.md#9-真实组织人员资料与临时登录)、[架构](ARCHITECTURE.md#41-真人与组织)、[前端规范](standards/frontend/README.md#2-api分页与竞态)、[同步方案](组织与人员对接/组织与人员同步方案.md#41-组织层级与选择弹窗)
  和[测试入口](standards/testing.md#4-专项脚本入口与副作用)。下列验证均在仓库根目录执行，证据根目录为
  `evidence/person-picker-scope-20261104/`。
- **构建**：`npm --prefix web run build` 退出0；
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn --offline --batch-mode --no-transfer-progress -s evidence/operations-ui-20261104/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  退出0，固定 JDK21、跳过 Maven 测试。日志为 `web-build.log`、`backend-build.log`。
- **后台回归**：
  `ORGANIZATION_SCOPE_EVIDENCE_DIR="$PWD/evidence/person-picker-scope-20261104/backend/green/organization" bash scripts/verification/identity/verify-organization-scope.sh`、
  `IDENTITY_VERIFY_EVIDENCE_DIR="$PWD/evidence/person-picker-scope-20261104/backend/green/userhub" bash scripts/verification/identity/verify-userhub.sh`
  均退出0；当前源码范围探针242项、目录115项、客户端274项、同步352项通过，使用内存 HTTP/Mapper
  替身。新增红测先复现默认范围缺失、空归属远端请求、受限本地管理员捷径及异常上游页未拒绝，失败记录位于
  `backend/red-organization.log` 和 `backend/red-userhub.log`。
- **真实 SQL**：
  `ORGANIZATION_SCOPE_EVIDENCE_DIR="$PWD/evidence/person-picker-scope-20261104/backend/green/sql" bash scripts/verification/identity/verify-organization-scope-sql.sh`
  退出0，当前 MyBatis BoundSql 的38个场景在
  PostgreSQL9.2.4通过（20组织目录、18人员范围），覆盖默认范围、父子孙、兄弟排除、重叠根、多归属去重、分页/count、失效链及空范围。任务容器为
  `"none" {} []`，无网络、端口或挂载且已清理；修前 `own-default` 越界失败证据保存在 `backend/red/organization/`。
- **浏览器**：
  `IDENTITY_BROWSER_EVIDENCE_DIR=evidence/person-picker-scope-20261104/browser node scripts/verification/identity/verify-browser.mjs`
  退出0、42项，覆盖五处选人调用、两种人员来源、单 `orgId`、清除/切换、迟到响应、外部条件复用、禁用态及390px浅深主题嵌套弹窗。286个合成
  API 请求，无未匹配接口、外部请求、浏览器错误或失败请求；报告 `browser/report.json` 记录源码摘要一致。首轮19项既有检查后因缺少组织选择按钮失败，终端记录保存在
  `browser/red/first-red.log`；首轮原始JSON已被后续运行覆盖。
- **审查/静态核对**：生产组件、Controller/UserHub、筛选记录、Mapper 及 Java 探针已独立审查，无剩余确定缺陷；浏览器脚本由主代理定向核对。两个组织范围
  shell 脚本的 `bash -n`、最终 `git diff --check`、文档相对链接及当前源码摘要检查退出0；打包 JAR 中 Mapper 与当前源文件一致。
- **限制**：本次为未提交工作区验证，未执行提交、推送、业务部署或重启。SQL 使用隔离的最小关系表夹具，浏览器使用合成
  API；未联调真实用户中心或业务数据库，不能据此声称目标环境已更新或完整上游协议已验收。历史管理员组织范围记录保留原验证边界，本条为新增默认人员范围和共用组件的最新结论。

### 平台管理员保护与统一组织可选范围

- **原因/范围**：用户批准管理员角色保护设计后授权实施，并追加所有非管理员组织选择限本人组织及下级，明确覆盖授权、资源配置、API
  Key和运营筛选，且后台必须校验。涉及角色领域、组织目录SQL、资源保存、运营查询及前端组织选择/只读回显。
- **管理员**：角色保存在锁内读取可信 `systemRole=PLATFORM_ADMIN` 后立即返回 `409 SYSTEM_ROLE_IMMUTABLE`
  ，原值保存也拒绝，不写定义、关系或成功审计；角色卡片隐藏编辑并加函数guard。管理员治理/资源/菜单继续复用既有统一分支；成员分配、撤销及普通角色维护保留，只更新新建管理员种子说明，不修复或自动恢复历史成员数据。
- **组织范围**
  ：非管理员使用当前服务端有效组织及有效后代并集，空归属为空；目录SQL先限范围再分页/计数，默认许可森林顶层，搜索/直属层共享条件。父节点、组织lookup、显式人员组织（含UserHub调用前）、资源显式维护组织（含原值）及运营组织筛选拒绝越界ID。管理员仍可查询全目录；原授权转授、角色/Key/配额的管理员入口及SELF/SUBTREE语义保留。
- **前端与兼容**：Skill
  ZIP导入改用共享组织选择器，允许后台返回的下级；人员及适用配额的只读组织名称若被精确403拒绝，保留合法记录并显示ID，其他错误仍展示，选择与保存规则不放宽。普通角色编码pattern修正Chromium连字符兼容，保留原字符契约。接口响应形状保持原样，管理员定义保存和非管理员越界组织请求收紧为上述错误；无DDL、迁移、依赖或配置变更。
- **文档**
  ：同步[接口契约](API.md#9-真实组织人员资料与临时登录)、[系统架构](ARCHITECTURE.md#4-身份角色与权限)、[组织人员指南](组织与人员对接/组织与人员同步方案.md#42-统一组织可选范围)、[测试入口](standards/testing.md#4-专项脚本入口与副作用)、[索引](README.md)
  及[设计状态](组织与授权重构/03-平台管理员保护与权限放行设计.md)
  ，新增[实施与验证记录](组织与授权重构/04-管理员保护实施与验证记录.md)。原设计轮次和既有治理变更记录保留，不回写历史验证结论。
- **构建与回归**：仓库根JDK21离线Maven clean package退出0（测试跳过），末次 `npm --prefix web run build`
  退出0；主代理确认当前4个Vue源码与dist sourcemap完全一致。`verify-platform-admin.sh` 115、`verify-organization-scope.sh`
  217及旧目录115、`verify-userhub.sh` 客户端274/同步302均通过；`verify-organization-scope-sql.sh`
  当前BoundSql在真实PG9.2.4完成20个场景，任务容器无网络/端口/挂载且清理。完整命令、退出码和本轮证据路径见实施记录，不以构建、静态SQL或断言数量替代行为范围。
- **浏览器与对照**
  ：管理员13、组织选择5、只读名称3项检查退出0，全部为合成API；预期lookup403/500单独记录，无未匹配API、外部请求或未预期浏览器错误。管理员定义、组织后台4个缺口、Skill旧下拉和只读人员/配额旧列表均保留有效前态失败对照；前态源码只在任务证据目录中重建，未回退工作区。早期夹具404/NPE及缺Playwright不作为红测依据。
- **独立审查与限制**：后端及前端分别fresh reviewer只读审查，均无确定阻塞问题。保留私人会话/文件/运行正文等归属边界，未逐一实跑全部私人内容端点、发布/转授和Key
  HTTP矩阵；浏览器配额夹具只证明名称回退，不证明真实祖先配额适用性，401及运营名称500分支未动态演练。未连接业务库、真实IAM/UserHub或模型，未部署、启停业务服务、提交或推送；本地验证不代表目标环境完整验收。
- **交付检查**：8份文档245个本地链接目标均存在；3份后端脚本语法、2份浏览器脚本语法及 `git diff --check`
  均退出0。审查冻结后源码摘要保持一致，原CHANGELOG正文与运营SQL脚本变更完整保留；最终状态及文件摘要见本轮
  `verification-summary.json`。

### 运行治理筛选布局与组织、人员范围联动

- **原因/范围**：修复完整人员目录嵌入工具栏造成大块留白的问题；按追加要求调整为组织在前、用户在后，组织统计与人员候选均包含本级及全部有效下级。涉及
  `OperationsView.vue`、`PersonPicker.vue`、`OperationsMapper.xml` 和组织范围 SQL 回归脚本。
- **界面与选人**：顶部改为带标签的紧凑网格，人员搜索和分页放入弹窗，支持姓名回填、清除、取消和焦点恢复。组织变化清空旧用户；已同步与用户中心两种来源都传所选
  `orgId`，后台统一按子树分页，目录无需全部展开。未选组织时保留原人员范围。
- **统计范围**：追踪、用量、审计及其总数、概览/趋势/排行、MCP 日志和 CSV 共享有效组织子树；沿用本人约束和调用/审计组织快照，无有效调用的运行才回退当前成员关系。关系以
  `EXISTS` 匹配以免重复计数，失效起点为空、不穿透失效链。配额与保留策略仍使用各自管理范围。
- **兼容/文档**：`orgId` 从精确本级扩为本级及有效下级，参数及返回结构保持原形，无新增 DDL、依赖或配置。`PersonPicker.orgId`
  为可选属性，旧调用不增加组织条件。同步[接口契约](API.md#10-运行治理的组织筛选)、[前端规范](standards/frontend/README.md#8-界面层级与视觉约定)
  和[测试入口](standards/testing.md#4-专项脚本入口与副作用)。
- **代码状态**：本次验证对应 `org1028` 当前工作区；期间共享工作区已产生 `9b4b43a` 并整理相关文件格式，最终证据按最新源码重新生成，文件摘要保存在
  `evidence/operations-ui-20261104/`。本代理未执行 Git 提交、推送或切换。
- **构建**：仓库根执行 `npm --prefix web run build`，退出 0；执行
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn --offline --batch-mode --no-transfer-progress -s evidence/operations-ui-20261104/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  ，退出 0。Maven 跳过测试，日志分别为 `web-build.log`、`backend-build.log`。
- **浏览器**：仓库根执行 `node evidence/operations-ui-20261104/browser-preview.mjs`，退出 0、44 项检查；Chrome 使用合成
  API，覆盖本地/UserHub 候选参数、父子孙人员、排除其他公司、切换清空、控件顺序、两主题及1646/1440/1024/768/390宽度、空态/错误重试、禁用与焦点。桌面筛选区实测158px，窄屏无横向溢出；报告
  `browser-report.json`、6张截图及 `browser.log`。新增组织联动修前因人员请求缺 `orgId` 失败，红测保存于
  `browser-scope-red.log`。
- **SQL**：仓库根执行 `bash scripts/verification/operations/verify-organization-scope-sql.sh`，最终28项通过，34条语句使用当前
  XML 的真实 MyBatis BoundSql；真实 PostgreSQL9.2.4 验证父子孙、失效链/起点、环、重复关系、三类分页、本人范围、快照优先与聚合范围。修前父级仅1条、漏子孙的失败证据保存在
  `sql/red/`。任务容器无网络/端口/挂载且已清理；脚本修正后另执行
  `DOCKER_HOST="unix://$HOME/.docker/run/docker.sock" DOCKER_CONTEXT=codex-operations-invalid-context NEWPLATFORM_OPERATIONS_SQL_EVIDENCE_DIR="$PWD/evidence/operations-ui-20261104/sql-context-override" bash scripts/verification/operations/verify-organization-scope-sql.sh`
  ，退出0、28项通过，确认无效 context 不覆盖已校验本机目标。
- **独立审查**：生产界面、共享选人属性、组织统计 SQL 及回归探针已独立复核。审查发现验证脚本的 Docker context 可覆盖已校验
  host，已固定脚本子进程目标、清除覆盖变量并复验；复审确认该P2关闭，无剩余确定缺陷。并行提交后的格式整理经复核未改变已审查语义。
- **限制**：SQL 使用最小关系表夹具，浏览器使用合成 API；未连接真实用户中心或业务库验证完整约束、CSV HTTP
  链路和上游筛选行为，未部署或重启业务服务。构建、夹具和隔离 SQL 不代表目标环境联调通过。

### 平台管理员角色保护与权限放行设计 v0.1（未实施）

- **原因/范围**：按用户“平台管理员不可编辑、不被权限校验住”的要求编写设计；用户进一步明确仅放开平台治理与资源权限，保留他人会话、私人文件和运行记录的归属隔离。本轮只新增方案并同步索引、变更记录，不实施应用或数据修改。
- **方案**：基于现有 `systemRole=PLATFORM_ADMIN` 锁定管理员角色定义，拟由角色保存服务返回 `409 SYSTEM_ROLE_IMMUTABLE`
  ，前端移除该角色编辑入口；成员分配、撤销及普通角色维护保留。现有功能资格、资源动作、目录 SQL、菜单和管理组织范围已有管理员分支，优先复用并补充
  24 项后续验收场景；认证、资源/依赖状态、执行范围、配额、API Key 与私人内容边界继续生效。
- **同步文档**：新增[管理员角色保护与权限放行设计](组织与授权重构/03-平台管理员保护与权限放行设计.md)
  ，更新[文档索引](README.md)。架构及 API 当前行为说明不改写为已实现方案。
- **版本/兼容**：起始分析为 `57acc46` / `org1028` 未提交工作区；编写期间共享工作区新增 `4737a6a`
  ，首轮旧源码快照一致性检查失败，已重新核对当前角色、身份、目录和前端关键分支并更新源码引用。交付以 `4737a6a`
  为基线；本次仅文档变更，无运行时接口、Schema、数据或配置变化。未来实施会收紧管理员角色的更新契约，不新增 DDL 或自动恢复已撤销资格。
- **验证**：仓库根执行 `/usr/bin/python3 -` 内联文档核对，退出 0；检查本方案、索引及本条记录的相对链接、源码引用、验收编号、未实施状态、占位符和文本空白，24
  个验收场景编号连续。本文引用的源码内容与 `4737a6a` 一致；索引和日志仅新增本方案入口与记录，保留原内容。`git diff --check`
  退出 0。早期方案/索引检查为 80 个链接、25 处源码行号引用；其余协作者的无关改动不属于本文修改范围，未覆盖或回退。
- **限制**：24 项为实施后验收要求，本轮未运行行为测试、构建、浏览器、真实 HTTP
  或数据库检查，未执行迁移、服务启停、提交或推送；文档静态检查不代表管理员保护已经实现或在目标环境验收。

### 组织默认13条并由后台查询全部下级人员

- **原因/范围**：用户在弹窗多选实现后追加“组织pageSize默认13、上级公司查到全部下级人员、范围逻辑交后台”，随后明确页面可正常传pageSize、其余按现有方案继续。基于
  `57acc46` / `org1028` 未提交工作区，本条是组织查询的最新行为；下条保留此前默认20条阶段的实现和验证证据。
- **前端请求**：组织树与组织弹窗继续使用常规 `apiPage`，显式发送默认 `pageSize=13`
  ；后台省略参数时也默认13，显式合法大小继续支持。人员分页保持20，页面只传所选单个 `orgId`
  ，不枚举子公司、不合并各公司人员页；提示范围为本级及全部下级，已同步来源仍只覆盖本地镜像。
- **后台查人**
  ：本地列表和count共用顶层递归CTE，包含有效本级及全部有效下级，通过EXISTS避免多组织关系重复，数据库统一搜索、计数和分页。失效链阻断、无有效起点返回空子树，UNION按ID去重并防环。用户中心模式一次SQL取所选子树ID，按原文支持的逗号字符串组成
  `departmentIds`，只发一次上游分页请求，保留total、顺序及同页同步；空树不HTTP、不退回全员。请求多部门与响应暂按单部门分别处理。
- **授权与兼容**：仅扩大人员查询范围，授权 `SELF/SUBTREE`
  判定、默认SELF、批量原子性和star零HTTP例外不变。未修改公共分页helper的20条默认值，无新增DDL；仍以前轮007为结构前置，未在业务库执行。
- **同步文档**
  ：更新[同步方案v0.4](组织与人员对接/组织与人员同步方案.md)、[API](API.md#9-真实组织人员资料与临时登录)、[架构](ARCHITECTURE.md)、[部署](DEPLOYMENT.md#32-人员目录与临时登录)、[前端规范](standards/frontend/README.md)、[测试规范](standards/testing.md)、[真实样例补充](组织与人员对接/用户中心用户与部门接口.md#8-真实返回与已确认接入规则)、[文档索引](README.md)、[根README](../README.md)
  和[Web说明](../web/README.md)。
- **审查与定向验证**：后台本地SQL/默认13及用户中心子树查询分别经独立审查，前端普通分页传参也经独立复核，无剩余P0–P2。仓库根执行
  `NEWPLATFORM_ORGANIZATION_EVIDENCE_DIR="$PWD/evidence/organization-picker-20261104/subtree-13" bash scripts/verification/identity/verify-organizations-sql.sh`
  ，退出0；含当前源码Controller/Data48项、BoundSql静态67项、同步302项及临时PostgreSQL9.2.4
  SQL50项。SQL实跑覆盖父子孙和无关组织、失效链、人员去重、分页/count、搜索/角色/状态组合与SELF/SUBTREE保持；任务容器无网络/端口/挂载且已清理，非JDBC或真实上游联调。红绿、命令、冻结hash见
  `evidence/organization-picker-20261104/subtree-13/verification-report.txt`。
- **完整构建与回归**：JDK21沿用下条完整离线 `clean package` 命令，退出0，日志 `subtree-13/maven-package-final.log`；
  `npm --prefix web run build` 退出0，最终日志 `subtree-13/web-build-explicit-13-final.log`。Maven仍跳过测试，另执行
  `IDENTITY_VERIFY_EVIDENCE_DIR="$PWD/evidence/organization-picker-20261104/subtree-13/userhub-regression" bash scripts/verification/identity/verify-userhub.sh`
  退出0，客户端274项、同步302项，共576项。`node evidence/organization-picker-20261104/ui-core/verify-ui-core.cjs`
  退出0/27项，最终记录为 `subtree-13/ui-core/explicit-13-green.log`，含原24项渲染/选择/迟到保护。
- **最终浏览器**：仓库根执行
  `IDENTITY_BROWSER_EVIDENCE_DIR=evidence/organization-picker-20261104/subtree-13/browser/attempt-5 node scripts/verification/identity/verify-browser.mjs`
  ，退出0/32项，包含此前31项和本地/UserHub两种来源的父子树、总数及分页检查。默认组织请求显式传13，显式20仍支持；父级包含未展开孙级，子级排除上级、兄弟和其他公司，人员请求只传单个orgId。报告记录237个API请求、11个写请求、3个预期503；无未匹配API、外部请求、非预期浏览器错误或失败请求，85个前端文件摘要与最终源码一致。10张截图保留，弹窗1440/390布局断言通过，最新390弹窗已人工核对。临时静态端口和Chrome已关闭；各轮fixture校准记录保留，最终以
  `subtree-13/browser/attempt-5/report.json` 为准。
- **限制**：未连接真实用户中心验证CSV筛选，也未执行业务库007、身份同步真实事务/FK或企业认证联调，未部署/重启既有服务、修改凭证、提交或推送。

### 组织按层级加载与弹窗多选授权

本节为追加默认13条和后台子树查人之前的已验证阶段；最新查询行为和验证以上条为准，原证据保留。

- **原因/范围**：按用户“组织区分层级、不要一次查出全部”和截图中“选择改为弹窗、允许多选”的要求，改造组织页及常规资源、角色/资源包、API
  Key和运营入口。基于 `57acc46` / `org1028` 未提交工作区，保留前轮真实人员同步、`star`本地例外及用户配置。
- **目录接口**：`GET /api/identity/organizations` 始终返回分页对象，默认1/20、最大100；无条件仅根，`parentId`
  仅直属下级，关键词搜索仍服务端分页。节点增加 `hasChildren/path`，SQL先分页再追本页真实祖先；新增最多100个ID的 `/lookup`
  回显，不拉全目录。
- **弹窗交互**：新增 `OrganizationTree/OrganizationPicker`
  ；根和展开分支按需分页、显式加载更多。授权跨分支多选最多100个，确认回填、取消/Escape保留原值；所属组织、筛选和配额等单值业务复用单选。勾父组织不自动勾下级，覆盖范围仍由SELF/SUBTREE决定。
- **批量授权**：新增 `/role-assignments/batch`、`/resource-bundle-grants/batch`，一次请求携带全部 `subjectIds`
  ，沿用角色/包锁、短事务和逐目标转授权校验，任一失败全批回滚；成功审计在事务正常返回后记录。角色重复仍409，包仍保留独立追加来源，原个人接口不变。
- **审查修复**：目录、批量授权及前端均经独立审查。前端审查发现未浏览页对象名称无法搜索、清空人员查询后旧响应回写，两项均已修复并复审接受：分配记录新增本地关联的
  `subjectName`
  查询投影，缺名回退ID；空查询先废弃在途请求，再清理结果。新增投影也经独立后端复审，未增加上游或逐条查名。浏览器随后发现树首次分支使用原始对象更新，接口已返回但加载提示不消失；补真实模板渲染红测后改为从reactive容器读取代理，并经独立复审及前端重新构建。
- **同步文档**
  ：更新[同步方案v0.4](组织与人员对接/组织与人员同步方案.md)、[接口契约](API.md#9-真实组织人员资料与临时登录)、[架构](ARCHITECTURE.md)、[部署说明](DEPLOYMENT.md#32-人员目录与临时登录)、[前端规范](standards/frontend/README.md)、[测试规范](standards/testing.md)、[接口真实样例说明](组织与人员对接/用户中心用户与部门接口.md#8-真实返回与已确认接入规则)、[文档索引](README.md)、[根README](../README.md)
  和[Web说明](../web/README.md)。
- **兼容/迁移**：组织GET移除无参数全量数组，前后端须一起升级；本轮没有新增DDL，仍以前轮007为结构前置。夜间全量同步保持独立。对话式创建A2UI的静态候选协议不在本轮弹窗范围，未据此声称所有内部组织候选已改分页。
- **构建/原回归**：仓库根执行
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn --offline --batch-mode --no-transfer-progress -s evidence/skill-preview-20261104/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  ，最终退出0/BUILD SUCCESS；`npm --prefix web run build` 退出0。Maven跳过测试，另执行
  `IDENTITY_VERIFY_EVIDENCE_DIR="$PWD/evidence/organization-picker-20261104/userhub-regression" bash scripts/verification/identity/verify-userhub.sh`
  ，退出0，客户端274项、同步275项（含star）通过，原历史证据保留。
- **定向验证**：`bash scripts/verification/identity/verify-organizations.sh` 退出0，Controller/Data44项与BoundSql静态37项；
  `bash scripts/verification/identity/verify-organizations-sql.sh`
  退出0，当前XML生成SQL在任务自有无网络、无端口、无挂载的临时PostgreSQL9.2.4中23项通过，容器已清理。
  `bash scripts/verification/identity/verify-organization-batch.sh`
  最终退出0，23场景337项，包含原301项及名称投影36项；事务/Mapper使用内存替身，名称SQL为BoundSql与结果处理器检查。
  `node evidence/organization-picker-20261104/ui-core/verify-ui-core.cjs` 退出0/24项；名称/清空查询与真实树渲染两组新增各4项均修前红、修后绿。证据统一保存于
  `evidence/organization-picker-20261104/`。
- **浏览器验证**：仓库根执行
  `IDENTITY_BROWSER_EVIDENCE_DIR=evidence/organization-picker-20261104/browser/attempt-6 node scripts/verification/identity/verify-browser.mjs`
  ，退出0/31项。覆盖层级与更多加载、跨分支/搜索/翻页保留、父不级联、取消/Escape/焦点、选择零POST与父保存完整ID批次、SELF/SUBTREE、两类跨页名称回显、清空查询后的迟到成功/错误，以及原人员授权回归；原21项保留，一项名称回显检查扩展为兼顾深层组织。1440/390页面和弹窗边界、无横向溢出检查通过，生成10张截图，其中两张弹窗截图已人工核对。报告
  `browser/attempt-6/report.json`
  记录222个API请求、11个写请求、3个预期注入503；未匹配API、外部请求、非预期浏览器错误和失败请求均0，85个前端源码摘要稳定且与当时源码一致。任务静态服务及Chrome已关闭；修前树加载失败证据和fixture校准尝试分目录保留，最终结果以attempt-6为准。
- **限制**：未执行业务库007、真实用户中心HTTP、企业认证或身份同步真实事务/FK联调，未部署/重启既有服务、修改凭证、提交或推送；隔离SQL和合成数据不代表目标业务环境验收。

### 首次接入真实组织人员，复用身份三表并重做同步链路

- **原因/范围**：用户提供真实用户/部门响应并授权按方案实施，确认“用户接口查到即有效、departmentIds暂按单部门、无筛选部门查询为全量、真实认证暂缺先模拟登录”。基于
  `57acc46` / `org1028`，重做用户中心 HTTP、目录/人员同步、临时登录、身份装配、授权刷新、后台计划身份和前端选人；不再沿用旧固定模拟账号体系及旧
  IAM 资料双写和短周期联网校验。用户后续明确仅保留 `star` 为本地管理员，该 ID 不调用用户接口。
- **数据/兼容**：新增 [007增量](../db/007_userhub_identity.sql)，补资料及同步列、删除旧身份来源三列，保留三表及现有
  FK、组合键、墓碑和行版本。旧模拟行因未真实同步退出在线目录，不迁移其 ID、不清理历史业务引用。007
  未在业务库执行、不由002执行器或应用自动部署，须与新应用协调，旧包不能与新结构混跑。
- **实现**：真实用户查询每次回写返回页，按上游
  total/顺序返回；单部门非空替换、空串清空、缺失/null保留。新部门及祖先在事务外补查后短事务提交。夜间02:00
  Shanghai与管理员人工全量共享规则，非法/空/失败不清目录。除 `star`
  外登录均用真实账号/ID查询后建立模拟会话；基础成员和指定管理员的一次性引导均由平台控制，上游角色不授予平台权限。角色/包新增授权和后台一次新执行显式刷新人员，普通请求保持本地查询，API
  Key继续独立服务身份。
- **star例外**：账号/ID登录、精确查找、人工刷新、授权前刷新及后台新执行均走本地。首次按 `user:star`
  锁初始化资料、空部门和管理员分配；为沿用投影，两同步时间对其记录本地初始化时间。允许未同步旧 `star`
  首次初始化启用，已初始化停用、墓碑和管理员撤销不恢复；上游返回保留 ID 明确拒绝，其他人员失败不回退。用户自行补充的地址、管理员默认值及凭证引用保留。
- **前端**：组织页区分已同步/用户中心，提供完整部门同步、单人刷新；角色、资源包与配额用分页
  PersonPicker，按需批量本地回显姓名，不全量加载人员或逐条联网。旧模拟维护 API、路由、菜单、固定账号初始化退出链路，原页面只保留停用提示。
- **同步文档**
  ：更新[同步方案v0.3](组织与人员对接/组织与人员同步方案.md)、[接口真实样例说明](组织与人员对接/用户中心用户与部门接口.md#8-真实返回与已确认接入规则)、[接口契约](API.md#9-真实组织人员资料与临时登录)、[部署配置](DEPLOYMENT.md#32-人员目录与临时登录)、[架构](ARCHITECTURE.md)、[数据规范](standards/backend/data-migration.md)、[测试规范](standards/testing.md)、[索引](README.md)、[根README](../README.md)
  及[Web说明](../web/README.md)；保留前序历史验证记录。
- **审查/修复**：后端独立审查发现管理员撤销后重授、停用/缺席主体逃过扩权复核、查人补查复活缺席部门，已修复并复审接受；`star`
  增补也通过独立静态审查。前端嵌套搜索表单误提交、首次错误被遮挡、迟到回显覆盖分页、授权翻页姓名缺失均已修复；复审另发现通用
  `PageState` 重试按钮默认提交父表单，已补 `type="button"` 并完成浏览器回归和复审，无剩余已知阻断项。
- **构建验证**：仓库根执行
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn --offline --batch-mode --no-transfer-progress -s evidence/skill-preview-20261104/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  ，退出0，`BUILD SUCCESS`，含 `star` 最终源码和用户最新配置，日志 `evidence/userhub-20261104/maven-package-star-final.log`
  ；该命令跳过 Maven 测试。`npm --prefix web run build` 退出0，完成类型检查和构建。
- **隔离回归**：`bash scripts/verification/identity/verify-userhub.sh > evidence/userhub-20261104/sync/run.log 2>&1`
  退出0，客户端274项、同步275项通过（同步含10项MyBatis SQL静态契约，不代表真实结果集）。`star`
  新增74项覆盖零HTTP、初始化、旧行例外、停用/墓碑、撤销历史、保留ID和普通用户不回退；实现前快照原201项通过、新增5组失败，总退出1，红绿证据及完整命令/hash在
  `sync/local-star-red/`、`sync/local-star-green/`
  。首轮绿测因探针预期停用刷新返回数据而实现返回403失败，明确改为断言403并保留状态不变和零HTTP检查后通过。原管理员重授/缺席部门复活的受控缺陷变体均退出1，证据保留在
  `sync/regression-red/`，未修改应用源。
- **浏览器回归**：`node scripts/verification/identity/verify-browser.mjs` 退出0，`USERHUB_BROWSER_PASSED checks=21`
  ；合成API共185次，未匹配接口、外部请求、非预期浏览器错误及失败请求均0。四类有效父表单搜索/Enter均零授权或配额POST，仅显式保存各+1；两个注入503均可见，错误重试不提交；组织授权分页姓名、用量迟到lookup和1440/390宽度检查通过。
  `browser/report.json` 的 `failed=null/sourceUnchanged=true`；临时静态服务和Chrome随脚本关闭，`failure.png`
  仅为早期夹具诊断，不代表最终结果。
- **限制**：未执行007、身份同步业务库写入或模拟数据清理，未重启/部署既有服务，未提交推送。凭证增补需求仅只读核对本机
  `platform_credential` 结构和主密钥是否就绪；用户随后确认自行配置，未由代理新增或修改凭证。无真实用户中心HTTP、身份同步SQL事务/FK及企业认证联调，合成API与内存事务验证不代表这些能力已在目标环境验收。

### 调整本地管理员账号的角色分配

- **原因/范围**：按用户最终明确的要求，将本地 `agent_platform` / `newplatform` 中账号 `admin`（显示名“平台管理员”）从企业成员切换为管理员。逻辑撤销原
  `platform-member` 个人分配，新增 `platform-admin` 个人分配；保留原已撤销的管理员分配历史。本轮曾误将用户显示名及角色名称改成
  `admin`，已在纠正事务内恢复为“平台管理员”。
- **兼容/文档**：角色编码仍为 `ADMIN`、系统标记仍为 `PLATFORM_ADMIN`
  ；恢复名称时按既有规则递增行版本。仅维护该账号的本地数据，不修改应用源码、Schema、其他用户分配或环境配置。同步[部署与配置](DEPLOYMENT.md)
  中角色分配与名称的区别；基于 `e554363` / `org1028` 共享工作区，保留既有未提交内容。
- **验证**：仓库根目录执行 `/usr/bin/python3 -`，使用 `psycopg2` 参数化 SQL 和短事务，退出 0；确认提交回执，撤销企业成员分配
  1 条、新增管理员分配 1 条，并恢复误改名称 2 处。新建只读连接，使用当前 `IdentityMapper` 的个人及组织有效角色条件回查
  PostgreSQL 9.2.23，结果仅含 `ADMIN`，`platformAdmin=true`、有效 `MEMBER=false`，账号显示名为“平台管理员”。脱敏最终证据为
  `evidence/local-admin-name-20261104/correction-result.json`；前序误操作结果单独保留，不作为最终状态。
- **限制**：本次为本地数据库维护，未执行构建、服务启停、真实 IAM 或浏览器验证，不代表其他环境或现有浏览器身份状态已刷新。

### 组织与人员同步方案 v0.2：复用三表并重设真实数据接入

- **原因/范围**：用户明确选择复用 `iam_user`、`iam_org`、`iam_user_org`，并说明此前用户、部门逻辑均服务于模拟，本次是首次接入真实用户。方案按真实接口重新设计，不以兼容旧
  mock/旧 IAM 资料逻辑为约束。
- **同步文档**：重写[组织与人员同步方案 v0.2](组织与人员对接/组织与人员同步方案.md)，更新[文档索引](README.md)；原 v0.1
  记录保留为历史。方案明确字段复用/新增/清理、20 个调用与查库场景、8 类旧逻辑替换范围、12 个后续业务验收场景和 5 项选择，其中
  D01 已由用户确认。
- **方案变化**：统一由用户中心维护真实资料及部门关系；部门夜间全量、人员按调用回写，缺失部门按 ID
  补齐后满足现有外键。登录衔接按尚待提供的真实认证协议重建，不默认继承旧身份刷新阈值、模拟角色或资料双写。首次真人状态、后台执行及授权前刷新列为显式策略，按需人员数据不宣称全员覆盖或停用即时到达。
- **兼容/版本**：基于 `e554363` / `org1028`
  的共享工作区，本任务仅编辑方案、索引和本记录。数据库字段调整、旧代码重写、模拟数据处置均为后续实施范围，本轮未修改应用代码、SQL、依赖、配置或用户提供的接口整理稿。
- **验证**：仓库根目录执行 `/usr/bin/python3 -` 内联方案核对，退出 0，输出
  `REUSE_IDENTITY_PLAN_PASSED version=0.2 existing_tables=3 new_tables=0 scenarios=20 acceptance_cases=12 decisions=5`
  ；20 个场景、12 个后续验收场景和 5 项选择编号唯一连续，10 个 Markdown
  表格及三份文档中的相对链接检查通过。确认复用现有三表、保留真实外键、旧模拟逻辑替换范围及新增镜像表方案无残留；7 个相关代码/SQL
  文件摘要、接口整理稿和索引/日志其他既有内容保持不变。`git diff --check` 退出 0。以上仅为文档与源码的静态核对，不是同步功能或真实联调验收。
- **限制**：用户 DTO、部门全量/补查语义、访问鉴权、真实登录协议及 ID 对应关系仍待提供；未连接数据库、启停服务、执行构建或真实调用，也未实施旧逻辑和模拟数据清理。

### 编写组织与人员三表同步及调用场景方案（历史 v0.1，已由 v0.2 替代）

- **原因/范围**：按用户“先出方案，再决定”的要求，提出三张用户中心镜像表、部门夜间全量、用户查询后回写的方案，重点列明哪些场景调用用户中心、哪些直接查库。
- **同步文档**：新增[组织与人员同步方案 v0.1](组织与人员对接/组织与人员同步方案.md)，同步[文档索引](README.md)。核实仓库已有
  `iam_user`、`iam_org`、`iam_user_org`，比较另建镜像与复用身份表；列出 19 个场景、当前页面/服务落点、关系完整性规则和 5
  项待用户选择。
- **兼容/状态**：源码核对起点为 `e554363` / `org1028`，收口时共享工作区已产生其他任务提交 `06d5c41`
  ，本任务仅编辑评审方案和导航记录，未新增或修改数据库、应用接口、业务代码、依赖、配置或任务。目录资料时间不代替
  IAM 验证时间，按需人员镜像不承诺全员覆盖；保留其他任务改动及原接口整理稿。
- **验证**：仓库根目录执行 `/usr/bin/python3 -` 内联方案核对，退出 0，输出
  `PLAN_DOC_VERIFICATION_PASSED scenarios=19 decisions=5 acceptance_cases=10 mirror_tables=3`；19 个场景、5 项决策、10
  个后续验收编号唯一且连续，9 个 Markdown 表格、三份文档的 120 处相对链接及方案内 19 处源码行号引用检查通过。对照当前代码核实既有三表、IAM
  5/15 秒状态边界、本地目录读取和现有关系整体重写路径；`git diff --check` 退出 0。以上仅为方案与源码的静态核对，非业务测试。
- **共享工作区复核**：收口期间既有文档被统一格式化并进入其他任务提交，首轮字节保留检查退出
  1；忽略排版空白及表格对齐后，确认索引/日志原有内容与接口整理稿内容保留，并重新定位关键源码入口。保留共享变更，仅修正本方案的基线说明和一处被换行拆开的粗体标记。
- **限制**：方案待用户决定；上游用户 DTO、完整部门集合、身份 ID 映射、鉴权与部门全量范围仍待确认。本轮未运行
  DDL、数据库写入、服务启停、构建、模型或真实用户中心调用，不将文档检查当作同步功能或 IAM 业务验收。

### 整理用户中心组织与人员对接接口

- **原因/范围**：根据用户提供的《投资平台组件接口文档.html》，整理“获取用户中心用户”和“查询部门树”，为后续组织、人员信息对接提供来源清晰的接口资料。
- **同步文档**：新增[用户中心用户与部门接口](组织与人员对接/用户中心用户与部门接口.md)，同步[文档索引](README.md)
  。保留原文字段、类型、必填性和枚举，区分用户响应字段声明、部门示例外层结构及自编示例，明确用户 DTO 未展开和部门返回为平铺列表。
- **兼容/版本**：基于 `e554363` / `org1028` 的未提交工作区；仅新增接口整理文档和导航记录，不修改业务代码、平台接口、权限、配置或数据库，无迁移。保留已有未提交改动。
- **验证**：仓库根目录执行 `/usr/bin/python3 -` 内联文档核对，最终退出 0，输出
  `DOC_VERIFICATION_PASSED declared_fields=44 example_envelope_fields=6 json_examples=5`：44 个原文声明字段的名称/类型/必填性一致，部门示例外层
  6 字段及原文响应值一致，5 份 JSON、10 个表格和三份文档中的 92 处相对链接通过，来源 SHA-256 未变。首轮检查器因原文 Word
  排版的不间断空格无法解析 JSON，退出 1；将解码后的排版空格转换为普通空格后重跑通过，未修改来源文件。
- **限制**：仅依据本次外部文档快照整理；未调用真实用户中心、连接数据库或实现同步。用户元素字段、鉴权、部门全量范围和增量规则等待接口方补充，不能据此认定已完成组织/人员对接。

### 业务技能预览改为目录树与行号原文

- **原因/范围**：按用户提供的文件树/源码截图，将 `SkillPackagePreview.vue`
  的路径平铺列表改为可折叠目录树，文件夹排在同级文件之前，显示短文件名并保留完整路径提示；右侧增加行号，长行横向滚动时行号保持可见。工具栏和内容面板沿用“文件与成果”样式，兼容浅深色与窄屏。
- **文档/兼容**：同步 [Web 使用说明](../web/README.md)。仅改预览组件展示，无接口、权限、持久化或迁移变化；保留既有固定包版本、下载、错误和不可预览提示。
- **版本/验证**：基于 `e554363` / `org1028` 未提交工作区。仓库根目录 `npm --prefix web run build` 退出 0；
  `node evidence/skill-preview-20261104/verify-tree-browser.mjs` 退出 0/16 场景，覆盖 1440/390
  宽度及浅深色、目录展开收起、文件短名称、行号随文件切换及对齐、长行滚动时行号固定、键盘焦点和既有预览/下载/错误/权限入口回归。源码摘要稳定，无未知
  API、外部请求或脚本异常；桌面、窄屏和滚动截图已核对，`git diff --check` 与同步文档相对链接检查通过。证据目录
  `evidence/skill-preview-20261104/browser-tree/`，构建日志 `evidence/skill-preview-20261104/frontend-build-tree.log`
  ，浏览器日志 `evidence/skill-preview-20261104/browser-tree.log`。
- **限制**：本次为前端展示调整，浏览器使用合成 API；不将本次页面检查作为真实后端、IAM 或业务数据库联调结果。

### 业务技能文件预览与原 ZIP 下载

- **原因/范围**：响应资源与应用中业务技能预览文件、下载压缩包的需求。卡片和列表新增入口；只读弹窗默认打开 `SKILL.md`
  ，可切换包内文本，显示空文件、二进制和 512 KiB 预览上限提示。下载校验 HTTP 状态后触发浏览器保存，失败展示原错误。
- **后端/权限**：SkillService、CapabilityController 新增文件清单与原文接口，既有 ZIP 下载增加可选包版本参数。所有读取要求独立
  `VIEW` 并核验包归属，文本核验路径/摘要/大小；弹窗固定包版本，目录下载当前草稿引用的原 ZIP。不扩展 API
  Key、数据库、依赖或发布流程，无迁移；未传版本的旧下载 URL 保持兼容。
- **同步文档/版本**：更新 [Web 使用说明](../web/README.md) 和[业务技能包接口说明](API.md#8-业务技能包预览与下载)。基于
  `e554363` / `org1028` 的未提交工作区；保留其他任务及前几轮 UI 改动。新增 `scripts/verification/skills/` 隔离探针。
- **后端验证**：仓库根目录 `bash scripts/verification/skills/verify-preview.sh` 首轮退出 1，确认旧实现缺少文件接口；实现后退出
  0/63 项，覆盖文本边界、原文安全、文件/包归属、VIEW 门禁、固定版本及 ZIP 原字节。首次完整 Maven 离线打包因缓存仓库 ID
  不匹配失败；显式使用本次证据目录的临时公开 Central 镜像 ID 后，Java 21 完整打包退出 0，226 个源码重新编译。命令为
  `JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn --offline --batch-mode --no-transfer-progress -s evidence/skill-preview-20261104/maven-offline-settings.xml -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true package`
  ，日志 `evidence/skill-preview-20261104/package-offline-mirror.log`；Maven 测试被跳过，隔离探针单独执行。
- **前端/审查**：首轮浏览器验证确认原页面缺少预览入口；最终 `npm --prefix web run build` 退出 0，
  `node evidence/skill-preview-20261104/verify-browser.mjs` 退出 0/14 场景，覆盖桌面/窄屏和浅深色、长路径、键盘焦点与关闭、文本切换、迟到响应、错误重试、VIEW
  入口、ZIP 实际下载事件和字节比对、403 不下载错误响应。当前摘要包含新组件且验证期间稳定，无未知
  API、外部请求或脚本错误；截图已核对，独立审查无阻断问题。`git diff --check`、新文件空白和同步文档相对链接检查通过；日志为
  `frontend-build-final.log`、`browser-final.log`，报告为 `browser/after-report.json`（均位于本次证据目录）。
- **证据/限制**：本机 `evidence/skill-preview-20261104/` 保留前后报告、截图、下载 ZIP、构建和隔离日志。浏览器 API
  全部使用合成数据，后端授权来源为替身；未验证真实 HTTP/IAM/业务数据库，不重启或部署既有服务。独立审查指出新组件需加入源码摘要，已调整最终验证脚本；不把构建或合成数据结果当作线上验收。

### 工作空间标签与 API Key 卡片对齐

- **原因/范围**：按用户截图修正两处对齐问题。侧栏工作空间标签使用对称内边距，让图标和文字垂直居中；API Key
  卡片采用纵向布局、操作栏贴底，消除同排卡片内容长短造成的底栏错位。
- **同步文档/兼容**：更新 [Web 使用说明](../web/README.md)。仅修改 `enterprise-ui.css` 与 `ApiKeysView.vue`
  的布局样式，无接口、权限、持久化或迁移变化。
- **版本/验证**：基于 `e554363` / `org1028` 未提交工作区。修复前真实 Chrome 的合成数据复现标签内容向上偏移 8px、同排操作栏高差
  70px；修复后两项偏差均为 0。仓库根目录执行 `npm --prefix web run build` 退出 0；
  `node evidence/ui-refinement-20261104/verify-alignment.mjs` 退出 0/4 项，覆盖 1440/390
  宽度、浅色舒适/深色紧凑布局，核实标签图文居中、卡片操作栏贴底、桌面同排对齐及无横向溢出。源码摘要稳定，无未知 API、外部请求或脚本异常；
  `git diff --check` 与同步文档相对链接检查通过。
- **证据/限制**：截图和前后几何报告在 `evidence/ui-refinement-20261104/alignment/`，构建日志为
  `evidence/ui-refinement-20261104/build-alignment.log`。浏览器全部 API 使用合成数据，仅核验展示；未访问真实后端、执行凭证写操作或重启既有服务。

### 工作台最近应用恢复到输入框上方

- **原因/范围**：按用户截图反馈，将“最近使用 / 智能体 / 工作流”及其应用列表移到聊天输入框上方，调整区块间距；保留原蓝灰背景和已有业务事件。
- **同步文档/兼容**：更新 [Web 使用说明](../web/README.md)。仅调整 `WorkbenchView.vue` 展示顺序，无接口、权限、持久化或迁移变化。
- **验证**：仓库根目录执行 `npm --prefix web run build` 退出 0；
  `node evidence/ui-refinement-20261104/verify-recent-order.mjs` 退出 0/4 项，覆盖 1440/390
  宽度下最近应用有记录与空态，核实上下顺序、左右对齐、无横向溢出、标签切换及模型菜单选择。当前源码摘要稳定，无未知
  API、外部请求或脚本异常；`git diff --check` 退出 0。截图与报告在 `evidence/ui-refinement-20261104/recent-order/`，构建日志为
  `build-recent-order.log`；浏览器使用全部 API 拦截的合成数据，不访问真实后端。

### 前端界面简化与办公视觉统一

- **原因/范围**：响应“前端 UI 去 AI
  味”，调整公共视觉层、平台导航、默认聊天、资源目录与登录页。采用细分隔和较小圆角，减少阴影、英文装饰及宣传文案；聊天输入提前，最近应用改为列表；资源名称前置并移除重复介绍区。按用户后续要求恢复原蓝灰色背景、原深色主题和登录页深蓝底。
- **兼容/文档**
  ：保留资源用户图标、服务端授权、手工创建与智能体创建入口、默认/专属聊天运行及原表单事件；不改接口、数据库、依赖或浏览器偏好保存契约，无迁移。同步 [Web 使用说明](../web/README.md)
  与[前端规范](standards/frontend/README.md)。
- **版本/环境**：基于 `e554363` / `org1028` 的未提交工作区，Node 23.11.0、Vue 3/Vite 6.4.5、本机 Chrome。保留本文件中另一任务已有的验证记录更新。
- **实际验证**：最终 `npm --prefix web run build` 退出 0（类型检查及打包，日志
  `evidence/ui-refinement-20261104/build-final.log`）。浏览器脚本 `node evidence/ui-refinement-20261104/verify-ui.mjs` 首轮
  34 项通过、1 项因夹具搜索匹配/控件定位预期错误失败；修正脚本后 `--search` 退出 0/1 项。修复审查发现后，`--picker` 退出 0/3
  项（390×900、1440×900、390×540，实际搜索与首/末项选择），`--recheck` 退出 0/15 项（工作台/登录四宽度、智能体/资源桌面、五页深色紧凑）。最终两份报告源码摘要稳定，无未知
  API、外部请求或脚本异常；浅/深色实际背景、登录对比及图标均核实。`git diff --check` 退出 0，三份同步文档的相对链接存在性检查通过。
- **审查/证据**：独立审查发现空聊天模型菜单向上裁切、登录文字对比及未注册品牌图标，均修复并经独立复审关闭；按用户要求撤回新配色。
  `evidence/ui-refinement-20261104/` 保留 HEAD 基线、首败报告和最终 `recheck-*.png`、`picker-report.json`、
  `recheck-report.json`。低高度页面可滚动聊天区和模型列表完成选择；上述命令均从仓库根目录执行，仅使用全部 API 拦截的合成数据。
- **限制**：本轮不重启既有业务服务、访问业务数据库或调用真实模型；浏览器夹具只证明覆盖页面的展示与交互，不代表真实
  IAM、模型或业务创建验收。

### 默认聊天固定模式与建设页面入口精简

- **原因/范围**：按本轮界面要求移除默认聊天的模式选择器、页面意图说明和仅问答切换，发送固定走 ASSISTED_CREATION；移除资源目录、知识库、自动化任务中的“对话式创建”快捷按钮，明确保留智能体页“让智能体帮我创建”及各页手动新建入口。
- **兼容/文档**：保留专属应用 STANDARD、历史 Run 按原 executionMode 观察、创建预览和确认边界；不改后端接口、权限、依赖版本或数据库结构。同步根 README、[接口说明](API.md) 与[开发指南](DEVELOPMENT.md)；旧专题中的模式选择及多页面快捷入口属于历史界面记录。
- **依赖排查**：首轮四个导入均为 MODULE_NOT_FOUND，清单/锁文件已声明对应版本；会话恢复后本机依赖已齐全，npm ls 确认 AG-UI 1.0.3、RxJS 7.8.1、Zod 3.25.76，当前 Vite 对三个原报错模块均返回 HTTP 200。本轮未重新安装或更改依赖。
- **版本/验证**：基于 b517400/org1028 的本轮工作区，Node 23.11.0/npm 11.6.2；`npm --prefix web run build` 退出 0（类型检查与
  Vite 构建），`npm --prefix web run verify:sse` 退出 0/243 项，
  `node evidence/frontend-chat-entry-20261104/verify-browser.mjs` 退出 0/42 项。真实 Chrome 覆盖默认/AGENT 意图的 AG-UI
  发送、智能体快捷入口跳转且不自动发送、其他八条建设路由无快捷按钮且保留手动新建、专属智能体仍走 STANDARD；无脚本异常或未匹配
  API。`git diff --check` 退出 0；本轮浏览器结果和输入区截图位于 `evidence/frontend-chat-entry-20261104/`。
- **限制**：本轮不重启既有服务，不访问业务数据库或调用真实模型；页面验证使用受控 API 夹具，不作为真实业务创建验收。

### STAR-2/5/6：真实应用结果核对与 DR-04 锁序返修

- **原因/范围**：继续用户已授权的剩余研发和验收。统筹核对正确包的03/04轮 HTTP、真实 SQL、Chrome、重启和清理记录；03原12项及浏览器/两类Run重启局部通过，后续新增探针未完成使整轮仍退出1。04为17/18，WEB_SEARCH合成Schema缺项已交研发只修夹具；真实浏览器另遇数据库死锁，不能声称整体全绿。
- **根因/裁决**：DR-04/P1来自Run写入先拿行锁再取快照advisory锁，而计量事务先持快照锁再通过外键等待同一Run行。由唯一研发只在既有RuntimeData中将快照解析移至首次Run写入之前，仍在原短事务、保留FK/计量/权限/配额，不新增重试；修复按独立新摘要和真实RED/GREEN验证，具体结果如下。
- **同步文档**：[08 统筹续办记录](对话式资源创建/08-统筹续办验证记录.md) 补正确包实际结果、首败、锁序和复审边界；[文档索引](README.md) 同步当前阻断，[架构](ARCHITECTURE.md) 补快照先于Run写入的锁序不变量，[部署指南](DEPLOYMENT.md) 区分006结构与实际应用锁序修复版本。冻结需求/计划正文和旧证据不改。外部API及005/006迁移契约不因锁序调整而改变，未给业务环境部署。
- **前期门禁/限制**：04首次死锁日志保留，03/04清理JSON已核对。当时要求强制交错RED/GREEN、同快照18项HTTP/SQL及浏览器/重启、独立真实JDBC/事务/升级与DR04新摘要复审；后续已按下列新证据补齐，不沿用旧摘要结论。真实外部provider、Embedding/Qdrant、企业IAM、用户业务原件与完整M/RC仍未验收；主任务、研发、验收继续进行中。
- **候选首轮进展**：RuntimeData新摘要`0f27e8fd…d7045`单独送审，420项源码/DDL/输入与新候选一致。研发旧实现真实强制交错RED退出1，新包两轮GREEN分别18/19项HTTP/SQL及浏览器/两类Run重启退出0；补create路径顺序、配额权限/调用前拒绝/账本和快照外键。Java274/SSR43/Java51/SSE243新快照回归均退出0；统筹`verify.mjs lock-order-green-02`的31项证据一致性核对退出0，不作新增业务用例。当时仍待独立新摘要复审，未提前关闭DR04或任务；首败及各轮清理保留。
- **独立新摘要实跑**：SQL新建/升级各20项及旧workflow保留；生产UsageService/MyBatis/真实事务的旧实现锁序RED保留，新实现30项/0失败。新摘要JDBC37项回归扩至72项，九个故障点覆盖确认冻结五写边界与领域/回执原子性，均退出0并完成各自容器/凭据回收；72包含37，不相加充数。统筹`verify.mjs lock-order-green-02 --review --atomicity`42项证据一致性核对退出0，并经CLI核验已上传研发包摘要/成员及删除下载副本。08、根README及索引补实际结果与最少外部门禁；06正式结论另行归档，整体M/RC和业务部署仍未通过。
- **本轮收口**：[06独立复审](对话式资源创建/06-返修复审与验收记录.md)第9～10节正式判定DR03/DR04指定最终候选局部返修通过，本范围不退回；独立11个容器/9端口/0匹配进程及两份副本已清理。统筹另在当前前端实跑`npm --prefix web run verify:sse`退出0/243项，[08统筹记录](对话式资源创建/08-统筹续办验证记录.md)归纳接受范围、产物组合和未完成事项。仅本机关系/锁序阻断关闭；STAR-2/5/6保持进行中，真实外部模型、知识索引、业务材料/IAM、全M/RC及业务部署不宣称完成。

## 2026-11-03

### STAR-2/5/6：续办隔离数据库、组件浏览器验证与缺陷闭环

- **原因/范围**：用户要求继续完成剩余工作。独立复审、隔离应用联调通过原 Crew 对话分别派发；需求/计划 v0.2 已批准且摘要一致，收敛 STAR-3/4 文档阶段状态。新增 `verify-sql-isolated.sh` 与 `SqlIsolationProbe.sql`，不改生产源码或业务契约。
- **同步文档**：新增[统筹续办验证记录](对话式资源创建/08-统筹续办验证记录.md)，同步根 README、文档索引、部署指南的当前隔离授权/005执行边界及本记录。冻结需求/计划与其他成员的实施、返修、复审和联调记录保持不变。
- **版本/目标**：`c1ae4d2` 加共享未提交实现；macOS Bash 3.2、Docker 28.3.0、缓存镜像 `newplatform-pg924:9.2.4`。只操作新建、无网络、无宿主业务挂载的容器与 `creation_probe` schema，不连接既有业务库或其他检出服务；随机测试凭据不入证据。
- **实际验证**：首轮真实 PostgreSQL 9.2.4 探针及新脚本独立复跑均退出 0，当前 002 建表/约束与 005 在新空库中执行，12 项 SQL 断言、并发 CAS 唯一胜者、数据库重启读回共 14 项通过；`bash -n` 通过。证据分别在 `evidence/continuation-lead-sql-20261103T150143Z` 与 `evidence/continuation-sql-20261103T151216Z`，两个容器和凭据均已清理。
- **组件浏览器**：`node evidence/continuation-lead-browser-surface/driver.mjs` 最终退出 0，当前生产 A2UI 组件在真实 Chrome 中 17 项交互通过，证据含动作、绑定、dirty/只读门禁、受控文件目录 HTTP 和截图；不连接应用后端。原生 option“可见”等待造成的首轮探针超时保留，将条件修正为 attached 后重跑，不覆盖首败或改业务组件；浏览器与回环服务已关闭。
- **完整前端入口**：`node evidence/continuation-lead-route-smoke/driver.mjs` 退出 0，30 项真实 Chrome/完整应用路由检查通过；覆盖五入口/原手工入口/按钮相邻/类型跳转/默认模式/无资格隐藏/零模型与零写请求。API 全为受控只读夹具，无后端代理，非真实 IAM 或领域落库。首轮 Actor 夹具缺必需数组的失败保留并补齐夹具后重跑，生产源码未改；浏览器及临时 Vite 已关闭。07 联调记录进入索引，新缺陷通过前不提前更新为成功。
- **复审与新缺陷**：DR-01/DR-02 已在指定返修快照上独立窄范围通过，[06 复审记录](对话式资源创建/06-返修复审与验收记录.md) 进入索引，STAR-6 依据实际复审改为进行中。真实应用完整约束联调另发现 INTEGRATION-DR-03/P1：creation 人工交互缺合法节点关系，五类预览被外键拒绝；已派发单一源码修复与独立复测，保留首败，未提前宣称修复完成。
- **关系修复文档**：研发新增006及CreationService/RuntimeData/行/Mapper的类型化关系分支后，同步API、架构、部署指南和根README的005→006先决条件、旧workflow约束保留、虚拟nodeId兼容与回退限制；独立SQL脚本改为应用006并记录其摘要，测试Run模式字面量对齐ASSISTED_CREATION。关系修复与应用GREEN以07/06实际新证据为准，不以文档同步代替验收。
- **006安装回归**：统筹再次执行 `bash scripts/verification/resource_creation/verify-sql-isolated.sh` 退出0，完整002→005→006在另一新容器执行并保留原14项SQL断言通过，证据 `evidence/continuation-sql-20261103T154330Z`，容器/卷/随机凭据已清理。该回归不包含新增交互关系断言或应用Mapper，不将重复14项算为新增业务覆盖。
- **运行版本守卫**：统筹发现 application-green-01 实际启动旧snapshot包，Python默认cwd绑定造成编译/运行目录错配；已交原研发最小修正并要求实际进程cwd/JAR/包内Mapper核对。旧/新包Mapper实际摘要已分别核对，新包映射与当前源码一致；这次3通过/9失败作为设施错版保留，不称候选修复已通过或据此替代新包复测。
- **兼容/限制**：没有给现有环境部署 005、写业务数据、启停既有业务服务、调用真实收费模型或执行 Git 发布；真实数据库层、组件浏览器通过不等于生产 MyBatis/领域事务、Java Run 恢复、完整页面闭环或 M/RC 全矩阵通过。STAR-5、STAR-6、主任务保持进行中，已批准本机夹具授权不重复询问。

### STAR-5：DEV-RETURN-01 终态冻结与历史知识状态局部返修

- **原因/范围**：独立审查 DEV-REVIEW-01 退回 DR-01/P1（身份拒绝阻断终态）和 DR-02/P2（删除文档导致历史 Run 404）。仅改 CreationService、CreationActions、KnowledgeService 和 CreationPanel，新增正向 Java/SSR 回归及独立证据入口；未改 RunService、IdentityService、原 AGENT/workflow/Key 契约或执行循环。
- **行为**：权威提案/步骤快照与当前权限导航/知识进度分离，终结无需用户仍可登录；读取和新保存仍重查当前身份/权限。知识进度显式 AVAILABLE/DOCUMENT_UNAVAILABLE/JOB_UNAVAILABLE/NOT_VISIBLE，保留原成功回执及 IDs，不重建材料或 job，不吞未知故障假称成功。
- **同步文档**：[返修记录](对话式资源创建/05-返修记录.md)、原实施记录的审计边界、验证矩阵导读、API、架构和索引。本轮需求/计划/AGENTS 摘要不变；原送审 artifact 不回写。
- **版本/兼容**：沿用 `c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f` 和原共享未提交分支，无新分支/提交/推送；无数据库结构、依赖、配置、发布/启用策略变更。仅可选进度投影新增 availability/notice，不回填历史数据。
- **验证**：正向断言先在原代码复现身份拒绝/404，均退出1；修正后 Java274、真实 CreationPanel SSR43，原 Java51/协议76/Schema76/SSR15/SSE243 及 Maven clean package、vue-tsc/Vite、shell语法、差异检查均退出0。原脚本在 HEAD+冻结快照+本轮源码覆盖的临时验证副本运行，避免覆盖原证据。完整命令/退出码和中间夹具修正记录随新证据交付；Maven明确跳过测试，不把构建写成业务测试。
- **限制/交接**：内存 Mapper/无事务/内存 ResourceService、可控身份门和同步 worker 调度；旧 loopback SDK仅两请求，SSR不是浏览器。真实 DB事务、IAM、重启、服务、模型/Embedding、M-01～10/RC-01～07 仍未完成，ENV-COORD-01 由统筹协调；待独立复审，未启动 STAR-6 或标任务完成。

### STAR-5：DEV-HANDOFF-01 本地实施与分层自测

- **原因/基线**：PLAN-REVIEW-01 重审后正式交接，沿用 `c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f` 的当前分支/共享未提交文档；冻结需求/计划 SHA256不变，不提交/推送/换分支。
- **范围**：固定 AG-UI 1.0、SDK1.0.3、rxjs7.8.1、zod3.25.76、A2UI0.8/catalog1；127锁包发布物/许可证核验、真实npm安装；新增两表待审SQL、类型行/Mapper、提案确认/稳定步骤/终态新Run续办；MODEL受控profile与同M纯问答回路；Vue白名单渲染/五页入口/精确结果导航；复用五类领域保存、四TOOL、原生Skill、知识材料与job、未启用计划。不发布/启用/触发，不改原手工默认或扩展权限模型。
- **同步文档**：[实施记录](对话式资源创建/03-实施记录.md)、[FR/AC/BR/M/RC矩阵与待审迁移](对话式资源创建/04-验证与输入清单.md)、输入manifest/配置字段模板，以及根README、索引、API、架构、开发/部署指南、数据规范。当前指南中的新增源码契约明确未部署，不覆盖旧文档历史结论。
- **验证**：完整来源10项（8材料+2许可）、127锁包；本检出npm ci/Maven package/vue-tsc+Vite退出0；SDK76项/31标准事件、真实Schema76项/66fixtures、Java51项、Vue SSR/wire15项、旧SSE243项通过；完整命令和退出码在专题证据。真实Schema发现嵌套valueMap不合法后按固定0.8修正；夹具/类型失败及复测均留痕，不以JSON解析代替Schema。
- **兼容/限制**：005仅编写未执行；未连接业务库/启停业务服务/调用真实模型或收费业务/运行浏览器。Java用内存Mapper/无事务替身，SSR/fake fetch不等于浏览器，native loopback两请求不等于完整Run/计量/真实provider。STAR-5未完成真实集成验收；缺隔离目标、相应操作授权、身份/模型/工具/知识/Skill/计划真实材料，按项受阻，须先交统筹审查协调后再推进，未启动STAR-6。

### STAR-4：PLAN-REVIEW-01 定向返修实施计划 v0.2

- **原因/输入**：v0.1 被统筹退回，不批准完整研发输入；基于实际 83795 bytes、SHA256 `d2d60694eb26a6dd808530af240838594caccdade858c38c23c37c0e8f7c279e` 最小返修。[需求 v0.2](对话式资源创建/01-需求文档.md) 的 SHA256 `7d0e5feaba1aea7f2c5d05297202f3db882e3178a928f6efba4b4c61681c0946` 和 DEC-01/02/03 不变。
- **范围/文档**：仅修[实施计划](对话式资源创建/02-实施计划.md)、本专题索引行和本记录，基线 `c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f`/org1028；保留他人未提交文档。R-01 增补状态乘积表、同 P/成功步骤账本的关联新 Run 续办、回执/历史/旧交互拒绝；R-02 落实 UI→原 STANDARD 同模型纯问答、请求/记忆/附件/停止/重连；RC-01～07 为后续回归契约。
- **兼容/来源**：业务代码/配置/依赖/数据库未改，无本轮迁移；方案仍是唯一 AgentScope 循环/两张专用表，既有终态不复活、成功步骤不重建。固定协议/SDK/catalog 不漂移；8 份官方材料只读核验，client Contents API 本轮复取一致；zod peer 补全为 `^3.25.18 \|\| ^4.0.0`，所选 3.25.76 保持。源码来源不代表 npm integrity/完整锁包/Schema/SDK 运行通过，IP-01 门禁保留。
- **验证/交付**：独立静态脚本重跑退出 0，23 FR/24 AC/12 BR、10 单元/矩阵、56 映射、DAG 10 节点/17 边保持，108 相对链接、24 计划表、5 JSON/5 SSE JSON 语法通过；13 个受保护文件 hash 未变，旧索引无关行/日志完整保留。`git diff --check` 退出 0，三新文档相对空文件 check 无告警/退出 1 仅表示差异。临时脚本首轮 RC 编号列解析误报（退出 1）已修正并保留日志；不冒称原样重跑作者 647 断言。完整命令/摘要/SHA256 和 R-01/R-02 回应随本次会话 artifact 交付并记 STAR-4，不代表协议或功能通过。
- **限制/状态**：未安装/构建、启停服务、访问业务端口、执行 DDL/数据库或业务写入、调用真实模型/收费业务、提交/推送或唤醒 STAR-5/6。数据库/环境/真实模型与材料依用例受阻；28080/25173 未核查或预占。不向旧会话交付；v0.2 待统筹重审，返修不等于批准，STAR-6 独立门禁保留。

### STAR-4：对话式资源创建 v0.1 实施计划

- **原因/基线**：收到正式批准交接，按 REQ-APPROVAL-02 使用[需求 v0.2](对话式资源创建/01-需求文档.md)，输入 SHA256 `7d0e5feaba1aea7f2c5d05297202f3db882e3178a928f6efba4b4c61681c0946`；代码为 `c1ae4d2`/org1028，保留共享未提交文档改动，不修改需求正文。
- **范围/产物**：新增[实施计划 v0.1](对话式资源创建/02-实施计划.md)，按十项工作单元映射 23 FR、24 AC、12 BR、10 入口矩阵；明确固定官方协议/SDK/Schema/目录、Vue 3 路径、AgentScope 唯一循环、默认 MODEL 受控规划、五类真实创建/四 TOOL、确认/步骤回执、父子草稿/材料状态、DEC-03 提示和分层验收。仅最小更新本专题索引与本记录。
- **方案/兼容影响**：新接口、四项精确前端依赖、ASSISTED_CREATION 模式和两张专用表仅为待检查提案；本轮没有改源码、根配置、依赖或数据库。创建/发布/启用分离，不改人工旧默认或既有状态，不引入第二 Agent 引擎/通用重试平台。
- **核实/验证**：已核对需求哈希、当前规则/相关源码、固定官方网页和只读环境；本机官方源码直连失败，未下载/安装协议材料。`node --input-type=module` 静态校验退出 0：647 项断言、失败 0，23 FR/24 AC/12 BR 唯一主责任、56 条 FR→AC 映射、10 入口矩阵/10 工作单元、10 节点/17 边依赖 DAG、106 相对链接（计划含 27 处源码/脚本链接）、19 表格/5 JSON 块/5 SSE JSON 及 12 份其他指南/规则 hash 保留检查通过；需求 hash 不变。`git diff --check` 退出 0，三文档相对空文件检查无告警/退出 1 仅表示存在差异。最终产物 SHA256 随 STAR-4 当前会话交付；以上不是官方 Schema 运行、协议集成或业务测试通过。
- **环境/门禁**：当前无 .cache/m2、web/node_modules、server/target、runtime/config；18080/15173 属于另一检出，未借其行为验收、未读取/搬运私有配置、未启停。计划待统筹检查；隔离配置/数据库/DDL/测试数据/外部调用授权与真实输入未齐备时按项受阻。
- **未执行**：不构建、不安装依赖、不启停服务、不写业务数据/DDL、不提交/推送、不重复建任务或唤醒研发；本轮只交实施计划，不自行将业务任务标完成。

### STAR-3：对话式资源创建 v0.2 最小修订

- **背景与目标**：v0.1 经统筹检查退回，未获准正式拆解；本版在原稿上同步用户已选“A”的 DEC-01 与统筹基于既有范围收敛的 DEC-02，不重做现状调查或另编需求。
- **范围与同步文档**：仅修订[需求文档](对话式资源创建/01-需求文档.md)、[文档索引](README.md)中本专题一行及本版记录；保留 23 FR、12 BR、10 项入口矩阵、24 AC 和既有编号。全局解决 P-01～P-04，保留其他成员与 v0.1 历史记录，不覆盖其改动。
- **规则与兼容**：四类资源保存草稿，自动化显式 `enabled=false`；发布/启用与创建分离、后续另行明确确认且走原权限/版本/依赖规则，不自动发布依赖，不改变手工创建旧默认或既有资源状态。TOOL 覆盖 HTTP/JAVA/SCRIPT/WEB_SEARCH；独立 MCP/SCRIPT 资源不新增。明确要求且既有校验允许时可建真实空库草稿，标为“草稿/空库待材料”，不称可检索，不替代材料路径验收。仅需求修订，无业务代码、配置或数据迁移。
- **版本与门禁**：基线仍为 `c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f`，共享未提交工作区；CLI 核对原编稿 run `a8c770d1-20cd-49eb-b061-3280d920bcc2` 于 2026-11-03 07:35:12Z 进入 `completed` 后才读取最终稿并修订，未取消或并发覆盖。
- **验证**：`node -` 内联文档校验退出 0：23/23 FR→AC、12 BR、24 AC、10 项入口矩阵及原编号保留；P-01～P-04 已解决，13 项重点规则一致性、23 个表格、42 处源码路径/行号、51 处行内路径、三文档 63 处相对链接通过；无陈旧策略分支，索引无关行及其他成员日志保持原样。`git diff --check` 退出 0；对三文档分别执行 `git diff --no-index --check /dev/null <文件>`，重跑后均无空白告警，退出 1 仅表示新文件存在差异。仅为文档静态验证，非业务自测。
- **未执行与交接**：未构建、启停服务、写业务数据、运行模型/浏览器/业务自测、提交/推送或发起拆解/开发；协议集成与业务验收仍待后续阶段。本轮指定任务会话上传 v0.2 Markdown 产物、SHA256 和实际检查结果，并在 STAR-3 留存版本记录；状态待统筹检查，批准后才正式交接 STAR-4，不自行标记完成或唤醒其他 Agent。

### STAR-3：对话式资源创建 v0.1 需求稿（历史首稿，已由 v0.2 替代）

以下保留首次交付时的状态与验证结论；其中待确认事项已由上方 v0.2 的 DEC-01/DEC-02 解决，不作为现行需求。

- **背景与目标**：依据 STAR-2、STAR-3 和用户原始消息，将智能体、工具、知识库、业务 Skill、自动化任务的对话式真实创建整理为可追溯需求，当前仅需求阶段。
- **范围与同步文档**：新增 [需求文档](对话式资源创建/01-需求文档.md)，补充 [文档索引](README.md) 与本条记录；23 项功能需求、12 项业务规则、五类资源×两入口的 10 项矩阵、24 项验收用例。共享工作区其他文档由并行任务维护，不计为本任务成果或覆盖其改动。
- **版本与兼容**：核对基线 `c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f`，未提交工作区；仅 Markdown 需求与导航维护，不改变接口、业务代码、权限、配置或数据，无迁移。
- **关键边界**：草稿/直接发布与自动化启用仍待用户确认；现有 enabled=true 不等于新策略获批；AG-UI/A2UI 版本、渲染和现有 Run/SSE 兼容性需后续方案核实，不将现有信息卡片认定为协议接入。
- **验证**：`node -` 内联文档校验退出 0，编号/表格/行内代码完整，23/23 FR 有 AC 映射、10 项入口矩阵、42 处源码路径与行号及索引/日志 59 处相对链接检查通过；初检发现的一处缩写源码引用已修正并重验。`git diff --check` 退出 0；对需求稿、索引、日志分别执行 `git diff --no-index --check /dev/null <文件>`，均无空白告警，退出 1 仅表示新文件存在差异，不是业务测试。结果证据保留在 STAR-3 当前对话执行日志。
- **未执行与交接**：未开发、构建、启动服务、调用真实模型或创建/发布/启用业务资源，未进行浏览器或业务自测；产品策略与工具子类型/空库边界按需求稿待确认，需求稿交统筹验收后再决定下一阶段。

### 建立中文入口、重点指南与文档同步约束

- **背景与目标**：参考用户提供的 AGENTS/README 示例及参考项目的文档分类方式，补齐当前平台的中文说明，不移植参考项目功能或技术栈。
- **代码基线**：`c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f`；本次为该基线之上的未提交文档工作区改动，没有创建提交或推送。
- **根入口**：扩展 AGENTS，保留原有四项实现原则，增加真实模块、阅读导航、操作边界及“每次变更必须同步相关文档和变更记录”的完成门槛；重写 README 的定位、能力、目录、准备、根目录命令与运行边界。
- **重点文档**：新增总索引、系统架构、开发指南、部署与配置、API 契约，以及规范总索引、后端、数据迁移、前端、测试证据和文档维护规范。本记录与各指南组成同一文档变更集。
- **关键勘误**：根目录启停命令不再带不存在的 `newplatform/` 前缀；主应用数据库账户变量改为代码实际消费的 `POSTGRES_USER/POSTGRES_PASSWORD`，并与离线迁移变量区分；当前授权不再沿用单资源直接授权；明确 002 结构执行器不自动扫描 003/004 等后续增量。复核时依据 Vite 6 官方默认值修正预览代理说明：未显式设置的 `preview.proxy` 继承 `server.proxy`，不等于没有代理；仍不能以预览替代生产托管。
- **历史处理**：保留既有专题、旧验收和原始 SQL，在索引标注旧结构、固定环境和证据范围；不伪造现行部署状态、不重写历史结果，不对旧专题全量勘误。
- **独立审查与修正**：DOC-QA 首轮发现 1 项 P2、2 项 P3 文档问题，均已按源码修正并交回复核：明确旧 MigrationCli 与现行模型的三张旧目标表缺口及 `targetReady/canImport` 导入门槛；纠正默认结构预检仅输出摘要、apply 才保存本地证据；说明阶段内 93 角色建表与根目录 003 的内容重叠，禁止机械重复执行。本轮没有修复或运行迁移代码，不把文档修正写成迁移能力通过。
- **并行协作边界**：公共索引和日志中其他会话追加的需求条目原样保留，不纳入本轮功能实现或业务验收；未修改其他会话的需求正文。
- **兼容与迁移**：仅改 Markdown 文档，不修改业务逻辑、接口、数据库、配置、依赖或启停脚本；无代码或数据迁移。私有配置、主密钥和真实连接信息未被复制到新文档。
- **本地验证**：对本轮 14 份文档检查中文正文、原四条约束、147 处本地链接、74 处明确源码路径、空白/尾换行/围栏和已知秘密模式，静态失败数为 0；`git diff --check`、四个构建/启停/迁移 shell 脚本的 `bash -n`、POM/前端 JSON/迁移脚本 AST 解析均通过；`npm --prefix web run verify:sse` 输出 `SSE_VERIFICATION_PASSED checks=243`。迁移说明专项只读对照确认三张旧目标表差异、五张角色表重叠和 apply 证据写入边界，三项文本回归通过；不运行任何迁移阶段。
- **独立核验收口**：测试验收助手已对 DOC-QA-001、002、003 完成定向复验，3 条用例、17 条文本/源码断言通过，0 失败、0 阻塞，首轮已确认的三项文档缺陷均关闭；首轮失败历史原样保留。复验仅覆盖相关四份文档，不冒充重跑了全部 14 份内容审查或应用验收。队长收取报告后仅补记本段收口事实，并重新执行最终静态及差异检查；最终文件 SHA256 以文档增量包内的静态检查 JSON 为准，两轮报告分别保留各自时点的指纹。实际命令、两轮报告与临时只读校验器随包提供，校验器属于交付证据，不是本项目新增的常规测试命令；旧迁移工具的实现限制仍存在，未在本轮修复。
- **未执行范围**：本轮不启动/停止服务、不连接数据库执行迁移或验收、不调用真实模型、IAM、Qdrant 或 S3，不执行前后端完整构建。纯文档结果不能作为生产可用、外部联调或业务验收通过的证明。

### 本轮文档入口

| 类别 | 位置 |
| --- | --- |
| 根目录 | [AGENTS](../AGENTS.md)、[README](../README.md) |
| 当前指南 | [总索引](README.md)、[架构](ARCHITECTURE.md)、[开发](DEVELOPMENT.md)、[部署](DEPLOYMENT.md)、[接口](API.md) |
| 开发规范 | [总索引](standards/README.md)、[后端](standards/backend/README.md)、[数据迁移](standards/backend/data-migration.md)、[前端](standards/frontend/README.md) |
| 维护与验收 | [测试与证据](standards/testing.md)、[文档同步](standards/documentation.md)、本变更记录 |


















